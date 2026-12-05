@file:Suppress("ktlint")

package com.orgwritenotes.ink

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import javax.sound.sampled.AudioFileFormat
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioInputStream
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.Clip
import javax.sound.sampled.DataLine
import javax.sound.sampled.LineEvent
import javax.sound.sampled.TargetDataLine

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
 * Desktop Linux implementation of `AudioSketchRecorder` using Java Sound API (`javax.sound.sampled`).
 * Matches the exact singleton API of `android/app/src/main/java/com/orgwritenotes/ink/AudioSketch.kt`.
 */
object AudioSketchRecorder {
    private var targetLine: TargetDataLine? = null
    private var activeClip: Clip? = null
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
        if (targetLine != null) return false
        val file = File(dir(context), "${sketchStem(sketch)}-${System.currentTimeMillis()}.wav")
        return try {
            val format = AudioFormat(16000f, 16, 1, true, false)
            val info = DataLine.Info(TargetDataLine::class.java, format)
            if (!AudioSystem.isLineSupported(info)) return false
            val line = (AudioSystem.getLine(info) as TargetDataLine).apply {
                open(format)
                start()
            }
            targetLine = line
            currentFile = file
            currentSketch = sketch
            strokeOffsets.clear()
            startElapsed = SystemClock.elapsedRealtime()
            startEpoch = System.currentTimeMillis()
            _recording.value = true

            Thread({
                try {
                    AudioInputStream(line).use { ais ->
                        AudioSystem.write(ais, AudioFileFormat.Type.WAVE, file)
                    }
                } catch (_: Exception) {
                }
            }, "OrgWriteNotes-DesktopAudio").apply { isDaemon = true }.start()
            true
        } catch (_: Exception) {
            runCatching { targetLine?.close() }
            targetLine = null
            file.delete()
            false
        }
    }

    @Synchronized
    fun noteStroke(sketch: String) {
        if (_recording.value && sketch == currentSketch) {
            strokeOffsets.add(SystemClock.elapsedRealtime() - startElapsed)
        }
    }

    @Synchronized
    fun stop(context: Context): AudioSession? {
        val line = targetLine ?: return null
        val file = currentFile
        val sketch = currentSketch
        val stopped = runCatching {
            line.stop()
            line.close()
        }.isSuccess
        targetLine = null
        currentFile = null
        currentSketch = null
        _recording.value = false
        if (!stopped || file == null || sketch == null) {
            file?.delete()
            return null
        }
        val session = AudioSession(
            sketch = sketch,
            audioPath = file.absolutePath,
            startedAtEpochMs = startEpoch,
            durationMs = (SystemClock.elapsedRealtime() - startElapsed).coerceAtLeast(100L),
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
        return try {
            val ais = AudioSystem.getAudioInputStream(f)
            val clip = AudioSystem.getClip()
            clip.open(ais)
            if (fromMs > 0L) {
                clip.microsecondPosition = fromMs * 1000L
            }
            clip.addLineListener { ev ->
                if (ev.type == LineEvent.Type.STOP) {
                    var matched = false
                    synchronized(this@AudioSketchRecorder) {
                        if (activeClip === clip) {
                            stopPlayback()
                            matched = true
                        }
                    }
                    if (matched) onDone()
                }
            }
            activeClip = clip
            activeSession = session
            clip.start()
            true
        } catch (_: Exception) {
            stopPlayback()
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
            val line = targetLine
            val f = currentFile
            targetLine = null
            currentFile = null
            currentSketch = null
            _recording.value = false
            runCatching { line?.stop() }
            runCatching { line?.close() }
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
    fun positionMs(): Long = activeClip?.let { it.microsecondPosition / 1000L } ?: 0L

    @Synchronized
    fun isPlaying(): Boolean = activeClip?.isRunning == true

    @Synchronized
    fun seekTo(ms: Long) {
        activeClip?.microsecondPosition = ms.coerceAtLeast(0L) * 1000L
    }

    @Synchronized
    fun stopPlayback() {
        val clip = activeClip
        activeClip = null
        activeSession = null
        if (clip == null) return
        runCatching { clip.stop() }
        runCatching { clip.close() }
    }
}
