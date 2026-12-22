package com.orgwritenotes.ui

import kotlin.math.roundToInt
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.orgwritenotes.ink.OnyxEInkBridge
import com.orgwritenotes.ink.StylusToolMode
import com.orgwritenotes.ink.WriteCanvasBlockView
import com.orgwritenotes.ink.WritePageSetupState
import com.orgwritenotes.ink.WritePenTip
import com.orgwritenotes.ink.WriteSelectionState
import com.orgwritenotes.model.OrgBlock
import com.orgwritenotes.sync.EmacsSyncClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Full-Screen Stylus Labs Write UI when the user chooses to zoom into a specific `.svgz` drawing.
 */
@Composable
fun WriteZoomedEditorOverlay(
    nodeId: String,
    nodeTitle: String? = null,
    block: OrgBlock.InkCanvasBlock,
    syncClient: EmacsSyncClient,
    sourceInlineView: WriteCanvasBlockView? = null,
    toolState: StylusToolState = rememberStylusToolState(),
    uiState: TabletUiState? = null,
    onCloseZoom: (updatedWidth: Int, updatedHeight: Int) -> Unit
) {
    val isEInk = OnyxEInkBridge.isEInkDevice
    var canvasViewRef by remember(block.blockId, block.fileName) { mutableStateOf<WriteCanvasBlockView?>(null) }
    val connectionState by syncClient.connectionState.collectAsState()
    val emacsTheme by syncClient.emacsTheme.collectAsState()
    val effectiveDark = if (isEInk) false else emacsTheme.isDark
    val bgArgb = remember(emacsTheme) { emacsTheme.resolvedDarkBgArgb() }
    val fgArgb = remember(emacsTheme) { emacsTheme.resolvedDarkFgArgb() }

    val activeMode = toolState.activeMode
    val lastEraserMode = toolState.lastEraserMode
    val lastSelectMode = toolState.lastSelectMode
    val lastInsertSpaceMode = toolState.lastInsertSpaceMode
    val showPenToolbar = toolState.showPenToolbar
    val selectedColor = toolState.selectedColor
    val selectedWidth = toolState.selectedWidth
    val selectedPenTip = toolState.selectedPenTip
    val chiselAngle = toolState.chiselAngle
    val pressureEnabled = toolState.pressureEnabled
    val snapToGrid = toolState.snapToGrid
    val lineDrawing = toolState.lineDrawing
    var singleTouchPan by remember(block.blockId, block.fileName) { mutableStateOf(true) }

    var showPageSetupDialog by remember(block.blockId, block.fileName) { mutableStateOf(false) }
    var showDeleteConfirmDialog by remember(block.blockId, block.fileName) { mutableStateOf(false) }
    var showOcrDialog by remember(block.blockId, block.fileName) { mutableStateOf(false) }
    var ocrDraftText by remember(block.blockId, block.fileName) { mutableStateOf("") }
    var ocrSelectionSvgXml by remember(block.blockId, block.fileName) { mutableStateOf("") }
    var splitTarget by remember(block.blockId, block.fileName) { mutableStateOf<SplitTarget?>(null) }

    var selectionState by remember(block.blockId, block.fileName) { mutableStateOf(WriteSelectionState()) }
    var zoomScale by remember(block.blockId, block.fileName) { mutableStateOf(1.0f) }
    var viewportTick by remember(block.blockId, block.fileName) { mutableIntStateOf(0) }
    var canUndo by remember(block.blockId, block.fileName) { mutableStateOf(false) }
    var canRedo by remember(block.blockId, block.fileName) { mutableStateOf(false) }
    var pageSetup by remember(block.blockId, block.fileName) {
        mutableStateOf(
            WritePageSetupState(
                width = block.width,
                height = block.height,
                xRuling = block.xRuling,
                yRuling = block.yRuling
            )
        )
    }

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val latestNodeId by rememberUpdatedState(nodeId)
    val latestFileName by rememberUpdatedState(block.fileName)
    val latestSyncClient by rememberUpdatedState(syncClient)

    // Debounce SharedPreferences viewport saves instead of writing on every pinch/pan frame.
    LaunchedEffect(viewportTick, block.fileName) {
        if (viewportTick > 0) {
            delay(400L)
            canvasViewRef?.let { cv ->
                WritePenPresetStorage.saveViewport(context, block.fileName, cv.zoomScale, cv.panOffsetX, cv.panOffsetY)
            }
        }
    }
    DisposableEffect(block.blockId, block.fileName) {
        onDispose {
            canvasViewRef?.let { cv ->
                WritePenPresetStorage.saveViewport(context, block.fileName, cv.zoomScale, cv.panOffsetX, cv.panOffsetY)
            }
        }
    }

    val imagePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) {
            val appContext = context.applicationContext
            scope.launch {
                val bytes = withContext(Dispatchers.IO) {
                    runCatching {
                        appContext.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    }.getOrNull()
                }
                if (bytes != null && bytes.isNotEmpty()) {
                    canvasViewRef?.insertImageBytes(bytes, asBackground = false)
                }
            }
        }
    }

    val closeZoomWithAdopt: () -> Unit = {
        val zoomedView = canvasViewRef
        if (zoomedView != null) {
            WritePenPresetStorage.saveViewport(context, block.fileName, zoomedView.zoomScale, zoomedView.panOffsetX, zoomedView.panOffsetY)
        }
        if (sourceInlineView != null && zoomedView != null) {
            sourceInlineView.adoptSessionAndBitmapFrom(zoomedView, transferBitmapOwnership = true)
        }
        onCloseZoom(pageSetup.width, pageSetup.height)
    }

    val latestCloseZoom by rememberUpdatedState(closeZoomWithAdopt)
    val anyModalOpen = showOcrDialog || showPageSetupDialog || showDeleteConfirmDialog
    SideEffect {
        uiState?.activeZoomedCanvasView = canvasViewRef
        uiState?.isZoomedModalOpen = anyModalOpen
        uiState?.onCloseZoomOverlay = { latestCloseZoom() }
    }
    DisposableEffect(uiState, block.blockId, block.fileName) {
        onDispose {
            uiState?.activeZoomedCanvasView = null
            uiState?.isZoomedModalOpen = false
            uiState?.onCloseZoomOverlay = null
        }
    }

    LaunchedEffect(
        canvasViewRef,
        activeMode,
        selectedColor,
        selectedWidth,
        selectedPenTip,
        pressureEnabled,
        snapToGrid,
        lineDrawing,
        chiselAngle
    ) {
        canvasViewRef?.let { toolState.applyToCanvas(it) }
    }

    BackHandler {
        closeZoomWithAdopt()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(if (isEInk) Color(0xFFF1F5F9) else Color(0xFF18181B))
    ) {
        val applyToolMode: (StylusToolMode, Int, Float, WritePenTip, StylusToolMode?, StylusToolMode?, StylusToolMode?) -> Unit =
            { newMode, newColor, newWidth, newTip, eraseDef, selectDef, insDef ->
                toolState.selectToolMode(newMode, newColor, newWidth, newTip, eraseDef, selectDef, insDef)
                canvasViewRef?.let { toolState.applyToCanvas(it) }
            }
        RadialPenMenuHost(
            accepts = { it === canvasViewRef },
            activeMode = activeMode,
            selectedColor = selectedColor,
            selectedWidth = selectedWidth,
            selectedPenTip = selectedPenTip,
            lastEraserMode = lastEraserMode,
            lastSelectMode = lastSelectMode,
            customPensOverride = toolState.customPens,
            onSelectToolMode = applyToolMode
        )
        val dock = UiPrefs.toolbarDock
        val leftHanded = UiPrefs.leftHanded
        val toolbar: @Composable () -> Unit = {
            WriteSharedToolbarChrome(
                activeFileName = block.fileName,
                pageSetup = pageSetup,
                activeMode = activeMode,
                lastEraserMode = lastEraserMode,
                lastSelectMode = lastSelectMode,
                lastInsertSpaceMode = lastInsertSpaceMode,
                showPenToolbar = showPenToolbar,
                selectedColor = selectedColor,
                selectedWidth = selectedWidth,
                selectedPenTip = selectedPenTip,
                canUndo = canUndo,
                canRedo = canRedo,
                hasSelection = selectionState.hasSelection,
                isZoomedFullScreen = true,
                nodeTitle = nodeTitle,
                snapToGrid = snapToGrid,
                lineDrawing = lineDrawing,
                pressureEnabled = pressureEnabled,
                chiselAngle = chiselAngle,
                onTogglePressure = {
                    toolState.togglePressure()
                    canvasViewRef?.let { toolState.applyToCanvas(it) }
                },
                onChangeChiselAngle = { newAngle ->
                    toolState.updateChiselAngle(newAngle)
                    canvasViewRef?.let { toolState.applyToCanvas(it) }
                },
                onInsertImage = {
                    imagePickerLauncher.launch("image/*")
                },
                onDeleteSelection = {
                    canvasViewRef?.deleteSelectedStrokes()
                },
                onToggleSnapToGrid = {
                    toolState.toggleSnapToGrid()
                    canvasViewRef?.let { toolState.applyToCanvas(it) }
                },
                onToggleLineDrawing = {
                    toolState.toggleLineDrawing()
                    canvasViewRef?.let { toolState.applyToCanvas(it) }
                },
                onPasteClipboard = {
                    canvasViewRef?.pasteClipboardStrokes()
                },
                onZoomOrCloseFullScreen = {
                    closeZoomWithAdopt()
                },
                onSelectToolMode = applyToolMode,
                onTogglePenToolbar = { toolState.togglePenToolbar() },
                onSelectAllStrokes = { canvasViewRef?.selectAllStrokes() },
                onApplyStyleToSelection = { canvasViewRef?.applyCurrentStyleToSelection() },
                onUndo = { canvasViewRef?.performUndo() },
                onRedo = { canvasViewRef?.performRedo() },
                onExpandDown = { canvasViewRef?.expandDown() },
                onExpandRight = { canvasViewRef?.expandRight() },
                onTrimWhitespace = { canvasViewRef?.trimWhitespace() },
                onOpenPageSetup = { showPageSetupDialog = true },
                onDeleteImage = { showDeleteConfirmDialog = true },
                isDarkCanvasTheme = effectiveDark,
                onToggleDarkCanvasTheme = if (isEInk) null else ({ syncClient.toggleCanvasDarkMode() }),
                connectionState = connectionState,
                activeCanvasView = canvasViewRef,
                customPensOverride = toolState.customPens,
                onUpdateCustomPens = { toolState.updateCustomPens(it) }
            )
        }
        if (dock == ToolbarDock.TOP) toolbar()

        val overlayRects = remember { mutableStateMapOf<String, android.graphics.Rect>() }
        // Emacs replaced this sketch (conflict resolved or peer updated): show the new version.
        LaunchedEffect(block.fileName) {
            syncClient.sketchReloads.collect { (file, b64) ->
                if (file == block.fileName) canvasViewRef?.loadFromBase64Svgz(b64)
            }
        }
        var lastLoadedSvgzBase64 by remember(block.blockId, block.fileName) { mutableStateOf(block.svgzBase64) }
        var showMinimap by remember { mutableStateOf(false) }
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            key(block.blockId, block.fileName) {
                AndroidView(
                    factory = { ctx ->
                        WriteCanvasBlockView(
                            context = ctx,
                            initialWidth = block.width,
                            initialHeight = block.height,
                            xRuling = block.xRuling,
                            yRuling = block.yRuling,
                            isZoomedMode = true,
                            adoptFromView = sourceInlineView,
                            onStrokeCommitted = { pathXml, w, h, exportSvgzBase64 ->
                                com.orgwritenotes.ink.AudioSketchRecorder.noteStroke(latestFileName)
                                latestSyncClient.streamStrokeAndScheduleCommit(
                                    nodeId = latestNodeId,
                                    fileName = latestFileName,
                                    pathXml = pathXml,
                                    canvasWidth = w,
                                    canvasHeight = h,
                                    exportSvgzBase64Provider = exportSvgzBase64
                                )
                            },
                            onHeightExpanded = { newH ->
                                pageSetup = pageSetup.copy(height = newH)
                            },
                            onSelectionChanged = { sel ->
                                selectionState = sel
                            },
                            onViewportChanged = { scale, undoAvail, redoAvail, setup ->
                                zoomScale = scale
                                canUndo = undoAvail
                                canRedo = redoAvail
                                pageSetup = setup
                                viewportTick++
                            },
                            onFlushPendingChanges = { w, h, b64 ->
                                latestSyncClient.flushPendingInkCommit(
                                    nodeId = latestNodeId,
                                    fileName = latestFileName,
                                    canvasWidth = w,
                                    canvasHeight = h,
                                    svgzBase64 = b64
                                )
                            },
                            onLaserPoint = { lx, ly ->
                                latestSyncClient.sendLaserPoint(latestNodeId, latestFileName, lx, ly)
                            },
                            onEditGesture = { active -> latestSyncClient.setLocalEditActive(latestFileName, active) }
                        ).apply {
                            singleTouchPanInZoomedMode = singleTouchPan
                            setAdaptiveTheme(effectiveDark, bgArgb, fgArgb)
                            if (sourceInlineView == null) {
                                loadFromBase64Svgz(block.svgzBase64)
                            } else {
                                canUndo = canUndoNow()
                                canRedo = canRedoNow()
                                pageSetup = queryPageSetupState()
                            }
                            WritePenPresetStorage.loadViewport(context, block.fileName)?.let { (savedScale, savedPanX, savedPanY) ->
                                zoomScale = savedScale
                                panOffsetX = savedPanX
                                panOffsetY = savedPanY
                                invalidate()
                            }
                            configureTool(
                                activeMode,
                                selectedColor,
                                selectedWidth,
                                selectedPenTip,
                                pressureEnabled,
                                snapToGrid,
                                lineDrawing,
                                chiselAngle
                            )
                            canvasViewRef = this
                        }
                    },
                    update = { view ->
                        view.setAdaptiveTheme(effectiveDark, bgArgb, fgArgb)
                        view.rawExcludeWindowRects = overlayRects.values.toList()
                        if (block.svgzBase64 != lastLoadedSvgzBase64 && !block.svgzBase64.isNullOrEmpty()) {
                            lastLoadedSvgzBase64 = block.svgzBase64
                            if (block.svgzBase64 != view.lastSyncedSvgzBase64) {
                                view.loadFromBase64Svgz(block.svgzBase64)
                            }
                        }
                    },
                    modifier = Modifier.fillMaxSize()
                )
            }

            splitTarget?.let { target ->
                WriteSplitPane(
                    nodeId = nodeId,
                    currentFileName = block.fileName,
                    target = target,
                    onTargetChange = { splitTarget = it },
                    onClose = { splitTarget = null },
                    syncClient = syncClient,
                    toolState = toolState,
                    modifier = Modifier
                        .align(if (leftHanded) Alignment.CenterStart else Alignment.CenterEnd)
                        .fillMaxHeight()
                        .fillMaxWidth(0.45f)
                        .trackWindowRect(overlayRects, "split")
                )
            }

            WriteExtrasBar(
                canvas = canvasViewRef,
                nodeId = nodeId,
                fileName = block.fileName,
                syncClient = syncClient,
                splitActive = splitTarget != null,
                onToggleSplit = { splitTarget = if (splitTarget == null) SplitTarget.Text else null },
                modifier = Modifier
                    .align(if (leftHanded) Alignment.TopStart else Alignment.TopEnd)
                    .padding(12.dp)
                    .trackWindowRect(overlayRects, "extras")
            )

            if (selectionState.hasSelection) {
                WriteSelectionPopupBar(
                    selectionCount = selectionState.count,
                    selectedColor = selectedColor,
                    onDuplicate = { canvasViewRef?.duplicateSelectedStrokes() },
                    onCopy = { canvasViewRef?.copySelectedStrokes() },
                    onCut = { canvasViewRef?.cutSelectedStrokes() },
                    onPaste = { canvasViewRef?.pasteClipboardStrokes() },
                    onScaleSmaller = { canvasViewRef?.scaleSelectedStrokes(0.9f) },
                    onScaleLarger = { canvasViewRef?.scaleSelectedStrokes(1.1f) },
                    onRotateCcw = { canvasViewRef?.rotateSelectedStrokes(-15f) },
                    onRotateCw = { canvasViewRef?.rotateSelectedStrokes(15f) },
                    onApplyStyle = { canvasViewRef?.applyCurrentStyleToSelection() },
                    onConvertToText = {
                        val cv = canvasViewRef
                        if (cv != null) {
                            scope.launch {
                                val (instantText, selSvg) = withContext(Dispatchers.Default) {
                                    cv.recognizeSelectionOcr() to cv.copySelectionSvgXml()
                                }
                                ocrDraftText = instantText
                                ocrSelectionSvgXml = selSvg
                                showOcrDialog = true
                            }
                        }
                    },
                    onDelete = { canvasViewRef?.deleteSelectedStrokes() },
                    onClearSelection = { canvasViewRef?.clearSelection() },
                    activeCanvasView = canvasViewRef,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 12.dp)
                        .trackWindowRect(overlayRects, "selection")
                )
            }

            // Bottom-Left Stylus Labs Write Mini Statusbar
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier
                    .align(if (leftHanded) Alignment.BottomEnd else Alignment.BottomStart)
                    .padding(12.dp)
                    .trackWindowRect(overlayRects, "statusbar")
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (isEInk) Color.White else Color(0xD9222222))
                    .border(1.dp, if (isEInk) Color.Black else Color(0xFF3F3F46), RoundedCornerShape(8.dp))
                    .padding(horizontal = 10.dp, vertical = 6.dp)
            ) {
                WriteSvgIcon(
                    asset = WriteIconAsset.ZOOM,
                    tint = if (isEInk) Color.Black else Color(0xFF94A3B8),
                    size = 16.dp
                )
                Text(
                    text = "${(zoomScale * 100).roundToInt()}%",
                    color = if (isEInk) Color.Black else Color(0xFFF8FAFC),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold
                )
                StatusbarMiniPill(label = "−") { canvasViewRef?.zoomBy(0.8f) }
                StatusbarMiniPill(label = "100%") { canvasViewRef?.resetZoom100() }
                StatusbarMiniPill(label = "Fit Width") { canvasViewRef?.zoomFitWidth() }
                StatusbarMiniPill(label = "Fit Page") { canvasViewRef?.zoomFitPage() }
                StatusbarMiniPill(label = "+") { canvasViewRef?.zoomBy(1.25f) }

                if (isEInk) {
                    WriteToolbarDivider()
                    StatusbarMiniPill(label = "PgUp") { canvasViewRef?.pageScrollVertical(-1) }
                    StatusbarMiniPill(label = "PgDn") { canvasViewRef?.pageScrollVertical(1) }
                }

                WriteToolbarDivider()

                StatusbarMiniPill(
                    label = if (singleTouchPan) "Finger: Pan" else "Finger: Tool",
                    highlighted = !singleTouchPan
                ) {
                    singleTouchPan = !singleTouchPan
                    canvasViewRef?.singleTouchPanInZoomedMode = singleTouchPan
                }

                // B2: Minimap viewport indicator toggle
                StatusbarMiniPill(
                    label = if (showMinimap) "Map: On" else "Map",
                    highlighted = showMinimap
                ) {
                    showMinimap = !showMinimap
                }
            }

            // B2: Canvas Minimap / Viewport navigator (aspect-accurate + interactive tap/drag-to-pan)
            canvasViewRef?.takeIf { showMinimap }?.let { cv ->
                // Read viewportTick so panning/zooming live-updates the minimap indicator.
                @Suppress("UNUSED_VARIABLE")
                val tick = viewportTick
                val mapAspect = (pageSetup.width.toFloat() / pageSetup.height.coerceAtLeast(100).toFloat()).coerceIn(0.45f, 2.5f)
                val mapWidthDp = if (mapAspect >= 1f) 126.dp else (126f * mapAspect).dp.coerceAtLeast(52.dp)
                val mapHeightDp = if (mapAspect >= 1f) (126f / mapAspect).dp.coerceAtLeast(50.dp) else 126.dp

                Box(
                    modifier = Modifier
                        .align(if (leftHanded) Alignment.BottomStart else Alignment.BottomEnd)
                        .padding(12.dp)
                        .trackWindowRect(overlayRects, "minimap")
                        .size(width = mapWidthDp, height = mapHeightDp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(if (isEInk) Color.White else Color(0xCC0F172A))
                        .border(1.dp, if (isEInk) Color.Black else Color(0xFF38BDF8), RoundedCornerShape(8.dp))
                ) {
                    val vpLeftNorm = (-cv.panOffsetX / (pageSetup.width * cv.zoomScale)).coerceIn(0f, 1f)
                    val vpTopNorm = (-cv.panOffsetY / (pageSetup.height * cv.zoomScale)).coerceIn(0f, 1f)
                    val vpWNorm = (cv.width / (pageSetup.width * cv.zoomScale).coerceAtLeast(1f)).coerceIn(0.05f, 1f)
                    val vpHNorm = (cv.height / (pageSetup.height * cv.zoomScale).coerceAtLeast(1f)).coerceIn(0.05f, 1f)
                    val vpXBias = if (vpWNorm >= 0.999f) 0f else (vpLeftNorm.coerceIn(0f, 1f - vpWNorm) / (1f - vpWNorm)) * 2f - 1f
                    val vpYBias = if (vpHNorm >= 0.999f) 0f else (vpTopNorm.coerceIn(0f, 1f - vpHNorm) / (1f - vpHNorm)) * 2f - 1f

                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(4.dp)
                            .pointerInput(cv, pageSetup.width, pageSetup.height) {
                                awaitEachGesture {
                                    val down = awaitFirstDown(requireUnconsumed = false)
                                    down.consume()
                                    if (size.width > 0 && size.height > 0) {
                                        cv.panToNormalizedPageCenter(
                                            down.position.x / size.width.toFloat(),
                                            down.position.y / size.height.toFloat()
                                        )
                                    }
                                    while (true) {
                                        val ev = awaitPointerEvent()
                                        val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                                        if (!ch.pressed) {
                                            ch.consume()
                                            break
                                        }
                                        ch.consume()
                                        if (size.width > 0 && size.height > 0) {
                                            cv.panToNormalizedPageCenter(
                                                ch.position.x / size.width.toFloat(),
                                                ch.position.y / size.height.toFloat()
                                            )
                                        }
                                    }
                                }
                            }
                    ) {
                        // Canvas outline
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .border(0.5.dp, if (isEInk) Color.Black else Color(0x6694A3B8), RoundedCornerShape(4.dp))
                        )
                        // Viewport window box in minimap
                        Box(
                            modifier = Modifier
                                .align(BiasAlignment(vpXBias, vpYBias))
                                .fillMaxWidth(vpWNorm)
                                .fillMaxHeight(vpHNorm)
                                .border(1.dp, if (isEInk) Color.Black else Color(0xFF38BDF8), RoundedCornerShape(2.dp))
                                .background(if (isEInk) Color.Transparent else Color(0x3338BDF8))
                        )
                    }
                }
            }

            if (dock == ToolbarDock.FLOATING) {
                FloatingToolbarFrame(overlayRects = overlayRects, selectedColor = selectedColor, toolbar = toolbar)
            }
        }
        if (dock == ToolbarDock.BOTTOM) toolbar()
    }

    if (showPageSetupDialog) {
        WritePageSetupModal(
            currentSetup = pageSetup,
            onDismiss = { showPageSetupDialog = false },
            onApplyFull = { w, h, xr, yr, ml, paperColor, ruleColor, style ->
                canvasViewRef?.applyPageSetup(
                    newWidth = w,
                    newHeight = h,
                    newXRuling = xr,
                    newYRuling = yr,
                    newMarginLeft = ml,
                    newPaperColorArgb = paperColor,
                    newRuleColorArgb = ruleColor,
                    newRulingStyle = style.nativeCode
                )
                showPageSetupDialog = false
            },
            onLockContentAsTemplate = {
                canvasViewRef?.lockCurrentDrawingAsTemplate()
                pageSetup = canvasViewRef?.queryPageSetupState() ?: pageSetup
            },
            onUnlockTemplateToContent = {
                canvasViewRef?.unlockTemplateBackgroundToEdit()
                pageSetup = canvasViewRef?.queryPageSetupState() ?: pageSetup
            },
            onClearCustomTemplate = {
                canvasViewRef?.clearCustomTemplateBackground()
                pageSetup = canvasViewRef?.queryPageSetupState() ?: pageSetup
            },
            onInsertImage = { bytes, asBackground ->
                canvasViewRef?.insertImageBytes(bytes, asBackground = asBackground)
                pageSetup = canvasViewRef?.queryPageSetupState() ?: pageSetup
            },
            onSetTemplateOpacity = { op ->
                canvasViewRef?.setTemplateImageOpacity(op)
            }
        )
    }

    if (showOcrDialog) {
        OcrConversionDialog(
            nodeId = nodeId,
            fileName = block.fileName,
            initialText = ocrDraftText,
            svgXml = ocrSelectionSvgXml,
            syncClient = syncClient,
            onDismiss = { showOcrDialog = false }
        )
    }

    if (showDeleteConfirmDialog) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirmDialog = false },
            title = {
                Text(
                    text = "Delete Image?",
                    color = if (isEInk) Color.Black else Color(0xFFF1F5F9),
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Text(
                    text = "Are you sure you want to delete this canvas?\nThis will remove it from the Org note and delete the file from disk.",
                    color = if (isEInk) Color(0xFF334155) else Color(0xFF94A3B8),
                    fontSize = 14.sp
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showDeleteConfirmDialog = false
                        syncClient.deleteInkBlock(nodeId, block.fileName, block.linkText)
                        onCloseZoom(pageSetup.width, pageSetup.height)
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (isEInk) Color.Black else Color(0xFFDC2626)
                    )
                ) {
                    Text("Delete", color = Color.White, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirmDialog = false }) {
                    Text("Cancel", color = if (isEInk) Color.Black else Color(0xFF94A3B8))
                }
            },
            containerColor = if (isEInk) Color.White else Color(0xFF1E293B),
            shape = RoundedCornerShape(12.dp)
        )
    }
}
