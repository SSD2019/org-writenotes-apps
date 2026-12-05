package com.orgwritenotes.ui

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.orgwritenotes.ink.OnyxEInkBridge
import com.orgwritenotes.ink.StylusToolMode
import com.orgwritenotes.ink.WriteCanvasBlockView
import com.orgwritenotes.ink.WritePenTip

/**
 * Shared persistent reactive holder for Stylus Labs Write tool settings and custom saved pens.
 *
 * Remembered at [OrgWriteNotesTabletScreen] level and passed to [HybridNodeEditorPane],
 * [WriteZoomedEditorOverlay], and [WriteSplitPane] so switching Org nodes or entering/exiting
 * zoomed mode seamlessly preserves the user's active pen, color, width, tip, options, and custom pens.
 */
@Stable
class StylusToolState(private val context: Context) {
    companion object {
        private const val PREFS_NAME = "org_writenotes_prefs"
        private const val KEY_ACTIVE_MODE = "tool_active_mode"
        private const val KEY_LAST_ERASER_MODE = "tool_last_eraser_mode"
        private const val KEY_LAST_SELECT_MODE = "tool_last_select_mode"
        private const val KEY_LAST_INSERT_SPACE_MODE = "tool_last_insert_space_mode"
        private const val KEY_SHOW_PEN_TOOLBAR = "tool_show_pen_toolbar"
        private const val KEY_SELECTED_COLOR = "tool_selected_color"
        private const val KEY_SELECTED_WIDTH = "tool_selected_width"
        private const val KEY_SELECTED_PEN_TIP = "tool_selected_pen_tip"
        private const val KEY_CHISEL_ANGLE = "tool_chisel_angle"
        private const val KEY_PRESSURE_ENABLED = "tool_pressure_enabled"
        private const val KEY_SNAP_TO_GRID = "tool_snap_to_grid"
        private const val KEY_LINE_DRAWING = "tool_line_drawing"
    }

    var activeMode by mutableStateOf(StylusToolMode.PEN)
    var lastEraserMode by mutableStateOf(StylusToolMode.ERASER)
    var lastSelectMode by mutableStateOf(StylusToolMode.SELECT_LASSO)
    var lastInsertSpaceMode by mutableStateOf(StylusToolMode.INSERT_SPACE_RULED)
    var showPenToolbar by mutableStateOf(true)
    var selectedColor by mutableIntStateOf(
        if (OnyxEInkBridge.isEInkDevice) 0xFF000000.toInt() else 0xFF1E293B.toInt()
    )
    var selectedWidth by mutableFloatStateOf(2.6f)
    var selectedPenTip by mutableStateOf(WritePenTip.ROUND)
    var chiselAngle by mutableFloatStateOf(45f)
    var pressureEnabled by mutableStateOf(true)
    var snapToGrid by mutableStateOf(false)
    var lineDrawing by mutableStateOf(false)
    var customPens by mutableStateOf<List<SavedWritePenPreset>>(emptyList())

    init {
        load()
    }

    fun load() {
        runCatching {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val defaultColor = if (OnyxEInkBridge.isEInkDevice) 0xFF000000.toInt() else 0xFF1E293B.toInt()
            activeMode = prefs.getString(KEY_ACTIVE_MODE, null)
                ?.let { name -> runCatching { StylusToolMode.valueOf(name) }.getOrNull() }
                ?: StylusToolMode.PEN
            lastEraserMode = prefs.getString(KEY_LAST_ERASER_MODE, null)
                ?.let { name -> runCatching { StylusToolMode.valueOf(name) }.getOrNull() }
                ?.takeIf { it == StylusToolMode.ERASER || it == StylusToolMode.ERASER_RULED || it == StylusToolMode.ERASER_FREE }
                ?: StylusToolMode.ERASER
            lastSelectMode = prefs.getString(KEY_LAST_SELECT_MODE, null)
                ?.let { name -> runCatching { StylusToolMode.valueOf(name) }.getOrNull() }
                ?.takeIf { it == StylusToolMode.SELECT_LASSO || it == StylusToolMode.SELECT_RECT || it == StylusToolMode.SELECT_RULED }
                ?: StylusToolMode.SELECT_LASSO
            lastInsertSpaceMode = prefs.getString(KEY_LAST_INSERT_SPACE_MODE, null)
                ?.let { name -> runCatching { StylusToolMode.valueOf(name) }.getOrNull() }
                ?.takeIf { it == StylusToolMode.INSERT_SPACE_RULED || it == StylusToolMode.INSERT_SPACE_VERT || it == StylusToolMode.INSERT_SPACE_HORZ }
                ?: StylusToolMode.INSERT_SPACE_RULED
            showPenToolbar = prefs.getBoolean(KEY_SHOW_PEN_TOOLBAR, true)
            selectedColor = prefs.getInt(KEY_SELECTED_COLOR, defaultColor)
            selectedWidth = prefs.getFloat(KEY_SELECTED_WIDTH, 2.6f).coerceIn(0.5f, 32f)
            val tipCode = prefs.getInt(KEY_SELECTED_PEN_TIP, WritePenTip.ROUND.nativeCode)
            selectedPenTip = WritePenTip.values().firstOrNull { it.nativeCode == tipCode } ?: WritePenTip.ROUND
            chiselAngle = prefs.getFloat(KEY_CHISEL_ANGLE, 45f).coerceIn(0f, 90f)
            pressureEnabled = prefs.getBoolean(KEY_PRESSURE_ENABLED, true)
            snapToGrid = prefs.getBoolean(KEY_SNAP_TO_GRID, false)
            lineDrawing = prefs.getBoolean(KEY_LINE_DRAWING, false)
            customPens = WritePenPresetStorage.loadCustomPens(context)
        }
    }

