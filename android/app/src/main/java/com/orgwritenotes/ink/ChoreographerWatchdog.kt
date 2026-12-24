package com.orgwritenotes.ink

import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Detects a wedged main-thread Choreographer: the main looper still runs, but a frame callback
 * is never delivered (a lost vsync). While wedged, batched stylus MOVE events are never consumed
 * and Android reports "not responding". On Boox E-Ink devices this has been observed with the
 * app fully idle or during rapid stylus input.
 *
 * Armed ONLY during active touch/stylus gestures plus a 1.5s settle window after
 * `ACTION_UP`/`ACTION_CANCEL` (never polling at 25Hz while idle), and inspects `ViewRootImpl`
 * reflection fields exclusively on the main thread.
 */
class ChoreographerWatchdog {
    private val main = Handler(Looper.getMainLooper())
    private var thread: HandlerThread? = null
    private var worker: Handler? = null

    @Volatile private var choreographer: Choreographer? = null

    @Volatile private var running = false

    @Volatile private var touchActive = false

    @Volatile private var settleUntilUptimeMs = 0L
    private val ticksScheduled = AtomicBoolean(false)
    private val mainProbeInFlight = AtomicBoolean(false)

    @Volatile private var lastMainMs = 0L

    @Volatile private var lastAckMs = 0L

    @Volatile private var lastRecoveryMs = 0L

    // Accessed exclusively on the main thread:
    private var rootView: View? = null
    private var viewRoot: Any? = null
    private var getRootMethod: java.lang.reflect.Method? = null
    private var batchedFlag: java.lang.reflect.Field? = null
    private var doConsume: java.lang.reflect.Method? = null
    private var pendingCountField: java.lang.reflect.Field? = null
    private var processScheduledField: java.lang.reflect.Field? = null
    private var doProcess: java.lang.reflect.Method? = null
    private var batchStuckSinceMs = 0L
    private var pendingSinceMs = 0L

    /** Call on the main thread. [decor] is the activity's decor view, used to find its ViewRootImpl. */
    fun start(decor: View) {
        if (running) return
        running = true
        activeInstance = this
        rootView = decor
        choreographer = Choreographer.getInstance()
        val now = SystemClock.uptimeMillis()
        lastMainMs = now
        lastAckMs = now
        val t = HandlerThread("choreo-watchdog").also { it.start() }
        thread = t
        worker = Handler(t.looper)
        resolveViewRootOnMain()
        // Arm for an initial 1.5s settle check on resume in case Choreographer wedged while paused,
        // then go completely idle until touch/stylus activity arrives.
        armWindow(gestureActive = false)
    }

    fun stop() {
        running = false
        touchActive = false
        settleUntilUptimeMs = 0L
        ticksScheduled.set(false)
        mainProbeInFlight.set(false)
        if (activeInstance === this) {
            activeInstance = null
        }
        main.removeCallbacksAndMessages(null)
        worker?.removeCallbacksAndMessages(null)
        thread?.quitSafely()
        thread = null
        worker = null
        rootView = null
        viewRoot = null
        choreographer = null
        batchStuckSinceMs = 0L
        pendingSinceMs = 0L
    }

