package io.github.sy220284.codexandroid

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun ReplyDataChart(block: MessageBlock) {
    val rows = block.rows
    val values = rows.map { it[1].toDouble() }
    val min = minOf(0.0, values.minOrNull() ?: 0.0)
    val max = maxOf(0.0, values.maxOrNull() ?: 0.0)
    val range = (max - min).takeIf { it > 0 } ?: 1.0
    fun scaleLabel(value: Double): String = values.indexOf(value).takeIf { it >= 0 }
        ?.let { rows[it][1] } ?: if (value == 0.0) "0" else value.toString()
    val palette = listOf(Ink.copper, Ink.jade, Ink.red, MaterialTheme.colorScheme.primary, MaterialTheme.colorScheme.tertiary)
    var selected by remember(block.source) { mutableIntStateOf(-1) }
    val lineColor = Ink.copper
    val axisColor = Ink.controlBorder
    if (block.kind == "pie") {
        val total = values.sum()
        Canvas(Modifier.fillMaxWidth().height(180.dp)) {
            val diameter = minOf(size.width, size.height) * .88f
            val top = Offset((size.width - diameter) / 2, (size.height - diameter) / 2)
            var angle = -90f
            values.forEachIndexed { index, value ->
                val sweep = (value / total * 360).toFloat()
                drawArc(palette[index % palette.size].copy(alpha = if (selected < 0 || selected == index) 1f else .38f),
                    angle, sweep, true, topLeft = top, size = Size(diameter, diameter))
                angle += sweep
            }
        }
    } else {
        // Keep scale information legible without shrinking the plot to fit
        // labels along its axis. All exact values remain in the legend.
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("刻度上限", color = Ink.muted, style = MaterialTheme.typography.labelSmall)
            Text(scaleLabel(min + range),
                color = Ink.parchment, style = MaterialTheme.typography.labelMedium)
        }
        Canvas(Modifier.fillMaxWidth().height(160.dp).padding(vertical = 4.dp)) {
            fun y(v: Double) = (size.height * (1 - (v - min) / range)).toFloat()
            val zero = y(0.0)
            drawLine(axisColor, Offset(0f, zero), Offset(size.width, zero), strokeWidth = 1.dp.toPx())
            val slot = size.width / values.size
            if (block.kind == "bar") {
                values.forEachIndexed { index, v ->
                    val top = minOf(y(v), zero)
                    drawRect(if (selected < 0 || selected == index) lineColor else axisColor,
                        topLeft = Offset(slot * index + slot * .18f, top),
                        size = Size(slot * .64f, kotlin.math.abs(y(v) - zero)))
                }
            } else {
                val points = values.mapIndexed { index, v ->
                    Offset(slot * (index + .5f), y(v).coerceIn(3.dp.toPx(), size.height - 3.dp.toPx()))
                }
                points.zipWithNext().forEach { (a, b) -> drawLine(lineColor, a, b, strokeWidth = 2.dp.toPx()) }
                points.forEachIndexed { index, at ->
                    if (selected == index) drawCircle(lineColor, 7.dp.toPx(), at,
                        style = androidx.compose.ui.graphics.drawscope.Stroke(1.5.dp.toPx()))
                    drawCircle(lineColor, if (selected == index) 4.dp.toPx() else 3.dp.toPx(), at)
                }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("刻度下限", color = Ink.muted, style = MaterialTheme.typography.labelSmall)
            Text(scaleLabel(min),
                color = Ink.parchment, style = MaterialTheme.typography.labelMedium)
        }
    }
    // Values and selection remain accessible independently of the chart drawing.
    rows.forEachIndexed { index, row ->
        val active = selected == index
        CodexTextAction(onClick = { selected = if (active) -1 else index },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .testTag("reply-chart-value-$index").semantics { this.selected = active },
            colors = ButtonDefaults.textButtonColors(
                containerColor = if (active) Ink.copper.copy(alpha = .09f) else Color.Transparent,
                contentColor = Ink.parchment),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)) {
            Box(Modifier.size(10.dp).background(
                if (block.kind == "pie") palette[index % palette.size] else Ink.copper,
                RoundedCornerShape(2.dp)))
            Spacer(Modifier.width(8.dp))
            Text(row[0], Modifier.weight(1f), color = Ink.parchment, style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal)
            Spacer(Modifier.width(8.dp))
            Text(row[1], color = if (active) Ink.copper else Ink.parchment,
                style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
internal fun ReplyBranchGraph(rows: List<List<String>>, source: String) {
    val direction = source.lineSequence().map(String::trim).firstOrNull { it.startsWith("flowchart ") || it.startsWith("graph ") }?.substringAfter(' ')?.trim()?.removeSuffix(";") ?: "TD"
    val layout = remember(rows, direction) { ReplyGraph.layout(rows, direction) }
    val nodeIndex = remember(layout) { layout.nodes.associateBy { it.name } }
    val scale = codexEffectiveFontScale()
    val nodeWidth = (160f * maxOf(1f, scale)).coerceAtMost(288f).dp
    val textStyle = MaterialTheme.typography.bodyMedium
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    // The full label determines its layer height. A single long node does not
    // enlarge every other layer, and the diagram remains horizontally scrollable.
    val layerHeights = remember(layout, nodeWidth, textStyle, density, measurer) {
        with(density) {
            val textWidth = (nodeWidth - 24.dp).roundToPx().coerceAtLeast(1)
            List(layout.layers) { layer ->
                val textHeight = layout.nodes.filter { it.layer == layer }.maxOfOrNull {
                    measurer.measure(it.name, style = textStyle, constraints = Constraints(maxWidth = textWidth)).size.height.toDp()
                } ?: 0.dp
                maxOf(64.dp, textHeight + 24.dp)
            }
        }
    }
    val horizontalGap = 36.dp
    val verticalGap = 40.dp
    val layerTops = remember(layerHeights) { layerHeights.runningFold(8.dp) { top, height -> top + height + verticalGap } }
    val graphHeight = layerTops.last() - verticalGap + 8.dp
    val border = Ink.controlBorder
    val edgeColor = Ink.copper
    var selected by remember(rows) { mutableStateOf<String?>(null) }
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
        Box(Modifier.size((nodeWidth + horizontalGap) * layout.columns + 16.dp,
            graphHeight)) {
            Canvas(Modifier.matchParentSize()) {
                fun point(node: ReplyGraph.Node) = Offset(8.dp.toPx() + node.column * (nodeWidth + horizontalGap).toPx() + nodeWidth.toPx() / 2,
                    (layerTops[node.layer] + layerHeights[node.layer] / 2).toPx())
                layout.edges.forEach { edge ->
                    val from = nodeIndex.getValue(edge[0])
                    val to = nodeIndex.getValue(edge[2])
                    val a = point(from); val b = point(to)
                    val delta = b - a
                    val length = delta.getDistance().coerceAtLeast(1f)
                    val direction = delta / length
                    fun radius(node: ReplyGraph.Node) = minOf(
                        nodeWidth.toPx() / (2 * kotlin.math.abs(direction.x).coerceAtLeast(0.0001f)),
                        layerHeights[node.layer].toPx() / (2 * kotlin.math.abs(direction.y).coerceAtLeast(0.0001f)))
                    val start = a + direction * radius(from)
                    val end = b - direction * radius(to)
                    val color = if (selected == null || selected == from.name || selected == to.name) edgeColor else border
                    drawLine(color, start, end, 2.dp.toPx())
                    val side = Offset(-direction.y, direction.x)
                    drawLine(color, end, end - direction * 10.dp.toPx() + side * 5.dp.toPx(), 2.dp.toPx())
                    drawLine(color, end, end - direction * 10.dp.toPx() - side * 5.dp.toPx(), 2.dp.toPx())
                }
            }
            layout.nodes.forEach { node ->
                val active = selected == node.name
                Surface(Modifier.offset(x = 8.dp + (nodeWidth + horizontalGap) * node.column,
                    y = layerTops[node.layer]).size(nodeWidth, layerHeights[node.layer]),
                    color = Ink.recessed, shape = RoundedCornerShape(10.dp),
                    border = androidx.compose.foundation.BorderStroke(1.dp, if (selected == node.name) edgeColor else border)) {
                    CodexTextAction(onClick = { selected = if (selected == node.name) null else node.name },
                        modifier = Modifier.fillMaxSize().testTag("reply-graph-node-" + node.name)
                            .semantics { this.selected = active },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)) {
                        Text(node.name, style = textStyle, textAlign = TextAlign.Center)
                    }
                }
            }
        }
    }
    rows.filter { selected == null || it[0] == selected || it[2] == selected }.forEach { edge ->
        Text(edge[0] + " → " + edge[2] + if (edge[1].isNotBlank()) " · " + edge[1] else "",
            style = MaterialTheme.typography.bodySmall, color = Ink.muted)
    }
}

@Composable
internal fun ReplyMathLayout(value: ReplyMath, small: Boolean = false) {
    val scale = MaterialTheme.typography.bodyLarge.fontSize.value / 15f
    val font = ((if (small) 13 else 20) * scale).sp
    when (value) {
        is ReplyMath.Text -> Text(value.value, fontSize = font)
        is ReplyMath.Sequence -> Row(verticalAlignment = Alignment.CenterVertically) {
            value.parts.forEach { ReplyMathLayout(it, small) }
        }
        is ReplyMath.Fraction -> Column(horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.width(IntrinsicSize.Max)) {
            ReplyMathLayout(value.numerator, true)
            HorizontalDivider(Modifier.fillMaxWidth(), color = Ink.parchment)
            ReplyMathLayout(value.denominator, true)
        }
        is ReplyMath.Root -> Row(verticalAlignment = Alignment.CenterVertically) {
            value.index?.let { ReplyMathLayout(it, true) }
            Text("√", fontSize = font)
            Column(Modifier.width(IntrinsicSize.Max)) { HorizontalDivider(color = Ink.parchment); ReplyMathLayout(value.value, small) }
        }
        is ReplyMath.Matrix -> Row(verticalAlignment = Alignment.CenterVertically) {
            Text(value.left, fontSize = ((if (small) 26 else 36) * scale).sp)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                value.rows.forEach { row -> Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    row.forEach { ReplyMathLayout(it, small) }
                } }
            }
            Text(value.right, fontSize = ((if (small) 26 else 36) * scale).sp)
        }
        is ReplyMath.Delimited -> Row(verticalAlignment = Alignment.CenterVertically) {
            Text(value.left, fontSize = font); ReplyMathLayout(value.value, small); Text(value.right, fontSize = font)
        }
        is ReplyMath.Accent -> Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.width(IntrinsicSize.Max)) {
            if (value.kind != "underline") Text(when (value.kind) { "vec" -> "→"; "hat" -> "^"; "dot" -> "·"; "ddot" -> "··"; else -> "¯" }, fontSize = (13 * scale).sp)
            ReplyMathLayout(value.value, small)
            if (value.kind == "underline") HorizontalDivider(color = Ink.parchment)
        }
        is ReplyMath.Script -> Row(verticalAlignment = Alignment.CenterVertically) {
            ReplyMathLayout(value.base, small)
            Column { value.superscript?.let { ReplyMathLayout(it, true) }
                value.subscript?.let { ReplyMathLayout(it, true) } }
        }
    }
}
