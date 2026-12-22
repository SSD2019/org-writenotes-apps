package com.orgwritenotes.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.orgwritenotes.ink.AudioSketchRecorder
import com.orgwritenotes.ink.OnyxEInkBridge
import com.orgwritenotes.ink.WriteCanvasBlockView
import com.orgwritenotes.model.ChecklistState
import com.orgwritenotes.model.OrgBlock
import com.orgwritenotes.sync.EmacsSyncClient

/** What the split pane shows next to the main sketch. */
sealed class SplitTarget {
    /** The node's text (paragraphs, checklists, code, tables) as an interactive editor. */
    object Text : SplitTarget()

    /** A second, fully editable sketch from the same node. */
    data class Sketch(val fileName: String) : SplitTarget()
}

/**
 * B7: side pane next to the zoomed editor — either the node's interactive text blocks or a second sketch.
 * [onClose] flushes pending commits and hides the pane.
 */
@Composable
fun WriteSplitPane(
    nodeId: String,
    currentFileName: String,
    target: SplitTarget,
    onTargetChange: (SplitTarget) -> Unit,
    onClose: () -> Unit,
    syncClient: EmacsSyncClient,
    toolState: StylusToolState = rememberStylusToolState(),
    modifier: Modifier = Modifier
) {
    val isEInk = OnyxEInkBridge.isEInkDevice
    val snapshot by syncClient.activeSnapshot.collectAsState()
    val blocks = snapshot?.takeIf { it.nodeId == nodeId }?.blocks.orEmpty()
    val otherSketches = remember(blocks, currentFileName) {
        blocks.filterIsInstance<OrgBlock.InkCanvasBlock>().filter { it.fileName != currentFileName }
    }

    DisposableEffect(Unit) {
        onDispose {
            syncClient.flushPendingInkCommits()
        }
    }

    Column(
        modifier = modifier
            .background(if (isEInk) Color.White else Color(0xF2111827))
            .border(if (isEInk) 1.dp else 0.dp, if (isEInk) Color.Black else Color.Transparent)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            PaneTab("Text", target is SplitTarget.Text, "Show node text beside the sketch") {
                onTargetChange(SplitTarget.Text)
            }
            otherSketches.forEachIndexed { i, b ->
                PaneTab(
                    "Sketch ${i + 1}",
                    target is SplitTarget.Sketch && target.fileName == b.fileName,
                    "Show sketch ${b.fileName} beside this sketch"
                ) {
                    syncClient.flushPendingInkCommits()
                    onTargetChange(SplitTarget.Sketch(b.fileName))
                }
            }
            Box(modifier = Modifier.weight(1f))
            PaneTab("✕", false, "Close split view") {
                syncClient.flushPendingInkCommits()
                onClose()
            }
        }
        when (target) {
            is SplitTarget.Text -> TextPane(nodeId = nodeId, blocks = blocks, syncClient = syncClient)
            is SplitTarget.Sketch -> {
                val block = otherSketches.firstOrNull { it.fileName == target.fileName }
                if (block == null) {
                    Text(
                        "Sketch not found in this node.",
                        color = if (isEInk) Color.Black else Color(0xFF94A3B8),
                        modifier = Modifier.padding(12.dp)
                    )
                } else {
                    SketchPane(
                        nodeId = nodeId,
                        block = block,
                        syncClient = syncClient,
                        toolState = toolState
                    )
                }
            }
        }
    }
}

@Composable
private fun PaneTab(label: String, selected: Boolean, description: String, onClick: () -> Unit) {
    val isEInk = OnyxEInkBridge.isEInkDevice
    Text(
        text = label,
        color = when {
            isEInk -> Color.Black
            selected -> Color(0xFF38BDF8)
            else -> Color(0xFFCBD5E1)
        },
        fontSize = 12.sp,
        fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
        modifier = Modifier
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 6.dp)
            .semantics { contentDescription = description }
    )
}

