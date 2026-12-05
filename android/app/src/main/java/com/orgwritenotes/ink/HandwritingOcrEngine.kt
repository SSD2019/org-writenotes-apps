package com.orgwritenotes.ink

import java.io.ByteArrayInputStream
import java.util.zip.GZIPInputStream
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * On-device Handwriting OCR & Stroke-to-Text Recognizer for Org-WriteNotes.
 *
 * Supports:
 * 1. Extracting embedded `<text>` / `desc` / `data-ocr` tags from Stylus Labs Write `.svgz` documents.
 * 2. Built-in 100% offline geometric stroke-cluster & character/symbol/checkbox/digit recognizer
 *    over SVG `<path>` trajectories for offline fallback and interactive Lasso "Convert to Text".
 */
object HandwritingOcrEngine {

    data class Pt(val x: Float, val y: Float)

    data class StrokePoly(
        val points: List<Pt>,
        val minX: Float,
        val minY: Float,
        val maxX: Float,
        val maxY: Float
    ) {
        val width: Float get() = max(1f, maxX - minX)
        val height: Float get() = max(1f, maxY - minY)
        val centerX: Float get() = (minX + maxX) * 0.5f
        val centerY: Float get() = (minY + maxY) * 0.5f
    }

    fun extractTextFromSvgzBase64(svgzBase64: String?): String {
        if (svgzBase64.isNullOrBlank()) return ""
        return try {
            val raw = SvgLayers.decodeBase64(svgzBase64)
            extractTextFromSvgzBytes(raw)
        } catch (_: Exception) {
            ""
        }
    }

    fun extractTextFromSvgzBytes(svgzBytes: ByteArray): String {
        if (svgzBytes.isEmpty()) return ""
        val svgXml = decompressSvgBytes(svgzBytes)
        if (svgXml.isBlank()) return ""
        return recognizeSvgFragment(svgXml)
    }

    fun decompressSvgBytes(bytes: ByteArray): String {
        if (bytes.size >= 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()) {
            return try {
                GZIPInputStream(ByteArrayInputStream(bytes)).bufferedReader(Charsets.UTF_8).use { it.readText() }
            } catch (_: Exception) {
                ""
            }
        }
        return try {
            String(bytes, Charsets.UTF_8)
        } catch (_: Exception) {
            ""
        }
    }

