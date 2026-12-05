package com.orgwritenotes.ink

import android.content.Context
import kotlin.math.PI
import kotlin.math.hypot
import kotlin.math.pow

/**
 * B6: user-tunable input shaping applied before points reach the native pen engine.
 * Values are process-wide and persisted in SharedPreferences.
 */
object StrokeTuning {
    private const val PREFS = "org_writenotes_prefs"

    /** 0.5 (soft: light pressure gives thicker ink) … 2.0 (firm). 1.0 = linear. */
    @Volatile var pressureGamma: Float = 1.0f

    /** 0 = raw input, up to 0.85 = heavy adaptive 1€ / EMA smoothing. */
    @Volatile var smoothing: Float = 0.0f

    /** When false, stylus tilt is ignored (nib shape stays constant). */
    @Volatile var tiltEnabled: Boolean = true

    fun curve(pressure: Float): Float =
        pressure.coerceIn(0.0f, 1.0f).toDouble().pow(pressureGamma.toDouble()).toFloat().coerceIn(0.05f, 1.0f)

    fun tilt(tilt: Float): Float = if (tiltEnabled) tilt else 0f

    fun load(context: Context) {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        pressureGamma = p.getFloat("tune_pressure_gamma", 1.0f).coerceIn(0.5f, 2.0f)
        smoothing = p.getFloat("tune_smoothing", 0.0f).coerceIn(0.0f, 0.85f)
        tiltEnabled = p.getBoolean("tune_tilt", true)
    }

    fun save(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putFloat("tune_pressure_gamma", pressureGamma)
            .putFloat("tune_smoothing", smoothing)
            .putBoolean("tune_tilt", tiltEnabled)
            .apply()
    }

    /**
     * Adaptive 1€ Filter (Casiez, Roussel, Vogel, CHI 2012) for one stroke when valid sample
     * timestamps (`timestampMs >= 0.0` and `dt in 0.1..200.0`) are provided, with seamless fallback
     * to exponential moving average (EMA) when `timestampMs < 0.0`.
     *
     * Maps [smoothing] in `(0..0.85]` to `minCutoff` and `beta` so slow careful strokes have strong
     * tremor/jitter suppression while fast handwriting has near-zero phase lag.
     */
    class Smoother {
        companion object {
            private const val D_CUTOFF_HZ = 1.0
            private const val MAX_SMOOTHING = 0.85f

            private fun oneEuroAlpha(dtSec: Double, cutoffHz: Double): Double {
                val tau = 1.0 / (2.0 * PI * cutoffHz.coerceAtLeast(0.01))
                return 1.0 / (1.0 + tau / dtSec)
            }
        }

        var sx = 0f
            private set
        var sy = 0f
            private set

        private var prevRawX = 0f
        private var prevRawY = 0f
        private var edx = 0.0
        private var edy = 0.0
        private var hasDerivative = false
        private var lastTimestampMs = -1.0

        @JvmOverloads
        fun reset(x: Float, y: Float, timestampMs: Double = -1.0) {
            sx = x
            sy = y
            prevRawX = x
            prevRawY = y
            edx = 0.0
            edy = 0.0
            hasDerivative = false
            lastTimestampMs = timestampMs
        }

        /** Updates [sx] and [sy] in-place without allocating a Pair. */
        @JvmOverloads
        fun update(x: Float, y: Float, timestampMs: Double = -1.0) {
            val a = smoothing.coerceIn(0f, MAX_SMOOTHING)
            if (a <= 0f) {
                sx = x
                sy = y
                prevRawX = x
                prevRawY = y
                if (timestampMs >= 0.0) {
                    lastTimestampMs = timestampMs
                }
                return
            }

            if (timestampMs >= 0.0) {
                val prevTs = lastTimestampMs
                lastTimestampMs = timestampMs
                val dtMs = if (prevTs >= 0.0) timestampMs - prevTs else -1.0
                if (dtMs in 0.1..200.0) {
                    val dtSec = dtMs / 1000.0
                    val rawDx = (x - prevRawX) / dtSec
                    val rawDy = (y - prevRawY) / dtSec
                    val alphaD = oneEuroAlpha(dtSec, D_CUTOFF_HZ)
                    if (!hasDerivative) {
                        edx = rawDx
                        edy = rawDy
                        hasDerivative = true
                    } else {
                        edx = alphaD * rawDx + (1.0 - alphaD) * edx
                        edy = alphaD * rawDy + (1.0 - alphaD) * edy
                    }
                    val speed = hypot(edx, edy)
                    val norm = (a / MAX_SMOOTHING).toDouble()
                    // Heavy smoothing -> minCutoff ~0.75 Hz (silky slow strokes), beta ~0.028 (crisp fast strokes)
                    val minCutoff = 10.0 - 9.25 * norm
                    val beta = 0.045 - 0.017 * norm
                    val cutoff = minCutoff + beta * speed
                    val alpha = oneEuroAlpha(dtSec, cutoff).toFloat()
                    sx += alpha * (x - sx)
                    sy += alpha * (y - sy)
                    prevRawX = x
                    prevRawY = y
                    return
                }
                hasDerivative = false
            }

            // EMA fallback when timestampMs < 0 (or outside 0.1..200.0 ms interval)
            sx = sx * a + x * (1f - a)
            sy = sy * a + y * (1f - a)
            prevRawX = x
            prevRawY = y
        }

        fun apply(x: Float, y: Float): Pair<Float, Float> {
            update(x, y)
            return Pair(sx, sy)
        }

        fun apply(x: Float, y: Float, timestampMs: Double): Pair<Float, Float> {
            update(x, y, timestampMs)
            return Pair(sx, sy)
        }
    }
}