    fun save() {
        runCatching {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putString(KEY_ACTIVE_MODE, activeMode.name)
                .putString(KEY_LAST_ERASER_MODE, lastEraserMode.name)
                .putString(KEY_LAST_SELECT_MODE, lastSelectMode.name)
                .putString(KEY_LAST_INSERT_SPACE_MODE, lastInsertSpaceMode.name)
                .putBoolean(KEY_SHOW_PEN_TOOLBAR, showPenToolbar)
                .putInt(KEY_SELECTED_COLOR, selectedColor)
                .putFloat(KEY_SELECTED_WIDTH, selectedWidth)
                .putInt(KEY_SELECTED_PEN_TIP, selectedPenTip.nativeCode)
                .putFloat(KEY_CHISEL_ANGLE, chiselAngle)
                .putBoolean(KEY_PRESSURE_ENABLED, pressureEnabled)
                .putBoolean(KEY_SNAP_TO_GRID, snapToGrid)
                .putBoolean(KEY_LINE_DRAWING, lineDrawing)
                .apply()
        }
    }

    fun selectToolMode(
        newMode: StylusToolMode,
        newColor: Int = selectedColor,
        newWidth: Float = selectedWidth,
        newTip: WritePenTip = selectedPenTip,
        updateEraserDefault: StylusToolMode? = null,
        updateSelectDefault: StylusToolMode? = null,
        updateInsertSpaceDefault: StylusToolMode? = null
    ) {
        activeMode = newMode
        selectedColor = newColor
        selectedWidth = newWidth
        selectedPenTip = newTip
        if (updateEraserDefault != null) lastEraserMode = updateEraserDefault
        if (updateSelectDefault != null) lastSelectMode = updateSelectDefault
        if (updateInsertSpaceDefault != null) lastInsertSpaceMode = updateInsertSpaceDefault
        save()
    }

    fun togglePenToolbar() {
        showPenToolbar = !showPenToolbar
        save()
    }

    fun togglePressure() {
        pressureEnabled = !pressureEnabled
        save()
    }

    fun updateChiselAngle(newAngle: Float) {
        chiselAngle = newAngle
        save()
    }

    fun toggleSnapToGrid() {
        snapToGrid = !snapToGrid
        save()
    }

    fun toggleLineDrawing() {
        lineDrawing = !lineDrawing
        save()
    }

    fun updateCustomPens(updated: List<SavedWritePenPreset>) {
        customPens = updated
        WritePenPresetStorage.saveCustomPens(context, updated)
    }

    fun addCurrentAsCustomPen() {
        val newName = "Pen ${customPens.size + 1} (${selectedWidth}px)"
        val updated = customPens + SavedWritePenPreset(
            name = newName,
            colorArgb = selectedColor,
            widthPx = selectedWidth,
            tip = selectedPenTip,
            isHighlighter = activeMode == StylusToolMode.HIGHLIGHTER
        )
        updateCustomPens(updated)
    }

    fun removeCustomPenAt(index: Int) {
        if (index !in customPens.indices) return
        updateCustomPens(customPens.filterIndexed { i, _ -> i != index })
    }

    fun effectiveModeFor(isZoomed: Boolean): StylusToolMode =
        if (!isZoomed && activeMode == StylusToolMode.PAN) StylusToolMode.PEN else activeMode

    fun applyToCanvas(view: WriteCanvasBlockView) {
        view.configureTool(
            mode = effectiveModeFor(view.isZoomedMode),
            colorArgb = selectedColor,
            strokeWidth = selectedWidth,
            tip = selectedPenTip,
            pressure = pressureEnabled,
            snapGrid = snapToGrid,
            straightLine = lineDrawing,
            chiselAngle = chiselAngle
        )
    }
}

@Composable
fun rememberStylusToolState(): StylusToolState {
    val context = LocalContext.current
    return remember(context) { StylusToolState(context) }
}
