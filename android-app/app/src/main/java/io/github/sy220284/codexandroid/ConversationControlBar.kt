package io.github.sy220284.codexandroid

import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** The model name is primary; running tasks label the subsequent draft configuration. */
@Composable
internal fun ConversationControlBar(modelName: String, enabled: Boolean, onModel: () -> Unit, nextTurn: Boolean = false) {
    CodexTextAction(onClick = onModel, enabled = enabled,
        modifier = Modifier.testTag("conversation-model-control"),
        contentPadding = PaddingValues(horizontal = 2.dp)) {
        Text((if (nextTurn) "下轮 · " else "") + modelName.ifBlank { "选择模型" }, modifier = Modifier.weight(1f, fill = false),
            maxLines = 1, overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.labelMedium, color = Ink.parchment)
        Spacer(Modifier.width(2.dp))
        CodexIcon(CodexGlyph.ExpandMore, null, Modifier.size(12.dp), tint = Ink.muted)
    }
}

@Composable
internal fun ConversationModeControl(mode: String, enabled: Boolean, onMode: () -> Unit) {
    CodexTextAction(onClick = onMode, enabled = enabled,
        modifier = Modifier.testTag("conversation-mode-control"),
        contentPadding = PaddingValues(horizontal = 5.dp)) {
        CodexIcon(if (mode == "plan") CodexGlyph.Assignment else CodexGlyph.PlayArrow,
            null, Modifier.size(16.dp), tint = Ink.muted)
        Spacer(Modifier.width(4.dp))
        Text(if (mode == "plan") "先计划" else "执行",
            maxLines = 1, style = MaterialTheme.typography.labelMedium, color = Ink.muted)
        CodexIcon(CodexGlyph.ExpandMore, null, Modifier.size(12.dp), tint = Ink.muted)
    }
}
