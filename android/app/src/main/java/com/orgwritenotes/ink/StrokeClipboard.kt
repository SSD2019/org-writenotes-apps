package com.orgwritenotes.ink

import android.content.Context
import android.graphics.RectF
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Cross-sketch stroke clipboard for Copy / Cut / Paste between any two canvases.
 *
 * Holds the copied SVG fragment plus its source bounds (so a paste can be re-anchored into the
 * target sketch's visible area). Backed by Compose state so Paste buttons appear as soon as
 * something is copied, and mirrored atomically to a cache file on a single daemon executor so the
 * clipboard survives an app restart without spawning unbounded threads.
 */
object StrokeClipboard {
    private const val FILE_NAME = "stroke_clipboard.svg"

    private val ioExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "OrgWriteNotes-StrokeClipboard").apply { isDaemon = true }
    }
    private val writeSeq = AtomicLong(0)

    var svg by mutableStateOf("")
        private set
    var strokeCount by mutableStateOf(0)
        private set

    /** Source bounds in the copying canvas' coordinates, or null when unknown. */
    var sourceBounds: RectF? = null
        private set

    val hasStrokes: Boolean get() = svg.isNotBlank()

    @Volatile
    private var file: File? = null

    /** Restores the last clipboard from disk; call once on startup. */
    fun load(context: Context) {
        val f = File(context.cacheDir, FILE_NAME).also { file = it }
        runCatching {
            if (!f.exists()) return
            val lines = f.readText(Charsets.UTF_8).split('\n', limit = 3)
            if (lines.size < 3) return
            val b = lines[0].split(',').mapNotNull { it.toFloatOrNull() }
            sourceBounds = if (b.size == 4) RectF(b[0], b[1], b[2], b[3]) else null
            strokeCount = lines[1].toIntOrNull() ?: 0
            svg = lines[2]
        }
    }

    fun set(svgFragment: String, count: Int, bounds: RectF?) {
        val boundsCopy = bounds?.let { RectF(it) }
        svg = svgFragment
        strokeCount = count
        sourceBounds = boundsCopy
        val f = file ?: return
        val header = boundsCopy?.let { "${it.left},${it.top},${it.right},${it.bottom}" } ?: ""
        val payload = "$header\n$count\n$svgFragment"
        val seq = writeSeq.incrementAndGet()
        ioExecutor.execute {
            if (seq < writeSeq.get()) return@execute
            runCatching {
                val parent = f.parentFile?.apply { mkdirs() } ?: return@runCatching
                val tmp = File(parent, "$FILE_NAME.tmp")
                val bytes = payload.toByteArray(Charsets.UTF_8)
                FileOutputStream(tmp).use { fos ->
                    fos.write(bytes)
                    fos.flush()
                    runCatching { fos.fd.sync() }
                }
                if (!tmp.renameTo(f)) {
                    FileOutputStream(f).use { fos ->
                        fos.write(bytes)
                        fos.flush()
                        runCatching { fos.fd.sync() }
                    }
                    tmp.delete()
                }
            }
        }
    }
}
