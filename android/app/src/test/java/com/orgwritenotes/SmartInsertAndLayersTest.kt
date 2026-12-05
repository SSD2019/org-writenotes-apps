package com.orgwritenotes

import com.orgwritenotes.ink.OcrSmartInsert
import com.orgwritenotes.ink.SketchMerge
import com.orgwritenotes.ink.SvgLayers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OcrSmartInsertTest {
    @Test
    fun parsesCheckboxes() {
        assertEquals(OcrSmartInsert.Checkbox(false, "buy milk"), OcrSmartInsert.parseCheckbox("[ ] buy milk"))
        assertEquals(OcrSmartInsert.Checkbox(false, "buy milk"), OcrSmartInsert.parseCheckbox("[] buy milk"))
        assertEquals(OcrSmartInsert.Checkbox(true, "done"), OcrSmartInsert.parseCheckbox("[x] done"))
        assertEquals(OcrSmartInsert.Checkbox(true, "done"), OcrSmartInsert.parseCheckbox("☑ done"))
        assertNull(OcrSmartInsert.parseCheckbox("[ ]"))
        assertNull(OcrSmartInsert.parseCheckbox("plain text"))
    }

    @Test
    fun detectsMathIncludingCapitalizedGreek() {
        assertTrue(OcrSmartInsert.looksLikeMath("x^2 + 3 = 7"))
        assertTrue(OcrSmartInsert.looksLikeMath("a/b"))
        assertTrue(OcrSmartInsert.looksLikeMath("Alpha + Beta = 1"))
        assertTrue(OcrSmartInsert.looksLikeMath("Alpha + Beta + Gamma = 1"))
        assertFalse(OcrSmartInsert.looksLikeMath("Meeting notes about the quarterly roadmap"))
        assertFalse(OcrSmartInsert.looksLikeMath(""))
    }

    @Test
    fun convertsToLatex() {
        assertEquals("x^{2} + 1", OcrSmartInsert.toLatex("x^2 + 1"))
        assertEquals("\\frac{a}{b}", OcrSmartInsert.toLatex("a/b"))
        assertEquals("\\frac{a+b}{c}", OcrSmartInsert.toLatex("(a+b)/c"))
        assertEquals("\\sqrt{x}", OcrSmartInsert.toLatex("sqrt(x)"))
        assertEquals("\\frac{1}{\\sqrt{x}}", OcrSmartInsert.toLatex("1/sqrt(x)"))
        assertEquals("\\frac{x^{2}}{y}", OcrSmartInsert.toLatex("x^2/y"))
        assertEquals("\\alpha + \\beta = 1", OcrSmartInsert.toLatex("Alpha + Beta = 1"))
        assertEquals("a \\le b", OcrSmartInsert.toLatex("a <= b").trim())
        assertEquals("2 \\cdot 3", OcrSmartInsert.toLatex("2*3"))
        assertEquals("\\(x^{n}\\)", OcrSmartInsert.toLatexParagraph("x^n"))
        assertTrue(OcrSmartInsert.toLatex("2 pi r").contains("\\pi"))
    }
}

class SvgLayersTest {
    private val svg = """<svg><g class="write-content">
        <g class="ruleline customruling">
            <path d="M0 40 H1200" stroke="#94A3B8" stroke-opacity="0.35" stroke-width="12"/>
            <g class="nested-grid"><path d="M0 80 H1200" stroke-opacity="0.25" fill-opacity="0.25"/></g>
        </g>
        <path class="yrule" d="M0 120 H1200" stroke-opacity="0.30" stroke-width="16"/>
        <path d="M0 0" stroke="#000" stroke-opacity="1" stroke-width="2.5"/>
        <path d="M0 5" stroke="#000" stroke-opacity="0.6" stroke-width="2.0"/>
        <path d="M1 1" stroke="#ff0" stroke-opacity="0.4" stroke-width="14"/>
        <path d="M2 2" class="write-highlighter" stroke="#ff0" stroke-opacity="0.4" ></path>
        </g></svg>"""

