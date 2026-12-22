package com.orgwritenotes.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.orgwritenotes.ink.OnyxEInkBridge
import com.orgwritenotes.sync.RejectedEdit

/** Lists edits Emacs refused, so they can be sent again or thrown away instead of vanishing silently. */
@Composable
internal fun RejectedEditsDialog(
    edits: List<RejectedEdit>,
    onRetry: () -> Unit,
    onDiscard: () -> Unit,
    onDismiss: () -> Unit
) {
    val isEInk = OnyxEInkBridge.isEInkDevice
    val textColor = if (isEInk) Color.Black else Color.White
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = if (isEInk) Color.White else Color(0xFF1E293B),
        title = { Text("Emacs refused ${edits.size} edit${if (edits.size > 1) "s" else ""}", color = textColor) },
        text = {
            Column(modifier = Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
                for (edit in edits) {
                    Text(
                        text = describeRejectedEdit(edit),
                        color = textColor,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = edit.message,
                        color = textColor,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(bottom = 10.dp)
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onRetry()
                    onDismiss()
                }
            ) { Text("Try again", color = textColor) }
        },
        dismissButton = {
            Row {
                TextButton(
                    onClick = {
                        onDiscard()
                        onDismiss()
                    }
                ) { Text("Discard", color = textColor) }
                TextButton(onClick = onDismiss) { Text("Later", color = textColor) }
            }
        }
    )
}

/** "node.updateChecklistItem" -> "Update checklist item", with the sketch name when there is one. */
internal fun describeRejectedEdit(edit: RejectedEdit): String {
    if (edit.method == "ink.commit") return "Save sketch ${edit.fileName}"
    val words = edit.method.substringAfter('.').replace(Regex("([A-Z])")) { " " + it.value.lowercase() }
    val label = words.replaceFirstChar { it.uppercase() }
    return if (edit.fileName.isEmpty()) label else "$label (${edit.fileName})"
}
