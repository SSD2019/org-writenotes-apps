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
 * derived from the document: a `<path>` whose `stroke-opacity` is below 0.95 is a highlight. Hiding
 * sets `display="none"` on those paths (persisted in the file, reversible).
 */
object SvgLayers {
    private val pathTag = Regex("""<path\b[^>]*>""")
    private val strokeOpacity = Regex("""stroke-opacity\s*=\s*"([0-9.]+)"""")
    private val hiddenAttr = Regex("""\s+display\s*=\s*"none"""")

    fun isHighlight(tag: String): Boolean {
        val op = strokeOpacity.find(tag)?.groupValues?.get(1)?.toFloatOrNull() ?: return false
        return op < 0.95f
    }

    fun countHighlights(svg: String): Int = pathTag.findAll(svg).count { isHighlight(it.value) }

    fun highlightsHidden(svg: String): Boolean =
        pathTag.findAll(svg).filter { isHighlight(it.value) }.let { seq ->
            val tags = seq.toList()
            tags.isNotEmpty() && tags.all { hiddenAttr.containsMatchIn(it.value) }
        }

    fun setHighlightsHidden(svg: String, hidden: Boolean): String =
        pathTag.replace(svg) { m ->
            val tag = m.value
            if (!isHighlight(tag)) tag
            else {
                val cleaned = hiddenAttr.replace(tag, "")
                if (!hidden) cleaned
                else {
                    val selfClosing = cleaned.endsWith("/>")
                    val body = cleaned.removeSuffix(if (selfClosing) "/>" else ">").trimEnd()
                    body + " display=\"none\"" + if (selfClosing) "/>" else ">"
                }
            }
        }

    private const val B64_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    private val b64DecodeTable = IntArray(128) { -1 }.apply {
        for (i in B64_CHARS.indices) this[B64_CHARS[i].code] = i
    }

    private fun decodeBase64(b64: String): ByteArray {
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

    private fun encodeBase64(bytes: ByteArray): String {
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
