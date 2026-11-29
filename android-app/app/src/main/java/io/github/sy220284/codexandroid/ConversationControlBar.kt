package io.github.sy220284.codexandroid

import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import kotlin.math.roundToInt
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** The model name is primary; running tasks label the subsequent draft configuration. */
@Composable
internal fun ConversationControlBar(modelName: String, enabled: Boolean, onModel: () -> Unit, nextTurn: Boolean = false) {
    CodexTextAction(onClick = onModel, enabled = enabled,
        modifier = Modifier.fillMaxWidth().testTag("conversation-model-control")
            .semantics { stateDescription = (if (nextTurn) "下轮模型：" else "当前模型：") + modelName.ifBlank { "尚未选择" } },
        contentPadding = PaddingValues(horizontal = 2.dp)) {
        Text((if (nextTurn) "下轮 · " else "") + modelName.ifBlank { "选择模型" }, modifier = Modifier.weight(1f, fill = false),
            maxLines = 2, overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.labelMedium, color = if (enabled) Ink.parchment else Ink.muted)
        Spacer(Modifier.width(2.dp))
        CodexIcon(CodexGlyph.ExpandMore, null, Modifier.size(12.dp), tint = Ink.muted)
    }
}

@Composable
internal fun ConversationModeControl(mode: String, enabled: Boolean, onMode: () -> Unit) {
    CodexTextAction(onClick = onMode, enabled = enabled,
        modifier = Modifier.fillMaxWidth().testTag("conversation-mode-control"),
        contentPadding = PaddingValues(horizontal = 5.dp)) {
        CodexIcon(if (mode == "plan") CodexGlyph.Assignment else CodexGlyph.PlayArrow,
            null, Modifier.size(16.dp), tint = if (enabled) Ink.parchment else Ink.muted)
        Spacer(Modifier.width(4.dp))
        Text(if (mode == "plan") "先计划" else "执行",
            maxLines = 2, style = MaterialTheme.typography.labelMedium, color = if (enabled) Ink.parchment else Ink.muted)
        CodexIcon(CodexGlyph.ExpandMore, null, Modifier.size(12.dp), tint = Ink.muted)
    }
}

/** Keep anchors composed once. Allocate real space before measuring the
 * individual text buttons, then place them in reading order. */
@Composable
internal fun ComposerContextFooter(hasPermission: Boolean, modifier: Modifier = Modifier,
    content: @Composable () -> Unit) {
    val scale = codexEffectiveFontScale()
    Layout(content = content, modifier = modifier) { children, constraints ->
        val width = constraints.maxWidth
        val target = CodexViewportPolicy.actionTarget.dp.roundToPx()
        val plan = CodexViewportPolicy.composerFooter(width.toDp().value, scale, hasPermission)
        // Round cumulative boundaries instead of each slot to avoid a pixel gap.
        val measured = plan.map { row ->
            var edge = 0f
            row.map { slot ->
                val start = (edge * width).roundToInt()
                edge += slot.fraction
                val end = (edge * width).roundToInt().coerceAtMost(width)
                val child = children[slot.index].measure(Constraints.fixedWidth((end - start).coerceAtLeast(1)))
                (if (slot.index == children.lastIndex) width - child.width else start) to child
            }
        }
        val heights = measured.map { row -> maxOf(target, row.maxOf { it.second.height }) }
        layout(width, heights.sum().coerceIn(constraints.minHeight, constraints.maxHeight)) {
            var top = 0
            measured.forEachIndexed { index, row ->
                row.forEach { (left, child) -> child.placeRelative(left, top + (heights[index] - child.height) / 2) }
                top += heights[index]
            }
        }
    }
}
