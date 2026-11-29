package io.github.sy220284.codexandroid

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/**
 * File-first code review. The surrounding LazyColumn virtualizes every code
 * line instead of laying out the entire diff in one scrolling Column.
 */
@Composable
fun DiffReaderPage(vm: CodexViewModel, navigate: (String) -> Unit) {
    val diff by vm.latestDiff.collectAsStateWithLifecycle()
    val active by vm.activeThread.collectAsStateWithLifecycle()
    val running by vm.running.collectAsStateWithLifecycle()
    val reviewTurn by vm.timeline.collectProjection { items -> items.lastOrNull { it.kind == "exitedReviewMode" && it.status !in setOf("failed", "interrupted", "cancelled") }?.turnId }
    val prepared by rememberPreparedDiff(diff, active)
    val context = LocalContext.current
    var expandedPaths by remember(active) { mutableStateOf<Set<String>?>(null) }
    var wrapLines by remember(active) { mutableStateOf(true) }
    val listState = key(active) { rememberLazyListState() }
    var filePicker by remember(active) { mutableStateOf(false) }
    var pendingJump by remember(active) { mutableStateOf<String?>(null) }
    val ready = prepared
    if (ready == null) {
        ScreenColumn { AtlasOperationProgress("正在整理文件与代码行…") }
        return
    }
    val files = ready.files
    val fileKeys = remember(files) {
        val occurrences = mutableMapOf<String, Int>()
        files.map { file ->
            val occurrence = occurrences.getOrDefault(file.path, 0)
            occurrences[file.path] = occurrence + 1
            "${file.path.length}:${file.path}:$occurrence"
        }
    }
    val displayedDiff = ready.raw
    val updating = displayedDiff != diff
    val initialPaths = remember(active, displayedDiff) {
        DiffExpansionPreferences.load(context, active, displayedDiff, files.size).map { files[it].path }.toSet()
    }
    val paths = expandedPaths ?: initialPaths
    LaunchedEffect(active, displayedDiff) {
        if (expandedPaths == null && files.isNotEmpty()) expandedPaths = initialPaths
    }
    val expanded = remember(files, paths) { files.indices.filter { files[it].path in paths }.toSet() }
    fun updateExpanded(next: Set<Int>) {
        expandedPaths = (paths - files.map { it.path }.toSet()) + next.map { files[it].path }
        DiffExpansionPreferences.save(context, active, displayedDiff, next)
    }
    val clipboard = LocalClipboardManager.current
    var copied by remember(displayedDiff) { mutableStateOf(false) }
    val visibleFiles = remember(files) { files.indices.toList() }
    val changeCounts = remember(files) { files.sumOf { it.additions } to files.sumOf { it.deletions } }
    val lineNumbers = ready.lineNumbers
    LaunchedEffect(pendingJump, expanded, visibleFiles) {
        val path = pendingJump ?: return@LaunchedEffect
        val target = fileKeys.indexOf(path)
        if (target in visibleFiles) {
            val position = 1 + visibleFiles.takeWhile { it != target }.sumOf { index ->
                1 + if (index in expanded) files[index].lines.size else 0
            }
            listState.scrollToItem(position)
        }
        pendingJump = null
    }
    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize().testTag("diff-reader-list"),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(0.dp)
    ) {
        item {
            WorkSection(Modifier.fillMaxWidth()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CodexIcon(CodexGlyph.Diff, contentDescription = null,
                        tint = Ink.copper, modifier = Modifier.size(23.dp))
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text("本次改动", style = MaterialTheme.typography.titleMedium)
                        Text(if (files.isEmpty()) "尚无可读差异"
                            else "${files.size} 个文件 · +${changeCounts.first} / −${changeCounts.second}",
                            color = Ink.muted, style = MaterialTheme.typography.bodySmall)
                    }
                    if (visibleFiles.isNotEmpty()) {
                        CodexTextAction(onClick = {
                            updateExpanded(if (visibleFiles.all { it in expanded }) expanded - visibleFiles.toSet()
                            else expanded + visibleFiles.toSet())
                        }) {
                            Text(if (visibleFiles.all { it in expanded }) "全部收起" else "全部展开",
                                maxLines = 1)
                        }
                    }
                }
                if (updating) AtlasOperationProgress("正在整理最新差异，暂时保留当前阅读内容")
                if (visibleFiles.isNotEmpty()) Box {
                    CodexTextAction(onClick = { filePicker = true },
                        modifier = Modifier.testTag("diff-file-jump")) { Text("定位改动文件") }
                    if (filePicker) CodexChoiceSheet(title = "定位改动文件", description = "选择文件后跳转至差异位置",
                            choices = visibleFiles.map { index -> CodexChoice(index.toString(), files[index].path) },
                            selectedId = null, onSelect = { value ->
                                val target = value.toInt()
                                updateExpanded(expanded + target)
                                pendingJump = fileKeys[target]
                                filePicker = false
                            }, wide = true, anchored = true, onDismiss = { filePicker = false })
                }
                CodexAdaptiveActions(
                    first = { actionModifier ->
                        CodexPrimaryButton(onClick = { navigate("review") },
                            enabled = active != null && files.isNotEmpty(),
                            modifier = actionModifier.testTag("diff-reader-review")) {
                            CodexIcon(CodexGlyph.FactCheck, null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(5.dp))
                            Text("代码审查")
                        }
                    },
                    second = { actionModifier ->
                        CodexSecondaryButton(onClick = {
                            clipboard.setText(AnnotatedString(displayedDiff))
                            copied = true
                        }, enabled = displayedDiff.isNotBlank(),
                            modifier = actionModifier.testTag("diff-reader-copy")) {
                            CodexIcon(CodexGlyph.ContentCopy, null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(5.dp))
                            Text(if (copied) "已复制" else "复制全部差异")
                        }
                    }
                )
                if (active != null && !reviewTurn.isNullOrBlank()) CodexTextAction(onClick = {
                    if (appendTaskInstruction(vm, active, "请依据本次审查结果修复已确认的问题，运行相关测试并重新审查，说明验证结果。")) navigate("chat")
                }, enabled = !running, modifier = Modifier.fillMaxWidth().testTag("diff-review-repair")) {
                    Text("修复审查问题并复查")
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    CodexCheckBox(checked = wrapLines, onCheckedChange = { wrapLines = it },
                        modifier = Modifier.testTag("diff-line-wrap"))
                    Text("长代码行自动换行", style = MaterialTheme.typography.labelMedium,
                        color = Ink.muted)
                }
            }
        }
        if (active == null || displayedDiff.isBlank()) {
            item {
                CodexEmptyState(
                    "暂无可展示的代码差异",
                    if (active == null) "先启动或恢复任务，修改文件后会显示实时差异。"
                    else "当前会话尚未上报代码修改。可以返回任务继续工作。",
                    actionLabel = "返回任务",
                    onAction = { navigate("chat") },
                    icon = CodexGlyph.Code,
                    artworkRes = R.drawable.ic_empty_diff
                )
            }
        } else {
            visibleFiles.forEach { index ->
                val file = files[index]
                item(key = "diff-heading-${fileKeys[index]}", contentType = "diff-heading") {
                    WorkSection(Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 6.dp), WorkSectionKind.Status) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CodexIcon(if (file.binary) CodexGlyph.Attachment
                                else CodexGlyph.Description,
                                contentDescription = null, tint = Ink.copper,
                                modifier = Modifier.size(22.dp))
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(file.path, style = MaterialTheme.typography.titleMedium,
                                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Text(if (file.binary) "二进制文件变更"
                                    else "+${file.additions} 行 · −${file.deletions} 行",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = Ink.muted)
                            }
                            CodexTextAction(
                                onClick = {
                                    updateExpanded(if (index in expanded) expanded - index
                                    else expanded + index)
                                },
                                modifier = Modifier.heightIn(min = 48.dp)
                            ) {
                                Text(if (index in expanded) "收起" else "展开")
                                CodexIcon(if (index in expanded) CodexGlyph.ExpandLess
                                    else CodexGlyph.ExpandMore,
                                    contentDescription = null)
                            }
                        }
                    }
                }
                if (index in expanded) {
                    items(file.lines.size, key = { line -> "diff-line-${fileKeys[index]}-$line" },
                        contentType = { "diff-line" }) { lineIndex ->
                        val line = file.lines[lineIndex]
                        val tone = when {
                            line.startsWith("+") && !line.startsWith("+++") -> Ink.jade
                            line.startsWith("-") && !line.startsWith("---") -> Ink.red
                            line.startsWith("@@") -> Ink.copper
                            else -> Ink.muted
                        }
                        Surface(
                            color = when {
                                tone == Ink.jade -> Ink.jade.copy(alpha = .06f)
                                tone == Ink.red -> Ink.red.copy(alpha = .06f)
                                else -> Ink.recessed
                            },
                            shape = androidx.compose.ui.graphics.RectangleShape,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                                val numbers = lineNumbers[index][lineIndex]
                                Text(
                                    listOf(numbers.old?.toString().orEmpty(),
                                        numbers.new?.toString().orEmpty())
                                        .joinToString(" ", transform = { it.padStart(4) }),
                                    modifier = Modifier.padding(start = 4.dp, top = 3.dp)
                                        .width((76f * codexEffectiveFontScale().coerceIn(1f, 1.5f)).dp)
                                        .testTag("diff-line-numbers-$index-$lineIndex"),
                                    color = Ink.muted,
                                    fontFamily = FontFamily.Monospace,
                                    style = MaterialTheme.typography.labelMedium,
                                    softWrap = false
                                )
                                SelectionContainer(Modifier.weight(1f)) {
                                    Text(line.ifEmpty { " " },
                                        modifier = Modifier
                                            .then(if (wrapLines) Modifier else Modifier.horizontalScroll(rememberScrollState()))
                                            .padding(horizontal = 5.dp, vertical = 3.dp),
                                        color = tone,
                                        fontFamily = FontFamily.Monospace,
                                        style = MaterialTheme.typography.labelMedium,
                                        softWrap = wrapLines)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