    @Test
    fun countsHighlightsWhileIgnoringRulelinesAndThinPen() {
        assertEquals(2, SvgLayers.countHighlights(svg))
    }

    @Test
    fun hideAndShowRoundTripsWithoutTouchingRulelines() {
        val hidden = SvgLayers.setHighlightsHidden(svg, true)
        assertEquals(2, Regex("display=\"none\"").findAll(hidden).count())
        assertTrue(SvgLayers.highlightsHidden(hidden))
        // Ruleline paths and normal ink strokes must never receive display="none"
        assertFalse(hidden.substringBefore("M1 1").contains("display="))
        val shown = SvgLayers.setHighlightsHidden(hidden, false)
        assertFalse(shown.contains("display="))
        assertFalse(SvgLayers.highlightsHidden(shown))
        // Hiding twice must not duplicate the attribute.
        assertEquals(hidden, SvgLayers.setHighlightsHidden(hidden, true))
    }

    @Test
    fun gzipBase64RoundTrip() {
        val b64 = SvgLayers.gzipToBase64(svg)
        assertNotNull(b64)
        assertEquals(svg, SvgLayers.gunzipBase64(b64))
        val toggled = SvgLayers.gunzipBase64(SvgLayers.toggleHighlightsBase64(b64, true))
        assertTrue(SvgLayers.highlightsHidden(toggled))
    }
}

class SketchMergeRulelineAndHeightTest {
    private fun ruledDoc(widthFirst: Boolean, w: Int, h: Int, rulePathD: String, userStroke: String): String {
        val pageAttrs = if (widthFirst) {
            """class="write-page" width="${w}px" height="${h}px""""
        } else {
            """height="${h}px" x="0" width="${w}px" class="write-page""""
        }
        return """
            <svg id="write-document" xmlns="http://www.w3.org/2000/svg">
            <svg $pageAttrs>
              <g class="write-content write-v3" xruling="40" yruling="40">
                <g class="ruleline customruling">
                  <rect class="pagerect" x="0" y="0" width="$w" height="$h" />
                  <path id="r_1" d="$rulePathD" stroke-opacity="0.35" />
                  <g class="dots-band"><path id="r_2" d="${rulePathD} Z" stroke-opacity="0.35" /></g>
                </g>
                $userStroke
              </g>
            </svg>
            </svg>
        """.trimIndent()
    }

    @Test
    fun mergeDifferentHeightsNeverCountsOrDuplicatesRulelines() {
        val shorter = ruledDoc(
            widthFirst = true,
            w = 1200,
            h = 600,
            rulePathD = "M0 40 H1200 M0 80 H1200",
            userStroke = """<path id="s_1" class="write-round-pen" d="M10 20 L30 40" />"""
        )
        val taller = ruledDoc(
            widthFirst = false, // height before width & class="write-page" at end
            w = 1200,
            h = 1800,
            rulePathD = "M0 40 H1200 M0 80 H1200 M0 1200 H1200",
            userStroke = """<path id="s_1" class="write-round-pen" d="M50 60 L70 80" />"""
        )

        val merged = SketchMerge.mergeSvg(shorter, taller)
        assertNotNull(merged)
        merged!!
        // Taller page (1800px) must win as base despite height attribute coming before width.
        assertTrue(merged.svg.contains("""height="1800px""""))
        // Only real user strokes are counted—procedural ruleline paths are ignored!
        assertEquals(1, merged.baseStrokes)
        assertEquals(1, merged.addedStrokes)
        // Both user strokes exist in merged output, and shorter's ruleline paths were NOT copied in.
        assertTrue(merged.svg.contains("M50 60 L70 80"))
        assertTrue(merged.svg.contains("M10 20 L30 40"))
        assertFalse(merged.svg.contains("m1_r_1"))
        assertFalse(merged.svg.contains("m1_r_2"))
        assertEquals(1, Regex("""id="r_1"""").findAll(merged.svg).count())
    }
}