@Composable
private fun TextPane(
    nodeId: String,
    blocks: List<OrgBlock>,
    syncClient: EmacsSyncClient
) {
    val isEInk = OnyxEInkBridge.isEInkDevice
    val textBlocks = remember(blocks) { blocks.filter { it !is OrgBlock.InkCanvasBlock } }
    val lastLine = blocks.lastOrNull()?.endLine ?: 0

    if (textBlocks.isEmpty()) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                "This node has no text blocks yet.",
                color = if (isEInk) Color(0xFF334155) else Color(0xFF94A3B8),
                fontSize = 13.sp
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { syncClient.insertParagraphBlock(nodeId, afterLine = lastLine) }) {
                    Text("＋ Paragraph", fontSize = 12.sp)
                }
                OutlinedButton(onClick = { syncClient.insertChecklistBlock(nodeId, afterLine = lastLine) }) {
                    Text("＋ Checklist", fontSize = 12.sp)
                }
            }
        }
        return
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        items(textBlocks, key = { it.blockId }) { block ->
            when (block) {
                is OrgBlock.ParagraphBlock -> {
                    ParagraphBlockCard(
                        block = block,
                        onUpdateParagraph = { newText ->
                            syncClient.updateParagraph(
                                nodeId = nodeId,
                                startLine = block.startLine,
                                endLine = block.endLine,
                                oldText = block.text,
                                newText = newText
                            )
                        },
                        onInsertSketchAtSplit = { textBefore, textAfter ->
                            syncClient.insertInkBlockAtParagraphSplit(
                                nodeId = nodeId,
                                startLine = block.startLine,
                                endLine = block.endLine,
                                textBefore = textBefore,
                                textAfter = textAfter
                            )
                        },
                        onInsertSketchAfterBlock = {
                            syncClient.insertInkBlock(nodeId, afterLine = block.endLine)
                        },
                        onInsertSketchBeforeBlock = {
                            val lineBefore = (block.startLine - 1).coerceAtLeast(0)
                            syncClient.insertInkBlock(nodeId, afterLine = lineBefore)
                        },
                        onInsertParagraphAfterBlock = {
                            syncClient.insertParagraphBlock(nodeId, afterLine = block.endLine)
                        },
                        onInsertChecklistAfterBlock = {
                            syncClient.insertChecklistBlock(nodeId, afterLine = block.endLine)
                        }
                    )
                }
                is OrgBlock.ChecklistBlock -> {
                    ChecklistBlockCard(
                        block = block,
                        onToggle = { item, checked ->
                            syncClient.toggleCheckbox(nodeId, item.line, checked)
                        },
                        onSetPartial = { item ->
                            syncClient.setCheckboxState(nodeId, item.line, ChecklistState.PARTIAL)
                        },
                        onUpdateItem = { item, newText, deltaIndent, moveDir ->
                            val act = when {
                                deltaIndent > 0 -> "indent"
                                deltaIndent < 0 -> "outdent"
                                moveDir < 0 -> "moveUp"
                                moveDir > 0 -> "moveDown"
                                else -> null
                            }
                            syncClient.updateChecklistItem(
                                nodeId = nodeId,
                                line = item.line,
                                text = newText,
                                action = act
                            )
                        },
                        onDeleteItem = { item ->
                            syncClient.deleteChecklistItem(nodeId, item.line)
                        },
                        onInsertSketchAfterItem = { item ->
                            syncClient.insertInkBlock(nodeId, afterLine = item.line)
                        },
                        onInsertSketchAfterBlock = {
                            syncClient.insertInkBlock(nodeId, afterLine = block.endLine)
                        },
                        onInsertSketchBeforeBlock = {
                            val lineBefore = (block.startLine - 1).coerceAtLeast(0)
                            syncClient.insertInkBlock(nodeId, afterLine = lineBefore)
                        },
                        onInsertParagraphAfterBlock = {
                            syncClient.insertParagraphBlock(nodeId, afterLine = block.endLine)
                        },
                        onInsertChecklistAfterBlock = {
                            syncClient.insertChecklistBlock(nodeId, afterLine = block.endLine)
                        },
                        onAddItem = { newText ->
                            val lastItemLine = block.items.lastOrNull()?.line ?: block.endLine
                            syncClient.addChecklistItem(nodeId = nodeId, text = newText, afterLine = lastItemLine)
                        }
                    )
                }
                is OrgBlock.CodeBlock -> {
                    CodeBlockCard(
                        block = block,
                        onExecute = {
                            syncClient.executeCodeBlock(nodeId, block.startLine)
                        },
                        onInsertSketchAfterBlock = {
                            syncClient.insertInkBlock(nodeId, afterLine = block.endLine)
                        },
                        onInsertSketchBeforeBlock = {
                            val lineBefore = (block.startLine - 1).coerceAtLeast(0)
                            syncClient.insertInkBlock(nodeId, afterLine = lineBefore)
                        },
                        onInsertParagraphAfterBlock = {
                            syncClient.insertParagraphBlock(nodeId, afterLine = block.endLine)
                        },
                        onInsertChecklistAfterBlock = {
                            syncClient.insertChecklistBlock(nodeId, afterLine = block.endLine)
                        }
                    )
                }
                is OrgBlock.TableBlock -> {
                    TableBlockCard(
                        block = block,
                        onUpdateCell = { rowIdx, colIdx, newVal ->
                            syncClient.updateTableCell(nodeId, block.startLine, rowIdx, colIdx, newVal)
                        },
                        onInsertSketchAfterBlock = {
                            syncClient.insertInkBlock(nodeId, afterLine = block.endLine)
                        },
                        onInsertSketchBeforeBlock = {
                            val lineBefore = (block.startLine - 1).coerceAtLeast(0)
                            syncClient.insertInkBlock(nodeId, afterLine = lineBefore)
                        },
                        onInsertParagraphAfterBlock = {
                            syncClient.insertParagraphBlock(nodeId, afterLine = block.endLine)
                        },
                        onInsertChecklistAfterBlock = {
                            syncClient.insertChecklistBlock(nodeId, afterLine = block.endLine)
                        }
                    )
                }
                is OrgBlock.InkCanvasBlock -> Unit
            }
        }
        item(key = "split-text-quick-insert") {
            Spacer(modifier = Modifier.height(4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { syncClient.insertParagraphBlock(nodeId, afterLine = lastLine) }) {
                    Text("＋ Paragraph", fontSize = 11.sp)
                }
                OutlinedButton(onClick = { syncClient.insertChecklistBlock(nodeId, afterLine = lastLine) }) {
                    Text("＋ Checklist", fontSize = 11.sp)
                }
            }
        }
    }
}

