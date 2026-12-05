package com.orgwritenotes.ink

import android.util.Base64
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * B4: logical layers over a Write SVG document.
 *
 * Layers: template (native lock/unlock APIs), ink (default), highlights. The highlight layer is
 * derived from the document: `<path>`s inside `write-content` (never inside `<g class="ruleline...">`
 * or carrying procedural ruling/background classes) that either carry `write-highlighter` or have
 * `stroke-opacity < 0.90` with `stroke-width >= 8.0` / `fill-opacity < 0.90`. Hiding sets
 * `display="none"` on those paths (persisted in the file, reversible).
 */
object SvgLayers {
    private val pathTag = Regex("""<path\b[^>]*>""")
    private val groupTag = Regex("""<(/?)g\b([^>]*)>""")
    private val classAttr = Regex("""\bclass\s*=\s*["']([^"']*)["']""")
    private val strokeOpacity = Regex("""\bstroke-opacity\s*=\s*["']([0-9.]+)["']""")
    private val fillOpacity = Regex("""\bfill-opacity\s*=\s*["']([0-9.]+)["']""")
    private val strokeWidth = Regex("""\bstroke-width\s*=\s*["']([0-9.]+)(?:px)?["']""")
    private val hiddenAttr = Regex("""\s+display\s*=\s*["']none["']""")

    private val excludedPathTokens = setOf(
        "ruleline",
        "pagerect",
        "pagebg",
        "leftmargin",
        "yrule",
        "xrule",
        "write-std-ruling",
        "customruling",
        "write-background"
    )
    private val ruleGroupTokens = setOf("ruleline", "write-std-ruling", "customruling")
    private val whitespaceSplit = Regex("""\s+""")

    private fun classesOf(tagOrAttrs: String): Set<String> {
        val raw = classAttr.find(tagOrAttrs)?.groupValues?.get(1) ?: return emptySet()
        return raw.trim().split(whitespaceSplit).filter { it.isNotEmpty() }.toSet()
    }

    fun isHighlight(tag: String): Boolean {
        val classes = classesOf(tag)
        if (classes.any { it in excludedPathTokens }) return false
        if ("write-highlighter" in classes) return true
        val sOp = strokeOpacity.find(tag)?.groupValues?.get(1)?.toFloatOrNull()
        val fOp = fillOpacity.find(tag)?.groupValues?.get(1)?.toFloatOrNull()
        val sw = strokeWidth.find(tag)?.groupValues?.get(1)?.toFloatOrNull()
        if (sOp != null && sOp < 0.90f && ((sw != null && sw >= 8.0f) || (fOp != null && fOp < 0.90f))) {
            return true
        }
        if (sOp == null && fOp != null && fOp < 0.90f && "write-flat-pen" in classes) {
            return true
        }
        return false
    }

    /**
     * Computes character intervals in [svg] where user strokes live:
     * - Outside any `<g class="ruleline...">...</g>` (supporting arbitrarily nested `<g>` tags).
     * - Inside `<g class="write-content...">...</g>` whenever `write-content` exists in [svg]
     *   (or anywhere outside `ruleline` groups for standalone fragments without `write-content`).
     */
    private fun eligibleContentRanges(svg: String): List<IntRange> {
        var hasWriteContent = false
        for (m in groupTag.findAll(svg)) {
            if (m.groupValues[1].isEmpty() && "write-content" in classesOf(m.groupValues[2])) {
                hasWriteContent = true
                break
            }
        }

        val ranges = mutableListOf<IntRange>()
        var contentDepth = 0
        var ruleDepth = 0
        var activeStart = if (!hasWriteContent) 0 else -1

        fun isEligibleNow(): Boolean = ruleDepth == 0 && (!hasWriteContent || contentDepth > 0)

        for (m in groupTag.findAll(svg)) {
            val wasEligible = isEligibleNow()
            val isClosing = m.groupValues[1] == "/"
            val attrs = m.groupValues[2]
            val selfClosing = !isClosing && attrs.trimEnd().endsWith("/")

            if (!selfClosing) {
                if (!isClosing) {
                    val cls = classesOf(attrs)
                    if (cls.any { it in ruleGroupTokens }) {
                        if (ruleDepth > 0) {
                            ruleDepth++
                        } else {
                            ruleDepth = 1
                        }
                    } else if (ruleDepth > 0) {
                        ruleDepth++
                    }
                    if ("write-content" in cls) {
                        contentDepth = 1
                    } else if (contentDepth > 0) {
                        contentDepth++
                    }
                } else {
                    if (ruleDepth > 0) ruleDepth--
                    if (contentDepth > 0) contentDepth--
                }
            }

            val nowEligible = isEligibleNow()
            if (wasEligible && !nowEligible) {
                if (activeStart >= 0 && m.range.first > activeStart) {
                    ranges.add(activeStart until m.range.first)
                }
                activeStart = -1
            } else if (!wasEligible && nowEligible) {
                activeStart = m.range.last + 1
            }
        }

        if (activeStart >= 0 && activeStart < svg.length) {
            ranges.add(activeStart until svg.length)
        }
        return ranges
    }

