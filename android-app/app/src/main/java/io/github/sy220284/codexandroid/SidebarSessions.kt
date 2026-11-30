package io.github.sy220284.codexandroid

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import org.json.JSONObject

internal class SidebarUiState(initialIndex: Int = 0, initialOffset: Int = 0) {
    var searching by mutableStateOf(false)
    var search by mutableStateOf("")
    var fullText by mutableStateOf(false)
    var archived by mutableStateOf(false)
    var projectOnly by mutableStateOf(false)
    // Persist coordinates only. LazyListState owns live layout/prefetch handles
    // and must never outlive the mounted list that attached them.
    var savedIndex = initialIndex
        private set
    var savedOffset = initialOffset
        private set
    fun savePosition(index: Int, offset: Int) {
        savedIndex = index
        savedOffset = offset
    }
    fun resetFilter() { search = ""; fullText = false; archived = false; projectOnly = false }
    companion object {
        val Saver = listSaver<SidebarUiState, Int>(
            save = { listOf(it.savedIndex, it.savedOffset) },
            restore = { SidebarUiState(it[0], it[1]) })
    }
}

@Composable
private fun rememberSidebarScroll(state: SidebarUiState): LazyListState {
    val scroll = remember(state) { LazyListState(state.savedIndex, state.savedOffset) }
    LaunchedEffect(state, scroll) {
        snapshotFlow { scroll.firstVisibleItemIndex to scroll.firstVisibleItemScrollOffset }
            .collect { (index, offset) -> state.savePosition(index, offset) }
    }
    DisposableEffect(state, scroll) {
        onDispose { state.savePosition(scroll.firstVisibleItemIndex, scroll.firstVisibleItemScrollOffset) }
    }
    return scroll
}

/** Keep prepared directory data warm outside the interactive list. Dispose
 * closed layout nodes instead of retaining deactivated lazy subcompositions. */
@Composable
internal fun SidebarDirectorySurface(vm: CodexViewModel, onOpenThread: (String) -> Unit,
    state: SidebarUiState, continuationLabel: String?, active: Boolean, publishDirectory: Boolean) {
    val normal = collectNormalSessionDirectory(vm, publishDirectory)
    if (active) {
        key(normal.scope.account, normal.scope.session) {
            SidebarSessions(vm, onOpenThread, modifier = Modifier.fillMaxSize(), uiState = state,
                continuationLabel = continuationLabel, active = active,
                publishDirectory = publishDirectory, normalDirectory = normal)
        }
    }
}

