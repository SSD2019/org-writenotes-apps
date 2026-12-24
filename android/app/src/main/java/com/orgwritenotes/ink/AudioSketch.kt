package com.orgwritenotes.ink

import android.content.Context
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.Build
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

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
        .put("sketch", sketch)
        .put("audioPath", audioPath)
        .put("startedAt", startedAtEpochMs)
        .put("durationMs", durationMs)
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
    private var isPreparing: Boolean = false
    private var pendingSeekMs: Long = -1L
    private var activeSession: AudioSession? = null
    private var currentFile: File? = null
    private var currentSketch: String? = null
    private var startElapsed = 0L
    private var startEpoch = 0L
    private val strokeOffsets = mutableListOf<Long>()

    private val _recording = MutableStateFlow(false)
    val recording: StateFlow<Boolean> = _recording

    private fun dir(context: Context) = File(context.filesDir, "audio").apply { mkdirs() }

    private fun sketchStem(sketch: String): String = sketch.substringBeforeLast('.')

    private fun indexFile(context: Context, sketch: String) =
        File(dir(context), "${sketchStem(sketch)}.sessions.json")

    private fun writeIndexAtomically(idx: File, content: String) {
        val parent = idx.parentFile?.apply { mkdirs() } ?: return
        val tmp = File(parent, "${idx.name}.${UUID.randomUUID()}.tmp")
        val bytes = content.toByteArray(Charsets.UTF_8)
        try {
            FileOutputStream(tmp).use { fos ->
                fos.write(bytes)
                fos.flush()
                runCatching { fos.fd.sync() }
            }
            if (!tmp.renameTo(idx)) {
                FileOutputStream(idx).use { fos ->
                    fos.write(bytes)
                    fos.flush()
                    runCatching { fos.fd.sync() }
                }
                tmp.delete()
            }
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            throw t
        }
    }

    @Synchronized
    fun start(context: Context, sketch: String): Boolean {
        if (recorder != null) return false
        val file = File(dir(context), "${sketchStem(sketch)}-${System.currentTimeMillis()}.m4a")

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
        currentFile = null
        currentSketch = null
        _recording.value = false
        if (!stopped || file == null || sketch == null) {
            // Recording too short or failed: the .m4a is invalid, don't index it.
            file?.delete()
            return null
        }
        val session = AudioSession(
            sketch = sketch,
            audioPath = file.absolutePath,
            startedAtEpochMs = startEpoch,
            durationMs = SystemClock.elapsedRealtime() - startElapsed,
            strokeOffsetsMs = strokeOffsets.toList()
        )
        val idx = indexFile(context, sketch)
        val arr = runCatching { JSONArray(idx.readText(Charsets.UTF_8)) }.getOrDefault(JSONArray())
        arr.put(session.toJson())
        runCatching { writeIndexAtomically(idx, arr.toString()) }
        return session
    }

    @Synchronized
    fun sessions(context: Context, sketch: String): List<AudioSession> {
        val idx = indexFile(context, sketch)
        if (!idx.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(idx.readText(Charsets.UTF_8))
            (0 until arr.length()).map { AudioSession.fromJson(arr.getJSONObject(it)) }
                .filter { File(it.audioPath).exists() }
        }.getOrDefault(emptyList())
    }

    @Synchronized
    fun play(session: AudioSession, fromMs: Long = 0L, onDone: () -> Unit = {}): Boolean {
        stopPlayback()
        val f = File(session.audioPath)
        if (!f.exists()) return false
        val mp = MediaPlayer()
        return try {
            mp.setDataSource(session.audioPath)
            pendingSeekMs = fromMs
            isPreparing = true
            activeSession = session
            player = mp
            mp.setOnPreparedListener { preparedMp ->
                var startFailed = false
                synchronized(this@AudioSketchRecorder) {
                    if (player !== preparedMp) return@setOnPreparedListener
                    isPreparing = false
                    val seekTarget = pendingSeekMs
                    pendingSeekMs = -1L
                    try {
                        if (seekTarget > 0L) {
                            preparedMp.seekTo(seekTarget.toInt())
                        }
                        preparedMp.start()
                    } catch (_: Exception) {
                        stopPlayback()
                        startFailed = true
                    }
                }
                if (startFailed) {
                    onDone()
                }
            }
            mp.setOnCompletionListener { completedMp ->
                var matched = false
                synchronized(this@AudioSketchRecorder) {
                    if (player === completedMp) {
                        stopPlayback()
                        matched = true
                    }
                }
                if (matched) onDone()
            }
            mp.setOnErrorListener { errMp, _, _ ->
                var matched = false
                synchronized(this@AudioSketchRecorder) {
                    if (player === errMp) {
                        stopPlayback()
                        matched = true
                    }
                }
                if (matched) onDone()
                true
            }
            mp.prepareAsync()
            true
        } catch (_: Exception) {
            isPreparing = false
            pendingSeekMs = -1L
            activeSession = null
            player = null
            runCatching { mp.release() }
            onDone()
            false
        }
    }

    @Synchronized
    fun deleteSession(context: Context, session: AudioSession): Boolean {
        if (activeSession?.audioPath == session.audioPath) {
            stopPlayback()
        }
        val audioFile = File(session.audioPath)
        val fileDeleted = !audioFile.exists() || runCatching { audioFile.delete() }.getOrDefault(false)
        val idx = indexFile(context, session.sketch)
        var removedFromIndex = false
        if (idx.exists()) {
            runCatching {
                val arr = JSONArray(idx.readText(Charsets.UTF_8))
                val kept = JSONArray()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val parsed = AudioSession.fromJson(obj)
                    if (parsed.audioPath == session.audioPath ||
                        (parsed.sketch == session.sketch && parsed.startedAtEpochMs == session.startedAtEpochMs)
                    ) {
                        removedFromIndex = true
                    } else {
                        kept.put(obj)
                    }
                }
                if (kept.length() == 0) {
                    idx.delete()
                } else {
                    writeIndexAtomically(idx, kept.toString())
                }
            }
        }
        return fileDeleted || removedFromIndex
    }

    @Synchronized
    fun deleteAllForSketch(context: Context, sketch: String) {
        if (_recording.value && currentSketch == sketch) {
            val r = recorder
            val f = currentFile
            recorder = null
            currentFile = null
            currentSketch = null
            _recording.value = false
            runCatching { r?.stop() }
            runCatching { r?.release() }
            runCatching { f?.delete() }
        }
        if (activeSession?.sketch == sketch) {
            stopPlayback()
        }
        val idx = indexFile(context, sketch)
        if (idx.exists()) {
            runCatching {
                val arr = JSONArray(idx.readText(Charsets.UTF_8))
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val path = obj.optString("audioPath", "")
                    if (path.isNotEmpty()) {
                        runCatching { File(path).delete() }
                    }
                }
            }
            runCatching { idx.delete() }
        }
        val audioDir = File(context.filesDir, "audio")
        if (audioDir.exists()) {
            val prefix = "${sketchStem(sketch)}-"
            val idxPrefix = "${sketchStem(sketch)}.sessions.json"
            audioDir.listFiles()?.forEach { f ->
                if (f.name.startsWith(prefix) || f.name.startsWith(idxPrefix)) {
                    runCatching { f.delete() }
                }
            }
        }
    }

    @Synchronized
    fun positionMs(): Long = runCatching {
        if (isPreparing) pendingSeekMs.coerceAtLeast(0L) else player?.currentPosition?.toLong() ?: 0L
    }.getOrDefault(0L)

    @Synchronized
    fun isPlaying(): Boolean = runCatching { isPreparing || player?.isPlaying == true }.getOrDefault(false)

    @Synchronized
    fun seekTo(ms: Long) {
        val clamped = ms.coerceAtLeast(0L)
        if (isPreparing) {
            pendingSeekMs = clamped
        } else {
            runCatching { player?.seekTo(clamped.toInt()) }
        }
    }

    @Synchronized
    fun stopPlayback() {
        val p = player
        player = null
        isPreparing = false
        pendingSeekMs = -1L
        activeSession = null
        if (p == null) return
        runCatching { p.stop() }
        runCatching { p.reset() }
        runCatching { p.release() }
    }
}
