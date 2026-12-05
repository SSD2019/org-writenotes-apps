package com.orgwritenotes.ink

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * Viewport-scoped 512×512 screen-space LRU tile cache for `WriteCanvasBlockView`.
 *
 * When zoomed in (`zoomScale > backingScale * 1.15f`) — including tall `1200×6000` sketches where
 * `backingScale < 1f` even at `100%` zoom — renders crisp screen-resolution tiles on demand via
 * `WriteNativeBridge.nativeRenderTileScaled` overlaid on top of `backingBitmap`.
 */
internal class CanvasTileCache {
    companion object {
        const val TILE_SIZE_PX = 512
        const val MAX_TILES = 16
    }

    private class TileEntry(
        var tileX: Int = 0,
        var tileY: Int = 0,
        var scaleKey: Int = 0,
        var scale: Float = 1f,
        var valid: Boolean = false,
        var lastUsedSeq: Long = 0L,
        var bitmap: Bitmap? = null
    )

    private val entries = ArrayList<TileEntry>(MAX_TILES)
    private var accessSeq: Long = 0L
    private val tmpDstRect = RectF()

    fun invalidateAll() {
        for (i in 0 until entries.size) {
            entries[i].valid = false
        }
    }

    fun invalidatePageRect(left: Float, top: Float, right: Float, bottom: Float) {
        if (right < left || bottom < top) {
            invalidateAll()
            return
        }
        val pad = 4f
        val rLeft = left - pad
        val rTop = top - pad
        val rRight = right + pad
        val rBottom = bottom + pad
        for (i in 0 until entries.size) {
            val e = entries[i]
            if (!e.valid || e.scale <= 0f) continue
            val span = TILE_SIZE_PX / e.scale
            val tLeft = e.tileX * span
            val tTop = e.tileY * span
            val tRight = tLeft + span
            val tBottom = tTop + span
            if (rLeft <= tRight && rRight >= tLeft && rTop <= tBottom && rBottom >= tTop) {
                e.valid = false
            }
        }
    }

    fun recycleAll() {
        for (i in 0 until entries.size) {
            val bmp = entries[i].bitmap
            entries[i].bitmap = null
            entries[i].valid = false
            if (bmp != null && !bmp.isRecycled) {
                bmp.recycle()
            }
        }
        entries.clear()
    }