/** The single session surface: flat list, on-demand search and archive management. */
@Composable
internal fun SidebarSessions(
    vm: CodexViewModel, onOpenThread: (String) -> Unit,
    modifier: Modifier = Modifier, uiState: SidebarUiState? = null,
    continuationLabel: String? = null, active: Boolean = true, publishDirectory: Boolean = true,
    normalDirectory: NormalSessionDirectory
) {
    val state = uiState ?: rememberSaveable(saver = SidebarUiState.Saver) { SidebarUiState() }
    val scroll = rememberSidebarScroll(state)
    val searchHistory by vm.sessions.recentSearches.state.collectAsStateWithLifecycle()
    val data by vm.data.collectEntries("sidebarThreads", "archivedThreads")
    val loading by vm.loading.collectProjection { it.intersect(setOf("sidebarThreads", "archivedThreads", "threadLibraryAction", "threadLibraryBulk")) }
    val errors by vm.errors.collectEntries("sidebarThreads", "archivedThreads", "threadLibraryAction", "threadLibraryBulk")
    val status by vm.bridge.status.collectAsStateWithLifecycle()
    val running by vm.running.collectAsStateWithLifecycle()
    val switching by vm.threadSwitching.collectAsStateWithLifecycle()
    val starting by vm.firstThreadStarting.collectAsStateWithLifecycle()
    val activeId by vm.activeThread.collectAsStateWithLifecycle()
    val executions by vm.threadExecutions.collectAsStateWithLifecycle()
    val activities by vm.threadActivities.collectAsStateWithLifecycle()
    val prompts by vm.bridge.prompts.collectAsStateWithLifecycle()
    val workspace by vm.activeWorkspace.collectAsStateWithLifecycle()
    val pins by vm.sessions.pins.collectAsStateWithLifecycle()
    val receipts by vm.sessions.receipts.collectAsStateWithLifecycle()
    val searchResult by vm.sessions.searchResult.collectAsStateWithLifecycle()
    val searchBusy by vm.sessions.searching.collectAsStateWithLifecycle()
    val searchError by vm.sessions.searchError.collectAsStateWithLifecycle()
    val completed by vm.bulkCompletedThreadIds.collectAsStateWithLifecycle()
    val connected = status == EngineStatus.Connected
    val busy = switching || starting || "threadLibraryAction" in loading || "threadLibraryBulk" in loading
    val answerMethods = remember { setOf("item/tool/requestUserInput", "mcpServer/elicitation/request") }
    val approvals = remember(prompts) {
        prompts.filter { it.method !in answerMethods && it.method != "item/tool/call" }
            .groupingBy { it.params.optString("threadId") }.eachCount()
    }
    val questions = remember(prompts) {
        prompts.filter { it.method in answerMethods }.map { it.params.optString("threadId") }.toSet()
    }
    val currentActivities = remember(activities, questions, approvals) {
        activities + questions.filter { (approvals[it] ?: 0) == 0 }
            .associateWith { ThreadActivity.WaitingAnswer }
    }
    val accountRevision by vm.catalogWarmup.accountRevision.collectAsStateWithLifecycle()
    val session by vm.bridge.connectedSession.collectAsStateWithLifecycle()
    var section by remember { mutableStateOf<AndroidThreadSection?>(null) }
    var sectionRows by remember(section?.id, state.archived, session, accountRevision) { mutableStateOf<List<JSONObject>?>(null) }
    var sectionError by remember(section?.id, state.archived, session, accountRevision) { mutableStateOf("") }
    var sectionRevision by remember { mutableIntStateOf(0) }
    var managingSections by remember { mutableStateOf(false) }
    var moving by remember { mutableStateOf<Map<String, Set<String>>?>(null) }
    val response = data[if (state.archived) "archivedThreads" else "sidebarThreads"]
    LaunchedEffect(active, section, state.archived, connected, sectionRevision, session, accountRevision) {
        val selected = section
        val archivedRequest = state.archived
        sectionError = ""
        if (active && selected != null && connected) {
            try {
                sectionRows = capabilityPages { cursor ->
                    vm.capabilityRequest("thread/list",
                        ThreadSectionContract.threadList(archivedRequest, "", cursor, selected.id))
                }
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                if (cancel !is kotlinx.coroutines.TimeoutCancellationException) throw cancel
                sectionError = capabilityError(cancel)
            } catch (failure: Exception) {
                sectionError = capabilityError(failure)
            }
        }
    }
    LaunchedEffect(vm, active) {
        if (!active) return@LaunchedEffect
        vm.bridge.events.collect { event ->
            if (section != null && event.optString("method") in setOf(
                    "thread/section/changed", "thread/archived", "thread/unarchived", "thread/closed")) {
                sectionRevision++
            }
        }
    }
    val answerVersions by vm.answerVersions.state.collectAsStateWithLifecycle()
    val query = state.search
    val archived = state.archived
    val fullText = state.fullText
    val remote by vm.conversationState.collectProjection { it.remote }
    val directoryInput = SessionDirectoryInput(SessionDirectoryScope(session, accountRevision, section?.id,
        fullText, archived, query, state.projectOnly, workspace, remote), response, sectionRows,
        answerVersions, searchResult, pins)
    // Only an exact normal-scope match consumes the prewarmed directory.
    // Search, archive, section and project filters retain their own existing query.
    val directory by if (directoryInput.scope == normalDirectory.scope) normalDirectory.presentation
        else collectSessionDirectory(vm, directoryInput, publishDirectory)
    val rows = if (directoryInput.available) directory?.getOrNull()?.rows.orEmpty() else emptyList()
    val visiblePins = if (directoryInput.available) directory?.getOrNull()?.pinned.orEmpty() else emptySet()
    var selection by remember { mutableStateOf(false) }
    var selectedIds by remember { mutableStateOf(setOf<String>()) }
    var menu by remember { mutableStateOf<JSONObject?>(null) }
    var rename by remember { mutableStateOf<JSONObject?>(null) }
    var name by rememberSaveable { mutableStateOf("") }
    var confirm by remember { mutableStateOf<Pair<String, List<String>>?>(null) }
    // Transient search, selection and modal ownership end on close.
    // The shell retains the normal data projection and saved list position.
    LaunchedEffect(active, session, accountRevision) {
        if (!active) {
            section = null
            selection = false
            selectedIds = emptySet()
            menu = null
            rename = null
            name = ""
            confirm = null
            managingSections = false
            moving = null
        }
    }
    LaunchedEffect(active, state.archived, connected) { vm.sessions.showArchive(active && state.archived && connected) }
    DisposableEffect(vm) { onDispose { vm.sessions.showArchive(false) } }
    LaunchedEffect(active, state.searching, state.fullText, state.archived, state.search, connected, section?.id, state.projectOnly) {
        if (!active) return@LaunchedEffect
        if (state.searching && state.fullText) {
            delay(250)
            vm.sessions.search(state.search, state.archived)
        } else vm.sessions.search("", state.archived)
        if (state.searching) scroll.scrollToItem(0)
        selection = false
        selectedIds = emptySet()
    }
    LaunchedEffect(completed) { selectedIds = selectedIds - completed }
    fun toggle(id: String) { selectedIds = if (id in selectedIds) selectedIds - id else selectedIds + id }
    fun canManage(row: JSONObject): Boolean {
        val id = SessionListPolicy.id(row)
        return connected && !busy && answerVersions.members(id).none { it in executions } &&
            !ThreadActivityPolicy.isActive(currentActivities[id] ?: ThreadActivityPolicy.fromThread(row))
    }
    fun moveRows(ids: Collection<String>) {
        moving = ids.associateWith { answerVersions.members(it).toSet() }
    }
    Column(modifier.fillMaxSize()) {
        if (section != null && !state.fullText && !selection) Row(
            Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically
        ) {
            Text(section?.name.orEmpty(), modifier = Modifier.weight(1f).padding(start = 12.dp),
                style = MaterialTheme.typography.labelMedium, color = Ink.muted,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            CodexTextAction(onClick = { section = null }) { Text("清除分组筛选") }
        }
        if (section != null && !state.fullText && connected) {
            if (sectionError.isNotBlank()) CodexNotice(sectionError, NoticeTone.Error,
                actionLabel = "重试", onAction = { sectionRevision++ })
            else if (sectionRows == null) AtlasOperationProgress("正在读取分组会话")
            else if (directory?.isSuccess == true && rows.isEmpty()) Text("当前分组没有匹配会话", color = Ink.muted)
        }
        continuationLabel?.let { Text("选择会话后继续：$it", style = MaterialTheme.typography.labelMedium,
            modifier = Modifier.padding(8.dp)) }
        if (state.searching) {
            ClipboardQueryAction("使用剪贴板检索会话", state.search, onQuery = { term ->
                state.search = term
                vm.sessions.recentSearches.record(state.fullText, term)
            }, onClear = { state.search = "" }, tag = "sidebar-clipboard-query")
            SidebarQueryFilters(state)
            val recent = if (state.fullText) searchHistory.full else searchHistory.title
            if (recent.isNotEmpty()) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("最近搜索", modifier = Modifier.weight(1f), style = MaterialTheme.typography.labelSmall)
                    CodexTextAction(onClick = {
                        vm.sessions.recentSearches.clear(state.fullText)
                    }) { Text("清除记录") }
                }
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    recent.forEach { term ->
                        CodexFilterChip(selected = state.search == term, onClick = { state.search = term },
                            label = { Text(term, maxLines = 1, overflow = TextOverflow.Ellipsis) })
                    }
                }
            }
            if (searchHistory.error.isNotBlank()) ErrorText(searchHistory.error)
            if (searchBusy && state.fullText && rows.isEmpty()) AtlasOperationProgress("正在搜索正文")
            else if (directory?.isSuccess == true && state.search.isNotBlank() && rows.isEmpty() &&
                (!state.fullText || searchResult?.first == (state.archived to state.search.trim())))
                Text("未找到匹配会话", style = MaterialTheme.typography.labelSmall, color = Ink.muted)
            if (state.fullText && searchError.isNotBlank())
                CodexNotice(PresentationPolicy.readableError(searchError), NoticeTone.Error,
                    actionLabel = "重试", onAction = { vm.sessions.search(state.search, state.archived) })
        }
        errors["sidebarThreads"]?.let { error ->
            CodexNotice(PresentationPolicy.readableError(error), NoticeTone.Warning,
                actionLabel = "重试", onAction = vm::syncRecentThreads)
        }
        if (state.archived && response == null && "sidebarThreads" in loading)
            AtlasOperationProgress("正在读取归档会话")
        directory?.exceptionOrNull()?.let { ErrorText(it.message ?: "会话目录处理失败") }
        if (state.searching && state.search.isNotBlank() && !searchBusy && rows.isNotEmpty()) {
            Text("匹配会话 · ${rows.size} 项", style = MaterialTheme.typography.labelMedium,
                color = Ink.muted, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
        }
        SidebarSessionsContent(ordered = rows, modifier = Modifier.weight(1f).fillMaxWidth(),
            connected = connected, activeId = activeId, running = running, switching = busy,
            onOpenThread = { id ->
                val row = rows.firstOrNull { SessionListPolicy.id(it) == id }
                when {
                    selection -> if (row != null && canManage(row)) toggle(id)
                    state.archived -> menu = row
                    else -> onOpenThread(id)
                }
            },
            liveActivities = currentActivities, liveExecutions = executions,
            onStopThread = vm::interruptThread, uiState = state, pinned = visiblePins, scroll = scroll,
            readStates = receipts, approvalsByThread = approvals, activeWorkspace = workspace,
            selectedIds = selectedIds, selecting = selection,
            onLongPress = { row -> if (!selection) menu = row else if (canManage(row)) toggle(SessionListPolicy.id(row)) })
        if (selection) ThreadBulkToolbar(selectedCount = selectedIds.size, archived = state.archived,
            enabled = connected && !busy,
            onSelectAll = { selectedIds = rows.filter(::canManage).map(SessionListPolicy::id).toSet() },
            onClear = { selectedIds = emptySet() },
            onFinish = { selectedIds = emptySet(); selection = false },
            onAction = { kind ->
                when (kind) {
                    "move" -> moveRows(selectedIds)
                    "pin", "unpin" -> if (vm.sessions.setPinned(
                            selectedIds.map(answerVersions::root).toSet(), kind == "pin")) {
                        selectedIds = emptySet()
                        selection = false
                    }
                    else -> confirm = kind to selectedIds.toList()
                }
            })
    }
    if (active && (managingSections || moving != null)) {
        ThreadSectionSheet(vm, section, moving,
            onFilter = { section = it; sectionRevision++; managingSections = false },
            onMoved = { completedMoves ->
                selectedIds -= completedMoves
                if (selectedIds.isEmpty()) selection = false
                sectionRevision++
                vm.syncRecentThreads()
            },
            onDismiss = { managingSections = false; moving = null })

    }
    menu?.takeIf { active }?.let { row ->
        val id = SessionListPolicy.id(row)
        val canEdit = canManage(row)
        val read = receipts[id]
        CodexActionDialog(title = SessionListPolicy.title(row), onDismiss = { menu = null },
            actions = buildList {
                add(CodexSheetAction(if (answerVersions.root(id) in pins) "取消置顶" else "置顶会话", CodexGlyph.Pin,
                    onClick = { vm.sessions.togglePin(answerVersions.root(id)) }, testTag = "session-pin"))
                if (read != null) add(CodexSheetAction(
                    if (SessionListPolicy.unread(read)) "标记为已读" else "标记为未读",
                    CodexGlyph.RadioButtonChecked, onClick = { vm.sessions.markRead(id, !SessionListPolicy.unread(read)) },
                    enabled = connected, testTag = "session-read-state"))
                add(CodexSheetAction("重命名", CodexGlyph.Edit, enabled = canEdit,
                    onClick = { name = SessionListPolicy.title(row); rename = row }, testTag = "session-rename"))
                if (id in executions) add(CodexSheetAction("停止任务", CodexGlyph.Stop,
                    enabled = connected && executions[id]?.turnId != null, onClick = { vm.interruptThread(id) }))
                add(CodexSheetAction("批量管理", CodexGlyph.SelectAll, enabled = canEdit && !state.fullText,
                    onClick = { selection = true; selectedIds = setOf(id) }, testTag = "session-multi-select"))
                add(CodexSheetAction(if (state.archived) "恢复会话" else "归档会话",
                    if (state.archived) CodexGlyph.Unarchive else CodexGlyph.Archive, enabled = canEdit,
                    onClick = { confirm = (if (state.archived) "unarchive" else "archive") to listOf(id) },
                    testTag = "session-archive"))
                add(CodexSheetAction("管理分组", CodexGlyph.Folder, enabled = connected && !busy && !state.fullText,
                    onClick = { managingSections = true }, testTag = "session-manage-sections"))
                add(CodexSheetAction("移动会话", CodexGlyph.Folder, enabled = canEdit,
                    onClick = { moveRows(listOf(id)) }, testTag = "session-move"))
                add(CodexSheetAction("删除会话", CodexGlyph.DeleteOutline, enabled = canEdit,
                    destructive = true, onClick = { confirm = "delete" to listOf(id) }, testTag = "session-delete"))
            })
    }
    rename?.takeIf { active }?.let { row ->
        CodexDialogFrame(onDismissRequest = { rename = null }, title = { Text("重命名会话") },
            text = { ActionReplyRow(name, { name = it }, label = { Text("会话名称") },
                singleLine = true, modifier = Modifier.fillMaxWidth(), directText = true) },
            confirmButton = { CodexSecondaryButton(onClick = {
                vm.rpc("threadLibraryAction", "thread/name/set", JSONObject()
                    .put("threadId", answerVersions.root(SessionListPolicy.id(row))).put("name", name.trim()))
                rename = null
            }, enabled = name.isNotBlank() && canManage(row)) { Text("保存名称") } },
            dismissButton = { CodexTextAction(onClick = { rename = null }) { Text("取消") } })
    }
    confirm?.takeIf { active }?.let { (kind, ids) ->
        val label = ThreadBulkActionPolicy.display(kind)
        CodexConfirmDialog(title = label + "会话",
            message = if (kind == "delete") "将永久删除所选会话及全部回答版本的历史记录，请核对范围。"
                else "将" + label + "所选会话。",
            detail = "已选择 ${ids.size} 条会话",
            confirmLabel = "确认" + label, destructive = kind == "delete",
            onConfirm = {
                vm.bulkThreadAction(kind, ids) { sectionRevision++; vm.syncRecentThreads() }
                confirm = null
            }, onDismiss = { confirm = null })
    }
}