@Composable
private fun SketchPane(
    nodeId: String,
    block: OrgBlock.InkCanvasBlock,
    syncClient: EmacsSyncClient,
    toolState: StylusToolState
) {
    val isEInk = OnyxEInkBridge.isEInkDevice
    var ref by remember(block.blockId, block.fileName) { mutableStateOf<WriteCanvasBlockView?>(null) }
    var lastLoadedSvgzBase64 by remember(block.blockId, block.fileName) { mutableStateOf(block.svgzBase64) }
    val emacsTheme by syncClient.emacsTheme.collectAsState()
    val effectiveDark = if (isEInk) false else emacsTheme.isDark
    val bgArgb = remember(emacsTheme) { emacsTheme.resolvedDarkBgArgb() }
    val fgArgb = remember(emacsTheme) { emacsTheme.resolvedDarkFgArgb() }
    val latestNodeId by rememberUpdatedState(nodeId)
    val latestFileName by rememberUpdatedState(block.fileName)
    val latestSyncClient by rememberUpdatedState(syncClient)

    LaunchedEffect(block.fileName) {
        syncClient.sketchReloads.collect { (file, b64) ->
            if (file == block.fileName) ref?.loadFromBase64Svgz(b64)
        }
    }

    LaunchedEffect(
        ref,
        toolState.activeMode,
        toolState.selectedColor,
        toolState.selectedWidth,
        toolState.selectedPenTip,
        toolState.pressureEnabled,
        toolState.snapToGrid,
        toolState.lineDrawing,
        toolState.chiselAngle
    ) {
        ref?.let { toolState.applyToCanvas(it) }
    }

    key(block.blockId, block.fileName) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                WriteCanvasBlockView(
                    context = ctx,
                    initialWidth = block.width,
                    initialHeight = block.height,
                    xRuling = block.xRuling,
                    yRuling = block.yRuling,
                    isZoomedMode = true,
                    onStrokeCommitted = { pathXml, w, h, export ->
                        AudioSketchRecorder.noteStroke(latestFileName)
                        latestSyncClient.streamStrokeAndScheduleCommit(latestNodeId, latestFileName, pathXml, w, h, export)
                    },
                    onHeightExpanded = {},
                    onFlushPendingChanges = { w, h, b64 ->
                        latestSyncClient.flushPendingInkCommit(latestNodeId, latestFileName, w, h, b64)
                    },
                    onLaserPoint = { lx, ly ->
                        latestSyncClient.sendLaserPoint(latestNodeId, latestFileName, lx, ly)
                    },
                    onEditGesture = { active -> latestSyncClient.setLocalEditActive(latestFileName, active) }
                ).apply {
                    setAdaptiveTheme(effectiveDark, bgArgb, fgArgb)
                    loadFromBase64Svgz(block.svgzBase64)
                    toolState.applyToCanvas(this)
                    ref = this
                }
            },
            update = { view ->
                view.setAdaptiveTheme(effectiveDark, bgArgb, fgArgb)
                toolState.applyToCanvas(view)
                if (block.svgzBase64 != lastLoadedSvgzBase64 && !block.svgzBase64.isNullOrEmpty()) {
                    lastLoadedSvgzBase64 = block.svgzBase64
                    if (block.svgzBase64 != view.lastSyncedSvgzBase64) {
                        view.loadFromBase64Svgz(block.svgzBase64)
                    }
                }
            }
        )
    }
}