    /**
     * Draws all valid cached tiles covering the current zoomed viewport (in page coordinates) and
     * renders up to [maxNewTilesPerFrame] missing tiles when [allowRenderNewTiles] is true.
     *
     * @return `true` if additional visible tiles remain unrendered and another frame should be scheduled.
     */
    fun drawVisibleTiles(
        canvas: Canvas,
        nativeHandle: Long,
        nativeLock: Any,
        canvasWidthPx: Int,
        canvasHeightPx: Int,
        viewWidthPx: Int,
        viewHeightPx: Int,
        panOffsetX: Float,
        panOffsetY: Float,
        zoomScale: Float,
        paint: Paint,
        allowRenderNewTiles: Boolean,
        maxNewTilesPerFrame: Int = 3
    ): Boolean {
        if (nativeHandle == 0L || canvasWidthPx <= 0 || canvasHeightPx <= 0 || viewWidthPx <= 0 || viewHeightPx <= 0 || zoomScale <= 0.05f) {
            return false
        }
        val visLeft = ((-panOffsetX) / zoomScale).coerceIn(0f, canvasWidthPx.toFloat())
        val visTop = ((-panOffsetY) / zoomScale).coerceIn(0f, canvasHeightPx.toFloat())
        val visRight = ((viewWidthPx - panOffsetX) / zoomScale).coerceIn(0f, canvasWidthPx.toFloat())
        val visBottom = ((viewHeightPx - panOffsetY) / zoomScale).coerceIn(0f, canvasHeightPx.toFloat())
        if (visRight <= visLeft || visBottom <= visTop) return false

        val scaleKey = (zoomScale * 1000f).roundToInt()
        val pageTileSpan = TILE_SIZE_PX / zoomScale
        val tx0 = floor(visLeft / pageTileSpan).toInt().coerceAtLeast(0)
        val ty0 = floor(visTop / pageTileSpan).toInt().coerceAtLeast(0)
        val tx1 = floor((visRight - 0.001f) / pageTileSpan).toInt().coerceAtLeast(tx0)
        val ty1 = floor((visBottom - 0.001f) / pageTileSpan).toInt().coerceAtLeast(ty0)

        // Pin already-valid visible tiles in LRU order before rendering any missing ones.
        val pinFloorSeq = accessSeq + 1L
        for (i in 0 until entries.size) {
            val e = entries[i]
            if (e.valid && e.scaleKey == scaleKey && e.tileX in tx0..tx1 && e.tileY in ty0..ty1) {
                e.lastUsedSeq = ++accessSeq
            }
        }

        var renderedCount = 0
        var hasUnrenderedVisible = false

        canvas.save()
        canvas.clipRect(0f, 0f, canvasWidthPx.toFloat(), canvasHeightPx.toFloat())
        try {
            for (ty in ty0..ty1) {
                for (tx in tx0..tx1) {
                    var hit = findValidEntry(tx, ty, scaleKey)
                    if (hit == null && allowRenderNewTiles && renderedCount < maxNewTilesPerFrame) {
                        val slot = obtainSlot(pinFloorSeq)
                        val bmp = slot?.bitmap
                        if (slot != null && bmp != null && !bmp.isRecycled) {
                            val originX = tx * pageTileSpan
                            val originY = ty * pageTileSpan
                            bmp.eraseColor(0)
                            val ok = synchronized(nativeLock) {
                                WriteNativeBridge.nativeRenderTileScaled(
                                    nativeHandle,
                                    bmp,
                                    originX,
                                    originY,
                                    zoomScale
                                )
                            }
                            if (ok) {
                                slot.tileX = tx
                                slot.tileY = ty
                                slot.scaleKey = scaleKey
                                slot.scale = zoomScale
                                slot.valid = true
                                slot.lastUsedSeq = ++accessSeq
                                hit = slot
                                renderedCount++
                            }
                        }
                    }

                    val readyBmp = hit?.bitmap
                    if (hit != null && hit.valid && readyBmp != null && !readyBmp.isRecycled) {
                        val span = TILE_SIZE_PX / hit.scale
                        val left = tx * span
                        val top = ty * span
                        tmpDstRect.set(left, top, left + span, top + span)
                        canvas.drawBitmap(readyBmp, null, tmpDstRect, paint)
                    } else if (allowRenderNewTiles) {
                        hasUnrenderedVisible = true
                    }
                }
            }
        } finally {
            canvas.restore()
        }

        return hasUnrenderedVisible
    }

    private fun findValidEntry(tx: Int, ty: Int, scaleKey: Int): TileEntry? {
        for (i in 0 until entries.size) {
            val e = entries[i]
            if (e.valid && e.tileX == tx && e.tileY == ty && e.scaleKey == scaleKey) {
                e.lastUsedSeq = ++accessSeq
                return e
            }
        }
        return null
    }

    private fun obtainSlot(pinnedMinSeq: Long): TileEntry? {
        // 1. Prefer an invalid slot that already owns a reusable Bitmap
        for (i in 0 until entries.size) {
            val e = entries[i]
            if (!e.valid && e.bitmap != null && !e.bitmap!!.isRecycled) {
                return e
            }
        }
        // 2. Allocate a new slot if under MAX_TILES
        if (entries.size < MAX_TILES) {
            val bmp = try {
                Bitmap.createBitmap(TILE_SIZE_PX, TILE_SIZE_PX, Bitmap.Config.ARGB_8888)
            } catch (_: OutOfMemoryError) {
                null
            }
            if (bmp != null) {
                val created = TileEntry(bitmap = bmp)
                entries.add(created)
                return created
            }
        }
        // 3. Evict the least-recently-used non-pinned entry (or oldest overall if > MAX_TILES visible)
        var victim: TileEntry? = null
        for (i in 0 until entries.size) {
            val e = entries[i]
            if (e.lastUsedSeq < pinnedMinSeq) {
                if (victim == null || e.lastUsedSeq < victim.lastUsedSeq) {
                    victim = e
                }
            }
        }
        if (victim == null) {
            for (i in 0 until entries.size) {
                val e = entries[i]
                if (victim == null || e.lastUsedSeq < victim.lastUsedSeq) {
                    victim = e
                }
            }
        }
        if (victim != null && (victim.bitmap == null || victim.bitmap!!.isRecycled)) {
            victim.bitmap = try {
                Bitmap.createBitmap(TILE_SIZE_PX, TILE_SIZE_PX, Bitmap.Config.ARGB_8888)
            } catch (_: OutOfMemoryError) {
                return null
            }
        }
        victim?.valid = false
        return victim
    }
}