    /** Called from `MainActivity.dispatchTouchEvent` so ticks run only during active gestures + settle window. */
    fun onTouchEvent(event: MotionEvent) {
        if (!running) return
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN,
            MotionEvent.ACTION_POINTER_DOWN,
            MotionEvent.ACTION_MOVE -> armWindow(gestureActive = true)
            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_CANCEL -> armWindow(gestureActive = false)
        }
    }

    fun armWindow(gestureActive: Boolean) {
        if (!running) return
        touchActive = gestureActive
        settleUntilUptimeMs = SystemClock.uptimeMillis() + SETTLE_WINDOW_MS
        if (ticksScheduled.compareAndSet(false, true)) {
            val w = worker
            if (w != null) {
                w.post(fastTick)
                w.post(tick)
            } else {
                ticksScheduled.set(false)
            }
        }
    }

    private fun isArmedNow(): Boolean {
        if (!running) return false
        return touchActive || SystemClock.uptimeMillis() < settleUntilUptimeMs
    }

    /** Resolves the current ViewRootImpl and its input-queue state via reflection (main thread ONLY). */
    private fun resolveViewRootOnMain() {
        try {
            val decor = rootView ?: return
            if (getRootMethod == null) {
                runCatching { org.lsposed.hiddenapibypass.HiddenApiBypass.addHiddenApiExemptions("Landroid/view/") }
                getRootMethod = View::class.java.getDeclaredMethod("getViewRootImpl").apply { isAccessible = true }
            }
            val root = getRootMethod?.invoke(decor) ?: return
            if (root === viewRoot) return
            val cls = root.javaClass
            batchedFlag = cls.getDeclaredField("mConsumeBatchedInputScheduled").apply { isAccessible = true }
            doConsume = cls.getDeclaredMethod("doConsumeBatchedInput", Long::class.javaPrimitiveType)
                .apply { isAccessible = true }
            pendingCountField = runCatching { cls.getDeclaredField("mPendingInputEventCount").apply { isAccessible = true } }.getOrNull()
            processScheduledField = runCatching { cls.getDeclaredField("mProcessInputEventsScheduled").apply { isAccessible = true } }.getOrNull()
            doProcess = runCatching { cls.getDeclaredMethod("doProcessInputEvents").apply { isAccessible = true } }.getOrNull()
            viewRoot = root
            Log.w(TAG, "tracking ViewRootImpl ${System.identityHashCode(root)}")
        } catch (t: Throwable) {
            Log.w(TAG, "ViewRootImpl reflection unavailable", t)
        }
    }

    /** Runs exclusively on the main thread: checks queued/batched ViewRootImpl input state safely. */
    private val mainInputProbeRunnable = Runnable {
        mainProbeInFlight.set(false)
        if (!running) return@Runnable
        lastMainMs = SystemClock.uptimeMillis()
        resolveViewRootOnMain()
        checkBatchedInputOnMain()
        checkPendingInputOnMain()
    }

    private fun checkPendingInputOnMain() {
        val root = viewRoot ?: return
        val count = try { pendingCountField?.getInt(root) ?: 0 } catch (_: Throwable) { 0 }
        val now = SystemClock.uptimeMillis()
        if (count <= 0) {
            pendingSinceMs = 0L
            return
        }
        if (pendingSinceMs == 0L) {
            pendingSinceMs = now
            return
        }
        if (now - pendingSinceMs >= BATCH_STUCK_MS) {
            @Suppress("UNUSED_VARIABLE")
            val scheduled = try { processScheduledField?.getBoolean(root) } catch (_: Throwable) { null }
            pendingSinceMs = 0L
            try {
                doProcess?.invoke(root)
            } catch (t: Throwable) {
                Log.w(TAG, "manual process failed", t)
            }
        }
    }

    private fun checkBatchedInputOnMain() {
        val root = viewRoot ?: return
        val flag = batchedFlag ?: return
        val stuck = try { flag.getBoolean(root) } catch (_: Throwable) { false }
        val now = SystemClock.uptimeMillis()
        if (!stuck) {
            batchStuckSinceMs = 0L
            return
        }
        if (batchStuckSinceMs == 0L) {
            batchStuckSinceMs = now
            return
        }
        if (now - batchStuckSinceMs >= BATCH_STUCK_MS) {
            batchStuckSinceMs = 0L
            try {
                doConsume?.invoke(root, System.nanoTime())
            } catch (t: Throwable) {
                Log.w(TAG, "manual consume failed", t)
            }
        }
    }

    /** Polls during active gestures + settle window so queued pen events release within ~100ms. */
    private val fastTick = object : Runnable {
        override fun run() {
            if (!isArmedNow()) {
                ticksScheduled.set(false)
                main.post {
                    batchStuckSinceMs = 0L
                    pendingSinceMs = 0L
                }
                return
            }
            if (mainProbeInFlight.compareAndSet(false, true)) {
                main.post(mainInputProbeRunnable)
            }
            worker?.postDelayed(this, FAST_TICK_MS)
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!isArmedNow()) {
                ticksScheduled.set(false)
                return
            }
            val probeStart = SystemClock.uptimeMillis()
            main.post {
                if (!running) return@post
                resolveViewRootOnMain()
                lastMainMs = SystemClock.uptimeMillis()
                choreographer?.postFrameCallback { lastAckMs = SystemClock.uptimeMillis() }
            }
            worker?.postDelayed({ check(probeStart) }, CHECK_DELAY_MS)
            worker?.postDelayed(this, TICK_MS)
        }
    }

    private fun check(probeStart: Long) {
        if (!running) return
        val mainAlive = lastMainMs >= probeStart
        val frameAcked = lastAckMs >= probeStart
        if (mainAlive && !frameAcked) {
            val now = SystemClock.uptimeMillis()
            if (now - lastRecoveryMs < RECOVERY_COOLDOWN_MS) return
            lastRecoveryMs = now
            Log.w(TAG, "Choreographer wedged: main alive, no frame for ${now - probeStart}ms; resetting")
            main.post { recover() }
        }
    }

    private fun recover() {
        val c = choreographer ?: return
        try {
            runCatching { org.lsposed.hiddenapibypass.HiddenApiBypass.addHiddenApiExemptions("Landroid/view/Choreographer;") }
            val f = Choreographer::class.java.getDeclaredField("mFrameScheduled")
            f.isAccessible = true
            Log.w(TAG, "mFrameScheduled was ${f.getBoolean(c)}")
            f.setBoolean(c, false)
        } catch (t: Throwable) {
            Log.w(TAG, "could not reset mFrameScheduled", t)
        }
        val posted = SystemClock.uptimeMillis()
        c.postFrameCallback {
            Log.w(TAG, "frame delivered ${SystemClock.uptimeMillis() - posted}ms after recovery")
            lastAckMs = SystemClock.uptimeMillis()
        }
    }

    companion object {
        private const val TAG = "ChoreoWd"
        private const val TICK_MS = 500L
        private const val CHECK_DELAY_MS = 600L
        private const val RECOVERY_COOLDOWN_MS = 1500L
        private const val BATCH_STUCK_MS = 80L
        private const val FAST_TICK_MS = 40L
        private const val SETTLE_WINDOW_MS = 1500L

        @Volatile
        private var activeInstance: ChoreographerWatchdog? = null

        internal fun notifyTouchGesture(active: Boolean) {
            activeInstance?.armWindow(gestureActive = active)
        }
    }
}