@Composable
internal fun SidebarSessionsContent(
    ordered: List<JSONObject>, modifier: Modifier = Modifier, connected: Boolean,
    activeId: String?, running: Boolean, switching: Boolean, onOpenThread: (String) -> Unit,
    pendingApprovals: Int = 0, liveActivities: Map<String, ThreadActivity> = emptyMap(),
    liveExecutions: Map<String, ThreadExecution> = emptyMap(), onStopThread: (String) -> Unit = {},
    uiState: SidebarUiState? = null, pinned: Set<String> = emptySet(),
    readStates: Map<String, JSONObject> = emptyMap(), approvalsByThread: Map<String, Int> = emptyMap(),
    activeWorkspace: String = "", selectedIds: Set<String> = emptySet(), selecting: Boolean = false,
    onLongPress: ((JSONObject) -> Unit)? = null,
    scroll: LazyListState? = null
) {
    val state = uiState ?: rememberSaveable(saver = SidebarUiState.Saver) { SidebarUiState() }
    val listState = scroll ?: rememberSidebarScroll(state)
    // Preserve server ordering within each group; do not rearrange search or bulk selections.
    val searching = state.searching
    val archived = state.archived
    val runningIds = liveExecutions.keys
    // A single pass over the already ordered directory; finite buckets preserve
    // source order and avoid groupBy maps and sorting in the display path.
    val grouped = remember(ordered, searching, selecting, archived, pinned, activeId, runningIds) {
        if (searching || selecting) listOf("" to ordered)
        else if (archived) listOf("已归档" to ordered)
        else {
            val buckets = Array(4) { ArrayList<JSONObject>() }
            for (row in ordered) {
                val id = SessionListPolicy.id(row)
                val bucket = when {
                    id in pinned -> 0
                    id == activeId -> 1
                    id in runningIds -> 2
                    else -> 3
                }
                buckets[bucket].add(row)
            }
            listOf("置顶", "当前会话", "后台运行", "历史会话")
                .mapIndexedNotNull { index, label -> buckets[index].takeIf { it.isNotEmpty() }?.let { label to it } }
        }
    }
    LazyColumn(state = listState, modifier = modifier.fillMaxWidth().testTag("sidebar-thread-list"),
        verticalArrangement = Arrangement.spacedBy(3.dp), contentPadding = PaddingValues(bottom = 8.dp)) {
        grouped.forEach { (label, entries) ->
            if (label.isNotBlank() && entries.isNotEmpty()) item(key = "session-group:$label", contentType = "session-group") {
                Text(label, modifier = Modifier.padding(start = 10.dp, top = 10.dp, bottom = 4.dp),
                    color = Ink.muted, style = MaterialTheme.typography.labelMedium)
            }
            items(entries, key = SessionListPolicy::id, contentType = { "session-row" }) { row ->
            val id = SessionListPolicy.id(row)
            val count = approvalsByThread[id] ?: if (id == activeId) pendingApprovals else 0
            val activity = SessionListPolicy.activity(row, liveActivities[id],
                id in liveExecutions || running && id == activeId, count)
            SidebarSessionRow(item = row, active = id == activeId, running = false,
                enabled = connected && !switching, onClick = { onOpenThread(id) },
                pendingApprovals = count, activity = activity,
                pinned = id in pinned, unread = SessionListPolicy.unread(readStates[id]),
                crossProject = activeWorkspace.isNotBlank() && row.optString("cwd").isNotBlank() &&
                    row.optString("cwd") != activeWorkspace,
                selecting = selecting, checked = id in selectedIds,
                onLongPress = onLongPress?.let { action -> { action(row) } },
                onStop = if (liveExecutions[id]?.turnId != null && !selecting) { { onStopThread(id) } } else null,
                stopEnabled = connected, query = if (state.searching) state.search.trim() else "")
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun SidebarSessionRow(
    item: JSONObject, active: Boolean, running: Boolean, enabled: Boolean, onClick: () -> Unit,
    pendingApprovals: Int = 0, activity: ThreadActivity = ThreadActivityPolicy.fromThread(item),
    pinned: Boolean = false, unread: Boolean = false, crossProject: Boolean = false,
    selecting: Boolean = false, checked: Boolean = false, onLongPress: (() -> Unit)? = null,
    onStop: (() -> Unit)? = null, stopEnabled: Boolean = enabled, query: String = ""
) {
    val id = SessionListPolicy.id(item)
    val actual = SessionListPolicy.activity(item, activity, running, pendingApprovals)
    val reduced by UiPreferences.reducedMotion.collectAsStateWithLifecycle()
    // Keep frame-by-frame selection changes in drawing, not row composition.
    val canvas = Ink.canvas
    val color = animateColorAsState(
        if (active && !selecting) Ink.copper.copy(alpha = .09f).compositeOver(canvas)
        else if (checked) Ink.elevated else canvas,
        tween(CodexMotion.duration(CodexMotion.selection, reduced)), label = "session-selection")
    val marker = animateColorAsState(
        if (active && !selecting) Ink.copper else Ink.copper.copy(alpha = 0f),
        tween(CodexMotion.duration(CodexMotion.selection, reduced)), label = "session-current-marker")
    Surface(modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
        .testTag("sidebar-thread-" + id).semantics { selected = active || checked }
        .combinedClickable(enabled = enabled, role = androidx.compose.ui.semantics.Role.Button,
            onClickLabel = "打开会话", onClick = onClick, onLongClick = onLongPress,
            onLongClickLabel = "管理会话"), shape = RoundedCornerShape(10.dp),
        color = Color.Transparent, contentColor = Ink.parchment) {
        Row(Modifier.fillMaxWidth().drawBehind {
            val fill = color.value
            if (fill != canvas) drawRect(fill)
            val indicator = marker.value
            if (indicator.alpha > 0f) {
                val markerHeight = (size.height - 16.dp.toPx()).coerceAtLeast(0f)
                drawRoundRect(indicator, topLeft = Offset(2.dp.toPx(), (size.height - markerHeight) / 2),
                    size = Size(3.dp.toPx(), markerHeight), cornerRadius = CornerRadius(1.5.dp.toPx()))
            }
        }.padding(start = 12.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            if (selecting) CodexCheckBox(checked = checked, enabled = enabled, onCheckedChange = { onClick() })
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(sessionMatchText(SessionListPolicy.title(item), query),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (active || unread) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = if (active || unread || query.isNotBlank() || codexEffectiveFontScale() > 1.3f) 2 else 1,
                    overflow = TextOverflow.Ellipsis)
                val stateLabel = when (actual) {
                    ThreadActivity.WaitingApproval -> if (pendingApprovals > 0) "等待确认 ${pendingApprovals} 项" else "等待审批"
                    ThreadActivity.WaitingAnswer -> "等待回答"
                    ThreadActivity.Running -> "正在执行"
                    ThreadActivity.Failed -> "任务运行异常"
                    ThreadActivity.Idle -> if (crossProject) {
                        val path = item.optString("cwd")
                        val leaf = PresentationPolicy.meaningful(path.trimEnd('/').substringAfterLast('/'))
                        if (leaf == "projects" || leaf.isBlank()) PresentationPolicy.workspaceName(path) else leaf
                    } else ""
                }
                if (stateLabel.isNotBlank()) Text(stateLabel, style = MaterialTheme.typography.labelSmall,
                    color = when (actual) {
                        ThreadActivity.Running -> Ink.jade
                        ThreadActivity.WaitingApproval, ThreadActivity.WaitingAnswer -> Ink.warning
                        ThreadActivity.Failed -> Ink.red
                        else -> Ink.muted
                    }, maxLines = 1, overflow = TextOverflow.Ellipsis)
                PresentationPolicy.meaningful(item.optString("searchSnippet")).takeIf { it.isNotBlank() }?.let {
                    Text(sessionMatchText(it, query), style = MaterialTheme.typography.bodySmall, color = Ink.muted,
                        maxLines = 3, overflow = TextOverflow.Ellipsis)
                }
            }
            if (pinned) CodexIcon(CodexGlyph.Pin, "已置顶", Modifier.size(16.dp), Ink.muted)
            if (unread) CodexIcon(CodexGlyph.RadioButtonChecked, "未读", Modifier.size(12.dp), Ink.coral)
            if (onStop != null) CodexIconAction(onClick = onStop, enabled = stopEnabled,
                modifier = Modifier.size(48.dp).testTag("sidebar-task-stop-" + id)) {
                CodexIcon(CodexGlyph.Stop, "停止会话")
            }
        }
    }
}

@Composable
private fun sessionMatchText(text: String, query: String): androidx.compose.ui.text.AnnotatedString {
    val highlight = Ink.copper
    return remember(text, query, highlight) { buildAnnotatedString {
        if (query.isBlank()) append(text)
        else {
            var from = 0
            while (from < text.length) {
                val index = text.indexOf(query, startIndex = from, ignoreCase = true)
                if (index < 0) { append(text.substring(from)); break }
                append(text.substring(from, index))
                withStyle(SpanStyle(color = highlight, fontWeight = FontWeight.SemiBold)) {
                    append(text.substring(index, index + query.length))
                }
                from = index + query.length
            }
        }
    } }
}
