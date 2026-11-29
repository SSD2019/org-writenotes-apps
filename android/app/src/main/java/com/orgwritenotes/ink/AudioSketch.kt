package com.orgwritenotes.ink

import android.content.Context
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.Build
import android.os.SystemClock
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject

/** One recorded take: the audio file plus the offsets (ms from start) at which strokes were committed. */
data class AudioSession(
    val sketch: String,
    val audioPath: String,
    val startedAtEpochMs: Long,
    val durationMs: Long,
    val strokeOffsetsMs: List<Long>
) {
    /** Offset of the first stroke strictly after [positionMs], or null. */
    fun nextStroke(positionMs: Long): Long? = strokeOffsetsMs.firstOrNull { it > positionMs + 250 }

    /** Offset of the last stroke strictly before [positionMs] (with a little slack), or 0. */
    fun previousStroke(positionMs: Long): Long = strokeOffsetsMs.lastOrNull { it < positionMs - 1000 } ?: 0L

    fun toJson(): JSONObject = JSONObject()
        .put("sketch", sketch).put("audioPath", audioPath)
        .put("startedAt", startedAtEpochMs).put("durationMs", durationMs)
        .put("strokes", JSONArray(strokeOffsetsMs))

    companion object {
        fun fromJson(o: JSONObject): AudioSession {
            val arr = o.optJSONArray("strokes") ?: JSONArray()
            return AudioSession(
                sketch = o.optString("sketch"),
                audioPath = o.optString("audioPath"),
                startedAtEpochMs = o.optLong("startedAt"),
                durationMs = o.optLong("durationMs"),
                strokeOffsetsMs = (0 until arr.length()).map { arr.getLong(it) }
            )
        }
    }
}

/**
 * E1: records microphone audio while you write and logs when each stroke is committed, so playback
 * can jump between strokes. Audio stays on the tablet (`files/audio/`); only sketches sync to Emacs.
 */
object AudioSketchRecorder {
    private var recorder: MediaRecorder? = null
    private var player: MediaPlayer? = null
    private var currentFile: File? = null
    private var currentSketch: String? = null
    private var startElapsed = 0L
    private var startEpoch = 0L
    private val strokeOffsets = mutableListOf<Long>()

    private val _recording = MutableStateFlow(false)
    val recording: StateFlow<Boolean> = _recording

    private fun dir(context: Context) = File(context.filesDir, "audio").apply { mkdirs() }

    private fun indexFile(context: Context, sketch: String) =
        File(dir(context), sketch.substringBeforeLast('.') + ".sessions.json")

    @Synchronized
    fun start(context: Context, sketch: String): Boolean {
        if (recorder != null) return false
        val file = File(dir(context), sketch.substringBeforeLast('.') + "-${System.currentTimeMillis()}.m4a")
        @Suppress("DEPRECATION")
        val r = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(context) else MediaRecorder()
        return try {
            r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setOutputFile(file.absolutePath)
            r.prepare()
            r.start()
            recorder = r
            currentFile = file
            currentSketch = sketch
            strokeOffsets.clear()
            startElapsed = SystemClock.elapsedRealtime()
            startEpoch = System.currentTimeMillis()
            _recording.value = true
            true
        } catch (_: Exception) {
            runCatching { r.release() }
            file.delete()
            false
        }
    }

    /** Called whenever a stroke is committed on [sketch]; ignored unless recording that sketch. */
    @Synchronized
    fun noteStroke(sketch: String) {
        if (_recording.value && sketch == currentSketch) {
            strokeOffsets.add(SystemClock.elapsedRealtime() - startElapsed)
        }
    }

    @Synchronized
    fun stop(context: Context): AudioSession? {
        val r = recorder ?: return null
        val file = currentFile
        val sketch = currentSketch
        val stopped = runCatching { r.stop() }.isSuccess
        runCatching { r.release() }
        recorder = null
        _recording.value = false
        if (!stopped || file == null || sketch == null) {
            // Recording too short or failed: the .m4a is invalid, don't index it.
            file?.delete()
            return null
        }
        val session = AudioSession(
            sketch, file.absolutePath, startEpoch,
            SystemClock.elapsedRealtime() - startElapsed, strokeOffsets.toList()
        )
        val idx = indexFile(context, sketch)
        val arr = runCatching { JSONArray(idx.readText()) }.getOrDefault(JSONArray())
        arr.put(session.toJson())
        idx.writeText(arr.toString())
        return session
    }

    fun sessions(context: Context, sketch: String): List<AudioSession> {
        val idx = indexFile(context, sketch)
        if (!idx.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(idx.readText())
            (0 until arr.length()).map { AudioSession.fromJson(arr.getJSONObject(it)) }
                .filter { File(it.audioPath).exists() }
        }.getOrDefault(emptyList())
    }

    @Synchronized
    fun play(session: AudioSession, fromMs: Long = 0L, onDone: () -> Unit = {}): Boolean {
        stopPlayback()
        val mp = MediaPlayer()
        return try {
            mp.setDataSource(session.audioPath)
            mp.prepare()
            if (fromMs > 0L) mp.seekTo(fromMs.toInt())
            mp.setOnCompletionListener {
                stopPlayback()
                onDone()
            }
            mp.setOnErrorListener { _, _, _ ->
                stopPlayback()
                onDone()
                true
            }
            mp.start()
            player = mp
            true
        } catch (_: Exception) {
            runCatching { mp.release() }
            player = null
            onDone()
            false
        }
    }

    @Synchronized
    fun positionMs(): Long = runCatching { player?.currentPosition?.toLong() ?: 0L }.getOrDefault(0L)

    @Synchronized
    fun isPlaying(): Boolean = runCatching { player?.isPlaying == true }.getOrDefault(false)

    @Synchronized
    fun seekTo(ms: Long) {
        runCatching { player?.seekTo(ms.coerceAtLeast(0L).toInt()) }
    }

    @Synchronized
    fun stopPlayback() {
        val p = player ?: return
        player = null
        runCatching { p.stop() }
        runCatching { p.release() }
    }
}