    private fun isOffsetInRanges(offset: Int, ranges: List<IntRange>): Boolean {
        for (r in ranges) {
            if (offset < r.first) return false
            if (offset <= r.last) return true
        }
        return false
    }

    fun countHighlights(svg: String): Int {
        val ranges = eligibleContentRanges(svg)
        if (ranges.isEmpty()) return 0
        return pathTag.findAll(svg).count { m ->
            isOffsetInRanges(m.range.first, ranges) && isHighlight(m.value)
        }
    }

    fun highlightsHidden(svg: String): Boolean {
        val ranges = eligibleContentRanges(svg)
        if (ranges.isEmpty()) return false
        val tags = pathTag.findAll(svg)
            .filter { m -> isOffsetInRanges(m.range.first, ranges) && isHighlight(m.value) }
            .toList()
        return tags.isNotEmpty() && tags.all { hiddenAttr.containsMatchIn(it.value) }
    }

    fun setHighlightsHidden(svg: String, hidden: Boolean): String {
        val ranges = eligibleContentRanges(svg)
        if (ranges.isEmpty()) return svg
        return pathTag.replace(svg) { m ->
            val tag = m.value
            if (!isOffsetInRanges(m.range.first, ranges) || !isHighlight(tag)) {
                tag
            } else {
                val cleaned = hiddenAttr.replace(tag, "")
                if (!hidden) {
                    cleaned
                } else {
                    val selfClosing = cleaned.endsWith("/>")
                    val body = cleaned.removeSuffix(if (selfClosing) "/>" else ">").trimEnd()
                    body + " display=\"none\"" + if (selfClosing) "/>" else ">"
                }
            }
        }
    }

    private const val B64_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    private val b64DecodeTable = IntArray(128) { -1 }.apply {
        for (i in B64_CHARS.indices) this[B64_CHARS[i].code] = i
    }

    internal fun decodeBase64(b64: String): ByteArray {
        val androidDecoded = runCatching { Base64.decode(b64, Base64.DEFAULT) }.getOrNull()
        if (androidDecoded != null) return androidDecoded
        // Pure-Kotlin RFC 4648 fallback for JVM unit tests where android.util.Base64 is not mocked.
        val out = ByteArrayOutputStream((b64.length * 3) / 4)
        var buf = 0
        var bits = 0
        for (ch in b64) {
            if (ch == '=') break
            val code = ch.code
            if (code >= 128) continue
            val v = b64DecodeTable[code]
            if (v < 0) continue
            buf = (buf shl 6) or v
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.write((buf ushr bits) and 0xFF)
            }
        }
        return out.toByteArray()
    }

    internal fun encodeBase64(bytes: ByteArray): String {
        val androidEncoded = runCatching { Base64.encodeToString(bytes, Base64.NO_WRAP) }.getOrNull()
        if (androidEncoded != null) return androidEncoded
        val sb = StringBuilder(((bytes.size + 2) / 3) * 4)
        var i = 0
        while (i < bytes.size) {
            val b0 = bytes[i].toInt() and 0xFF
            val has1 = i + 1 < bytes.size
            val has2 = i + 2 < bytes.size
            val b1 = if (has1) bytes[i + 1].toInt() and 0xFF else 0
            val b2 = if (has2) bytes[i + 2].toInt() and 0xFF else 0
            val triple = (b0 shl 16) or (b1 shl 8) or b2
            sb.append(B64_CHARS[(triple ushr 18) and 0x3F])
            sb.append(B64_CHARS[(triple ushr 12) and 0x3F])
            sb.append(if (has1) B64_CHARS[(triple ushr 6) and 0x3F] else '=')
            sb.append(if (has2) B64_CHARS[triple and 0x3F] else '=')
            i += 3
        }
        return sb.toString()
    }

    fun gunzipBase64(b64: String): String =
        GZIPInputStream(ByteArrayInputStream(decodeBase64(b64))).use { String(it.readBytes(), Charsets.UTF_8) }

    fun gzipToBase64(svg: String): String {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(svg.toByteArray(Charsets.UTF_8)) }
        return encodeBase64(out.toByteArray())
    }

    /** Convenience: toggles highlight visibility on a base64 `.svgz`, returning the new base64. */
    fun toggleHighlightsBase64(svgzBase64: String, hidden: Boolean): String =
        gzipToBase64(setHighlightsHidden(gunzipBase64(svgzBase64), hidden))
}