    private val textPattern = Regex("<text[^>]*>(.*?)</text>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)).toPattern()
    private val tagRegex = Regex("<[^>]+>")
    private val pathPattern = Regex("<path\\b[^>]*\\bd=[\"']([^\"']+)[\"'][^>]*>", RegexOption.IGNORE_CASE).toPattern()
    private val numPattern = Regex("([+-]?(?:\\d+\\.\\d*|\\d*\\.\\d+|\\d+))|[MmLlCcQqZzHhVv]").toPattern()
    private val fillNoneRegex = Regex("""\bfill\s*=\s*["']none["']""", RegexOption.IGNORE_CASE)
    private val fillAttrRegex = Regex("""\bfill\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)

    /**
     * Recognizes text from an SVG document or selection `<svg>` / `<g>` fragment.
     */
    fun recognizeSvgFragment(svgXml: String): String {
        if (svgXml.isBlank()) return ""

        val lines = mutableListOf<String>()

        // 1. Extract any explicit SVG <text> nodes
        val textMatcher = textPattern.matcher(svgXml)
        while (textMatcher.find()) {
            val clean = textMatcher.group(1).orEmpty().replace(tagRegex, "").trim()
            if (clean.isNotEmpty()) {
                lines.add(clean)
            }
        }

        // 2. Parse stroke paths from content area (strip ruling/grid/background group cleanly)
        val contentXml = run {
            val idx = svgXml.indexOf("write-content")
            if (idx >= 0) svgXml.substring(idx) else svgXml
        }
        val cleanContent = SketchMerge.stripRulelineGroups(contentXml)
        val strokes = parseStrokesFromSvg(cleanContent)
        if (strokes.isNotEmpty()) {
            val recognizedLines = recognizeStrokesOffline(strokes)
            for (ln in recognizedLines) {
                if (ln.isNotBlank()) lines.add(ln)
            }
        }

        return lines.joinToString("\n").trim()
    }

    private fun isFilledRibbonPath(fullTag: String): Boolean {
        val hasRibbonClass = fullTag.contains("round-pen") ||
            fullTag.contains("chisel-pen") ||
            fullTag.contains("flat-pen")
        if (!hasRibbonClass) return false
        if (fillNoneRegex.containsMatchIn(fullTag)) return false
        val fillVal = fillAttrRegex.find(fullTag)?.groupValues?.get(1)?.trim()
        return fillVal == null || !fillVal.equals("none", ignoreCase = true)
    }

    internal fun parseStrokesFromSvg(svgXml: String): List<StrokePoly> {
        val result = mutableListOf<StrokePoly>()

        val pathMatcher = pathPattern.matcher(svgXml)
        while (pathMatcher.find()) {
            val fullTag = pathMatcher.group()
            if (fullTag.contains("pagerect") || fullTag.contains("pagebg") || fullTag.contains("leftmargin") ||
                fullTag.contains("ruleline") || fullTag.contains("yrule") || fullTag.contains("xrule")
            ) {
                continue
            }
            val dAttr = pathMatcher.group(1).orEmpty()
            val pts = mutableListOf<Pt>()
            var curX = 0f
            var curY = 0f
            var subpathStartX = 0f
            var subpathStartY = 0f
            var cmd = 'M'
            val tokens = ArrayList<String>()
            val numMatcher = numPattern.matcher(dAttr)
            while (numMatcher.find()) tokens.add(numMatcher.group())
            var i = 0
            while (i < tokens.size) {
                val tok = tokens[i]
                if (tok.length == 1 && tok[0].isLetter()) {
                    cmd = tok[0]
                    i++
                    if (cmd == 'Z' || cmd == 'z') {
                        if (pts.size > 2) {
                            curX = subpathStartX
                            curY = subpathStartY
                            pts.add(Pt(curX, curY))
                        }
                    }
                    continue
                }
                when (cmd) {
                    'M', 'L' -> {
                        if (i + 1 < tokens.size) {
                            val x = tokens[i].toFloatOrNull()
                            val y = tokens[i + 1].toFloatOrNull()
                            if (x != null && y != null) {
                                curX = x
                                curY = y
                                if (cmd == 'M') {
                                    subpathStartX = curX
                                    subpathStartY = curY
                                }
                                pts.add(Pt(curX, curY))
                            }
                            i += 2
                            if (cmd == 'M') cmd = 'L'
                        } else {
                            i++
                        }
                    }
                    'm', 'l' -> {
                        if (i + 1 < tokens.size) {
                            val dx = tokens[i].toFloatOrNull() ?: 0f
                            val dy = tokens[i + 1].toFloatOrNull() ?: 0f
                            curX += dx
                            curY += dy
                            if (cmd == 'm') {
                                subpathStartX = curX
                                subpathStartY = curY
                            }
                            pts.add(Pt(curX, curY))
                            i += 2
                            if (cmd == 'm') cmd = 'l'
                        } else {
                            i++
                        }
                    }
                    'H' -> {
                        curX = tokens[i].toFloatOrNull() ?: curX
                        pts.add(Pt(curX, curY))
                        i++
                    }
                    'h' -> {
                        curX += tokens[i].toFloatOrNull() ?: 0f
                        pts.add(Pt(curX, curY))
                        i++
                    }
                    'V' -> {
                        curY = tokens[i].toFloatOrNull() ?: curY
                        pts.add(Pt(curX, curY))
                        i++
                    }
                    'v' -> {
                        curY += tokens[i].toFloatOrNull() ?: 0f
                        pts.add(Pt(curX, curY))
                        i++
                    }
                    'C' -> {
                        if (i + 5 < tokens.size) {
                            val x0 = curX
                            val y0 = curY
                            val x1 = tokens[i].toFloatOrNull() ?: x0
                            val y1 = tokens[i + 1].toFloatOrNull() ?: y0
                            val x2 = tokens[i + 2].toFloatOrNull() ?: x1
                            val y2 = tokens[i + 3].toFloatOrNull() ?: y1
                            val x3 = tokens[i + 4].toFloatOrNull() ?: x2
                            val y3 = tokens[i + 5].toFloatOrNull() ?: y2
                            sampleCubic(pts, x0, y0, x1, y1, x2, y2, x3, y3)
                            curX = x3
                            curY = y3
                            i += 6
                        } else {
                            i++
                        }
                    }
                    'c' -> {
                        if (i + 5 < tokens.size) {
                            val x0 = curX
                            val y0 = curY
                            val x1 = x0 + (tokens[i].toFloatOrNull() ?: 0f)
                            val y1 = y0 + (tokens[i + 1].toFloatOrNull() ?: 0f)
                            val x2 = x0 + (tokens[i + 2].toFloatOrNull() ?: 0f)
                            val y2 = y0 + (tokens[i + 3].toFloatOrNull() ?: 0f)
                            val x3 = x0 + (tokens[i + 4].toFloatOrNull() ?: 0f)
                            val y3 = y0 + (tokens[i + 5].toFloatOrNull() ?: 0f)
                            sampleCubic(pts, x0, y0, x1, y1, x2, y2, x3, y3)
                            curX = x3
                            curY = y3
                            i += 6
                        } else {
                            i++
                        }
                    }
                    'Q' -> {
                        if (i + 3 < tokens.size) {
                            val x0 = curX
                            val y0 = curY
                            val x1 = tokens[i].toFloatOrNull() ?: x0
                            val y1 = tokens[i + 1].toFloatOrNull() ?: y0
                            val x2 = tokens[i + 2].toFloatOrNull() ?: x1
                            val y2 = tokens[i + 3].toFloatOrNull() ?: y1
                            sampleQuadratic(pts, x0, y0, x1, y1, x2, y2)
                            curX = x2
                            curY = y2
                            i += 4
                        } else {
                            i++
                        }
                    }
                    'q' -> {
                        if (i + 3 < tokens.size) {
                            val x0 = curX
                            val y0 = curY
                            val x1 = x0 + (tokens[i].toFloatOrNull() ?: 0f)
                            val y1 = y0 + (tokens[i + 1].toFloatOrNull() ?: 0f)
                            val x2 = x0 + (tokens[i + 2].toFloatOrNull() ?: 0f)
                            val y2 = y0 + (tokens[i + 3].toFloatOrNull() ?: 0f)
                            sampleQuadratic(pts, x0, y0, x1, y1, x2, y2)
                            curX = x2
                            curY = y2
                            i += 4
                        } else {
                            i++
                        }
                    }
                    else -> i++
                }
            }
            if (pts.size >= 2) {
                // Only slice Write's filled ribbon paths (round-pen/chisel-pen/flat-pen without fill="none")
                // so centerline closed loops ('o', '0', '[ ]' boxes) keep their full perimeter!
                val usablePts = if (
                    isFilledRibbonPath(fullTag) &&
                    pts.size >= 8 &&
                    hypot(pts.last().x - pts.first().x, pts.last().y - pts.first().y) < 12f
                ) {
                    pts.subList(0, max(2, pts.size / 2))
                } else {
                    pts
                }
                var minX = usablePts[0].x
                var maxX = minX
                var minY = usablePts[0].y
                var maxY = minY
                for (p in usablePts) {
                    minX = min(minX, p.x)
                    maxX = max(maxX, p.x)
                    minY = min(minY, p.y)
                    maxY = max(maxY, p.y)
                }
                val strokeW = maxX - minX
                val strokeH = maxY - minY
                // Ignore horizontal ruling lines spanning canvas with thin height
                if (strokeW > 250f && strokeH < 5f) {
                    continue
                }
                result.add(StrokePoly(usablePts, minX, minY, maxX, maxY))
            }
        }
        return result
    }

    private fun sampleCubic(
        out: MutableList<Pt>,
        x0: Float,
        y0: Float,
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        x3: Float,
        y3: Float
    ) {
        for (step in 1..4) {
            val t = step * 0.25f
            val u = 1f - t
            val bx = u * u * u * x0 + 3f * u * u * t * x1 + 3f * u * t * t * x2 + t * t * t * x3
            val by = u * u * u * y0 + 3f * u * u * t * y1 + 3f * u * t * t * y2 + t * t * t * y3
            out.add(Pt(bx, by))
        }
    }

    private fun sampleQuadratic(
        out: MutableList<Pt>,
        x0: Float,
        y0: Float,
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float
    ) {
        for (step in 1..4) {
            val t = step * 0.25f
            val u = 1f - t
            val bx = u * u * x0 + 2f * u * t * x1 + t * t * x2
            val by = u * u * y0 + 2f * u * t * y1 + t * t * y2
            out.add(Pt(bx, by))
        }
    }

    private fun recognizeStrokesOffline(strokes: List<StrokePoly>): List<String> {
        if (strokes.isEmpty()) return emptyList()

        // Sort strokes top-to-bottom, then left-to-right
        val sortedByY = strokes.sortedWith(compareBy<StrokePoly> { it.centerY }.thenBy { it.minX })
        val lineGroups = mutableListOf<MutableList<StrokePoly>>()

        for (st in sortedByY) {
            val matchingLine = lineGroups.lastOrNull { line ->
                val lineMinY = line.minOf { it.minY }
                val lineMaxY = line.maxOf { it.maxY }
                val lineCenterY = (lineMinY + lineMaxY) * 0.5f
                val lineH = max(24f, lineMaxY - lineMinY)
                abs(st.centerY - lineCenterY) <= lineH * 0.65f
            }
            if (matchingLine != null) {
                matchingLine.add(st)
            } else {
                lineGroups.add(mutableListOf(st))
            }
        }

        val outputLines = mutableListOf<String>()
        for (lineStrokes in lineGroups) {
            lineStrokes.sortBy { it.minX }
            val avgH = lineStrokes.map { it.height }.average().toFloat().coerceAtLeast(20f)
            val charCells = mutableListOf<MutableList<StrokePoly>>()
            for (st in lineStrokes) {
                val prevCell = charCells.lastOrNull()
                if (prevCell != null) {
                    val cellMaxX = prevCell.maxOf { it.maxX }
                    val cellMinX = prevCell.minOf { it.minX }
                    // Keep distinct '[' and ']' separate unless interior mark ('x' / check) sits inside a box
                    val prevSingleBracket = prevCell.size == 1 && isSquareBracketStroke(prevCell[0]) != null
                    val curSingleBracket = isSquareBracketStroke(st) != null
                    val separatedBrackets = (prevSingleBracket || curSingleBracket) && st.minX > cellMinX + avgH * 0.25f
                    if (!separatedBrackets && st.minX <= cellMaxX + avgH * 0.08f && (st.maxX - cellMinX) <= avgH * 1.45f) {
                        prevCell.add(st)
                        continue
                    }
                }
                charCells.add(mutableListOf(st))
            }

            val glyphs = charCells.mapIndexed { idx, cell ->
                Triple(cell.minOf { it.minX }, cell.maxOf { it.maxX }, classifyGlyphCell(cell, isLineLeading = idx == 0))
            }

            val sb = StringBuilder()
            var prevCellRight = Float.NaN
            for ((cellLeft, cellRight, glyph) in glyphs) {
                if (glyph.isNotEmpty()) {
                    if (!prevCellRight.isNaN() && (cellLeft - prevCellRight) > avgH * 0.55f && sb.isNotEmpty()) {
                        sb.append(' ')
                    }
                    sb.append(glyph)
                    prevCellRight = cellRight
                }
            }
            val built = normalizeRecognizedLine(sb.toString().trim())
            if (built.isNotEmpty() && built.any { it.isLetterOrDigit() || it == '=' || it == '+' || it == '[' || it == ']' }) {
                outputLines.add(built)
            }
        }
        return outputLines
    }

    /** Normalizes leading `[]` -> `[ ]` and `[ x ]` -> `[x]` and numeric-only vertical stems (`l` -> `1`). */
    private fun normalizeRecognizedLine(raw: String): String {
        var s = raw
            .replace(Regex("""^\[\s*\]"""), "[ ]")
            .replace(Regex("""^\[\s*([xXvV✓])\s*\]"""), "[x]")
        // In math/number tokens like "l + 2 = 3" or "l0", convert isolated 'l'/'o' adjacent to digits/operators
        s = Regex("""(?<=^|[\s+\-=/*])\bl\b(?=$|\s*[+\-=/*0-9])""").replace(s, "1")
        s = Regex("""(?<=\d)l|l(?=\d)""").replace(s, "1")
        s = Regex("""(?<=\d)o|o(?=\d)""").replace(s, "0")
        return s
    }

    private fun minDistToPoint(pts: List<Pt>, tx: Float, ty: Float): Float {
        var best = Float.MAX_VALUE
        for (p in pts) {
            val d = hypot(p.x - tx, p.y - ty)
            if (d < best) best = d
        }
        return best
    }

    private fun strokeLength(pts: List<Pt>): Float {
        var len = 0f
        for (k in 1 until pts.size) {
            len += hypot(pts[k].x - pts[k - 1].x, pts[k].y - pts[k - 1].y)
        }
        return len
    }

    /** True when a single closed stroke visits all 4 corners of its bounding box (a drawn checkbox square). */
    private fun isSquareBoxStroke(st: StrokePoly): Boolean {
        val w = st.width
        val h = st.height
        val aspect = w / h
        if (h < 14f || aspect !in 0.62f..1.55f) return false
        val pts = st.points
        if (pts.size < 4) return false
        val pathLen = strokeLength(pts)
        val chord = hypot(pts.last().x - pts.first().x, pts.last().y - pts.first().y)
        if (chord > pathLen * 0.30f) return false
        val diag = hypot(w, h)
        // Inscribed circle has corner distance >= 0.146 * diag; drawn square corners are < 0.12 * diag.
        val cTL = minDistToPoint(pts, st.minX, st.minY)
        val cTR = minDistToPoint(pts, st.maxX, st.minY)
        val cBR = minDistToPoint(pts, st.maxX, st.maxY)
        val cBL = minDistToPoint(pts, st.minX, st.maxY)
        val tol = diag * 0.12f
        return cTL < tol && cTR < tol && cBR < tol && cBL < tol
    }

    /** Returns "[" or "]" when [st] is a sharp 3-sided square bracket stroke, else null. */
    private fun isSquareBracketStroke(st: StrokePoly): String? {
        val w = st.width
        val h = st.height
        val aspect = w / h
        if (h < 16f || aspect !in 0.18f..0.75f || st.points.size < 3) return null
        val pts = st.points
        val start = pts.first()
        val end = pts.last()
        val diag = hypot(w, h)
        val cornerTol = diag * 0.12f
        // '[': starts top-right, hits top-left & bottom-left corners sharply, ends bottom-right
        if (
            start.x > st.minX + w * 0.55f && start.y < st.minY + h * 0.30f &&
            end.x > st.minX + w * 0.55f && end.y > st.minY + h * 0.70f &&
            minDistToPoint(pts, st.minX, st.minY) < cornerTol &&
            minDistToPoint(pts, st.minX, st.maxY) < cornerTol
        ) {
            return "["
        }
        // ']': starts top-left, hits top-right & bottom-right corners sharply, ends bottom-left
        if (
            start.x < st.minX + w * 0.45f && start.y < st.minY + h * 0.30f &&
            end.x < st.minX + w * 0.45f && end.y > st.minY + h * 0.70f &&
            minDistToPoint(pts, st.maxX, st.minY) < cornerTol &&
            minDistToPoint(pts, st.maxX, st.maxY) < cornerTol
        ) {
            return "]"
        }
        return null
    }

    private fun classifyGlyphCell(cell: List<StrokePoly>, isLineLeading: Boolean = false): String {
        val minX = cell.minOf { it.minX }
        val maxX = cell.maxOf { it.maxX }
        val minY = cell.minOf { it.minY }
        val maxY = cell.maxOf { it.maxY }
        val w = max(1f, maxX - minX)
        val h = max(1f, maxY - minY)
        val aspect = w / h

        // Checked square box: outer square box + 1 or 2 inner strokes ('x' or checkmark)
        if (cell.size >= 2) {
            val box = cell.firstOrNull { isSquareBoxStroke(it) }
            if (box != null) {
                return "[x]"
            }
        }

        // Multi-stroke common symbols & digits
        if (cell.size == 2) {
            val s0 = cell[0]
            val s1 = cell[1]
            // Check for '=' (two horizontal bars)
            if (s0.width / s0.height > 2.2f && s1.width / s1.height > 2.2f) {
                return "="
            }
            // Check for '+' or 't' or '4'
            val h0 = s0.width / s0.height > 2.0f
            val v0 = s0.height / s0.width > 2.0f
            val h1 = s1.width / s1.height > 2.0f
            val v1 = s1.height / s1.width > 2.0f
            if ((h0 && v1) || (v0 && h1)) {
                val vert = if (v0) s0 else s1
                val horiz = if (h0) s0 else s1
                return if (horiz.centerY < vert.minY + vert.height * 0.42f) "t" else "+"
            }
            // Two-stroke '4': L-shaped upper-left hook + vertical right stem
            if (v0 xor v1) {
                val stem = if (v0) s0 else s1
                val hook = if (v0) s1 else s0
                if (
                    stem.centerX > minX + w * 0.50f &&
                    hook.points.first().y < minY + h * 0.35f &&
                    hook.points.last().x > minX + w * 0.55f &&
                    hook.maxY < maxY - h * 0.15f
                ) {
                    return "4"
                }
            }
            // Check for 'i' (vertical stem + dot above)
            val dotCandidate = if (s0.width < h * 0.35f && s0.height < h * 0.35f) {
                s0
            } else if (s1.width < h * 0.35f && s1.height < h * 0.35f) {
                s1
            } else {
                null
            }
            if (dotCandidate != null) {
                return "i"
            }
            // Check for 'x' or 'X'
            return "x"
        }

        if (cell.size > 2) {
            return ""
        }

        val st = cell.first()
        val pts = st.points
        val start = pts.first()
        val end = pts.last()
        val chord = hypot(end.x - start.x, end.y - start.y)
        val pathLen = strokeLength(pts)

        // Small dot / period
        if (w < 12f && h < 12f) return "."

        // Drawn empty checkbox square
        if (isSquareBoxStroke(st)) {
            return if (isLineLeading) "[ ]" else "o"
        }

        // Drawn '[' or ']' square bracket
        isSquareBracketStroke(st)?.let { return it }

        // Horizontal line / dash '-'
        if (aspect > 2.6f && h < 28f) return "-"

        // Vertical stroke '1' (with top-left serif hook) or 'l'
        if (aspect < 0.35f && chord / max(1f, pathLen) > 0.82f) return "l"
        if (
            aspect in 0.15f..0.55f &&
            start.y < minY + h * 0.35f &&
            end.y > minY + h * 0.85f &&
            pts.any { it.y <= minY + h * 0.08f && it.x > start.x + w * 0.35f } &&
            abs(end.x - maxX) < w * 0.35f
        ) {
            return "1"
        }

        // Diagonal slash '/'
        if (chord / max(1f, pathLen) > 0.86f) {
            val angle = atan2(end.y - start.y, end.x - start.x)
            if (angle < -0.4f && angle > -1.3f) return "/"
        }

        // Closed loop: tall narrow oval -> '0', round loop -> 'o'
        if (chord < pathLen * 0.28f && aspect in 0.38f..1.65f) {
            return if (aspect < 0.62f && h >= 28f) "0" else "o"
        }

        // '7': starts top-left, goes right along top bar to (maxX, minY), then diagonal down-left to bottom
        val diag = hypot(w, h)
        if (
            aspect in 0.40f..1.25f &&
            start.x < minX + w * 0.35f && start.y < minY + h * 0.25f &&
            end.y > minY + h * 0.80f && end.x < minX + w * 0.65f &&
            minDistToPoint(pts, maxX, minY) < diag * 0.15f &&
            minDistToPoint(pts, maxX, maxY) > diag * 0.28f
        ) {
            return "7"
        }

        // '2': starts upper-left, arches top-right, sweeps to bottom-left corner, ends bottom-right
        if (
            aspect in 0.45f..1.25f &&
            start.y < minY + h * 0.40f &&
            end.x > minX + w * 0.70f && end.y > minY + h * 0.80f &&
            minDistToPoint(pts, minX, maxY) < diag * 0.15f &&
            pts.any { it.x > minX + w * 0.70f && it.y < minY + h * 0.45f }
        ) {
            return "2"
        }

        // '3': starts upper-left, curves right twice with mid-cusp, ends lower-left
        if (
            aspect in 0.40f..1.10f &&
            start.x < minX + w * 0.45f && start.y < minY + h * 0.30f &&
            end.x < minX + w * 0.45f && end.y > minY + h * 0.70f &&
            pts.any { it.x > minX + w * 0.80f && it.y < minY + h * 0.45f } &&
            pts.any { it.x > minX + w * 0.80f && it.y > minY + h * 0.55f } &&
            pts.any { it.y in (minY + h * 0.38f)..(minY + h * 0.62f) && it.x < minX + w * 0.65f }
        ) {
            return "3"
        }

        // Open curve on right: 'c'
        if (start.x > minX + w * 0.55f && end.x > minX + w * 0.55f && start.y < centerY(minY, maxY) && end.y > centerY(minY, maxY)) {
            return "c"
        }

        // U-cup: starts top-left, dips to bottom, ends top-right -> 'u' or 'v'
        if (start.y < minY + h * 0.4f && end.y < minY + h * 0.4f && end.x > start.x + w * 0.4f) {
            return "u"
        }

        // N/M-humped arch: starts bottom-left, rises to top, ends bottom-right -> 'n'
        if (start.y > minY + h * 0.55f && end.y > minY + h * 0.55f && end.x > start.x + w * 0.4f) {
            return "n"
        }

        // S-curve: 's'
        if (start.y < minY + h * 0.35f && end.y > minY + h * 0.65f && pathLen > h * 1.9f) {
            return "s"
        }

        // Tall ascending stem on left -> 'h' or 'b' or 'L'
        if (h > 42f && start.y < minY + h * 0.25f && start.x < minX + w * 0.4f) {
            return if (end.y > minY + h * 0.7f && abs(end.x - maxX) < w * 0.3f) "L" else ""
        }

        return ""
    }

    private fun centerY(minY: Float, maxY: Float): Float = (minY + maxY) * 0.5f
}
