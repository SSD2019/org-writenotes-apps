package com.orgwritenotes.ink

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class StrokeTuningAndOcrTest {

    @After
    fun resetStrokeTuning() {
        StrokeTuning.smoothing = 0.0f
        StrokeTuning.pressureGamma = 1.0f
        StrokeTuning.tiltEnabled = true
    }

    @Test
    fun oneEuroFilterSuppressesSlowJitterWhileTrackingFastStrokesClosely() {
        StrokeTuning.smoothing = 0.80f

        // 1. Slow stationary/careful stroke with +/- 3px tremor at 120 Hz (8ms steps)
        val slow = StrokeTuning.Smoother()
        slow.reset(100f, 100f, 0.0)
        var maxDeviationSlow = 0f
        for (step in 1..20) {
            val jitter = if (step % 2 == 0) 3.0f else -3.0f
            slow.update(100f + jitter, 100f, step * 8.0)
            if (step >= 5) {
                maxDeviationSlow = maxOf(maxDeviationSlow, abs(slow.sx - 100f))
            }
        }
        // Heavy 1€ smoothing at near-zero velocity attenuates +/-3px tremor strongly (< 1.0px)
        assertTrue("Expected slow jitter < 1.0px, got $maxDeviationSlow", maxDeviationSlow < 1.0f)

        // 2. Fast handwriting sweep (24px per 8ms = 3000 px/s) vs legacy fixed EMA lag
        val fastOneEuro = StrokeTuning.Smoother()
        val fastEma = StrokeTuning.Smoother()
        fastOneEuro.reset(0f, 0f, 0.0)
        fastEma.reset(0f, 0f) // timestampMs = -1.0 -> EMA fallback
        var targetX = 0f
        for (step in 1..12) {
            targetX = step * 24f
            fastOneEuro.update(targetX, 0f, step * 8.0)
            fastEma.update(targetX, 0f) // EMA fallback
        }
        val oneEuroLag = abs(targetX - fastOneEuro.sx)
        val emaLag = abs(targetX - fastEma.sx)
        assertTrue(
            "1€ filter lag ($oneEuroLag) should be much smaller than fixed EMA lag ($emaLag) on fast strokes",
            oneEuroLag < emaLag * 0.45f
        )
    }

    @Test
    fun smootherFallsBackToEmaWithoutTimestampsAndPassesThroughWhenZero() {
        StrokeTuning.smoothing = 0.5f
        val ema = StrokeTuning.Smoother()
        ema.reset(0f, 0f)
        val (x1, y1) = ema.apply(10f, 20f)
        assertEquals(5f, x1, 0.001f)
        assertEquals(10f, y1, 0.001f)

        StrokeTuning.smoothing = 0.0f
        val raw = StrokeTuning.Smoother()
        raw.reset(0f, 0f, 0.0)
        raw.update(42f, 84f, 8.0)
        assertEquals(42f, raw.sx, 0.001f)
        assertEquals(84f, raw.sy, 0.001f)
    }

    @Test
    fun handwritingOcrPreservesClosedLoopsAndRecognizesCheckboxesAndDigits() {
        // Centerline closed circle (12 points, fill="none") must NOT be sliced in half!
        val circleSvg = """
            <svg><g class="write-content">
              <path fill="none" stroke="#000" d="M 50 10 L 65 14 L 76 25 L 80 40 L 76 55 L 65 66 L 50 70 L 35 66 L 24 55 L 20 40 L 24 25 L 35 14 Z"/>
            </g></svg>
        """.trimIndent()
        assertEquals("o", HandwritingOcrEngine.recognizeSvgFragment(circleSvg))

        // Drawn square checkbox followed by 'o' -> "[ ] o", which OcrSmartInsert parses as unchecked checkbox!
        val uncheckedBoxSvg = """
            <svg><g class="write-content">
              <path fill="none" stroke="#000" d="M 10 10 L 40 10 L 40 40 L 10 40 L 10 10"/>
              <path fill="none" stroke="#000" d="M 95 10 L 110 15 L 115 25 L 110 35 L 95 40 L 80 35 L 75 25 L 80 15 Z"/>
            </g></svg>
        """.trimIndent()
        val uncheckedText = HandwritingOcrEngine.recognizeSvgFragment(uncheckedBoxSvg)
        val parsedUnchecked = OcrSmartInsert.parseCheckbox(uncheckedText)
        assertNotNull("Expected checkbox from '$uncheckedText'", parsedUnchecked)
        assertEquals(false, parsedUnchecked?.checked)

        // Drawn square checkbox with inner 'x' followed by 'o' -> "[x] o"
        val checkedBoxSvg = """
            <svg><g class="write-content">
              <path fill="none" stroke="#000" d="M 10 10 L 40 10 L 40 40 L 10 40 Z"/>
              <path fill="none" stroke="#000" d="M 15 15 L 35 35"/>
              <path fill="none" stroke="#000" d="M 35 15 L 15 35"/>
              <path fill="none" stroke="#000" d="M 95 10 L 110 15 L 115 25 L 110 35 L 95 40 L 80 35 L 75 25 L 80 15 Z"/>
            </g></svg>
        """.trimIndent()
        val checkedText = HandwritingOcrEngine.recognizeSvgFragment(checkedBoxSvg)
        val parsedChecked = OcrSmartInsert.parseCheckbox(checkedText)
        assertNotNull("Expected checked checkbox from '$checkedText'", parsedChecked)
        assertEquals(true, parsedChecked?.checked)

        // Drawn '7' digit
        val sevenSvg = """
            <svg><g class="write-content">
              <path fill="none" stroke="#000" d="M 10 10 L 42 10 L 22 60"/>
            </g></svg>
        """.trimIndent()
        assertEquals("7", HandwritingOcrEngine.recognizeSvgFragment(sevenSvg))
    }
}
