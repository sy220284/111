package io.github.sy220284.codexandroid

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch

/** Only the timeline viewport observes high-frequency presentation snapshots. */
@Composable
internal fun ConversationTimelineViewport(
    vm: CodexViewModel, thread: String?, switching: Boolean, busy: Boolean,
    firstThreadStarting: Boolean, compactWorkArea: Boolean, setupHint: ChatSetupHint?,
    navigate: (String) -> Unit, modifier: Modifier = Modifier
) {
    val olderTimelineCount by vm.olderTimelineCount.collectAsStateWithLifecycle()
    val olderCursor by vm.olderServerCursor.collectAsStateWithLifecycle()
    val loadingEarlier by vm.loadingEarlier.collectAsStateWithLifecycle()
    val olderPageVisible = (olderTimelineCount > 0 || olderCursor != null) && thread != null
    val projection by collectTimelinePresentation(vm, thread, olderPageVisible)
    val frame = projection?.frame
    val contextLoading = switching || frame == null || frame.threadId != thread
    val items = if (contextLoading) emptyList() else frame?.timeline.orEmpty()
    val rows = if (contextLoading) emptyList() else projection?.rows.orEmpty()
    val displayRows = if (contextLoading) emptyList() else projection?.displayRows.orEmpty()
    val answerVersions by vm.answerVersions.state.collectAsStateWithLifecycle()
    val reducedMotion by UiPreferences.reducedMotion.collectAsStateWithLifecycle()
    val scroll = rememberLazyListState()
    val scope = rememberCoroutineScope()
    var followTail by rememberSaveable { mutableStateOf(true) }
    var autoScrolling by remember { mutableStateOf(false) }
    var userScrolling by remember { mutableStateOf(false) }
    var lastKnownStepCount by rememberSaveable { mutableIntStateOf(0) }
    var lastKnownTail by remember { mutableStateOf<TimelineItem?>(null) }
    var unreadSteps by rememberSaveable { mutableIntStateOf(0) }
    var observedThread by remember { mutableStateOf(thread) }
    var turnAction by remember(thread) { mutableStateOf<Pair<TimelineItem, MessageTurnAction>?>(null) }
    var outlineOpen by remember(thread) { mutableStateOf(false) }
    var headingTarget by remember(thread) { mutableStateOf<ReplyHeadingEntry?>(null) }
    var filePreview by remember(thread) { mutableStateOf<ModelPreviewRequest?>(null) }
    var remoteDelivery by remember(thread) { mutableStateOf<RemoteDeliveryRequest?>(null) }
    var anchorKey by rememberSaveable(thread) { mutableStateOf<String?>(null) }
    var anchorRowKey by rememberSaveable(thread) { mutableStateOf<String?>(null) }
    var anchorOffset by rememberSaveable(thread) { mutableIntStateOf(0) }
    var restoreAnchor by remember(thread) { mutableStateOf(!followTail && anchorKey != null) }
    val mutatingHistory by vm.loading.collectProjection {
        "threadFork:$thread" in it || "threadRevert:$thread" in it
    }
    val familyBusy by vm.threadExecutions.collectProjection { executions -> thread?.let { id -> answerVersions.members(id).any { it != id && it in executions } } ?: false }
    val connected by vm.bridge.status.collectProjection { it == EngineStatus.Connected }
    val savingPermissions by vm.securitySaveBusy.collectAsStateWithLifecycle()
    val restarting by vm.connectionRestarter.busy.collectAsStateWithLifecycle()
    val steering by vm.steerBusy.collectAsStateWithLifecycle()
    val queueBusy by vm.loading.collectProjection { "queueWrite" in it || "interrupt" in it }
    val queueData by vm.data.collectEntries("queue:$thread")
    val queue = queueData["queue:$thread"]
    val queuedAnswers = remember(queue) { AsyncReplyContract.answeredFromQueue(queue) }
    fun answered(id: String) = id in queuedAnswers || (!contextLoading && projection?.answered(id) == true)
    val canSwitchVersion = connected && !busy && !contextLoading && thread != null && !loadingEarlier &&
        !firstThreadStarting && !mutatingHistory && !savingPermissions && !restarting
    val canChangeTurn = canSwitchVersion && !familyBusy
    val ownedVersion = thread?.let { answerVersions.ownedChoice(it) }
    val fallbackVersion = ownedVersion?.takeIf { version ->
        val turn = version.versions[version.index].turnId
        projection?.hasFormalTurn(turn) != true
    }
    val recoveryCount = if (fallbackVersion != null && items.isNotEmpty()) 1 else 0
    val visibleGroups = displayRows.size + recoveryCount
    val logicalGroups = rows.size + recoveryCount
    val latestIndex = TimelineViewportPolicy.latestIndex(visibleGroups, olderPageVisible)

    // 被动内容增长不能被误判为用户离开底部；主动滚动时才暂停跟随。
    LaunchedEffect(scroll) {
        scroll.interactionSource.interactions.collect { interaction ->
            if (interaction is DragInteraction.Start) {
                userScrolling = true
                followTail = false
                restoreAnchor = false
            }
        }
    }
    LaunchedEffect(scroll) {
        snapshotFlow { Triple(scroll.isScrollInProgress, scroll.canScrollForward, autoScrolling) }
            .collect { (scrolling, canForward, automatic) ->
                if (scrolling && scroll.isScrollInProgress && !automatic && !autoScrolling) {
                    userScrolling = true
                    followTail = false
                    restoreAnchor = false
                } else if (!scrolling && userScrolling && !automatic) {
                    userScrolling = false
                    if (!canForward && scroll.layoutInfo.totalItemsCount > 0) {
                        followTail = true
                        unreadSteps = 0
                    }
                }
            }
    }
    val hasOlderPage by rememberUpdatedState(olderPageVisible)
    val currentGroupCount by rememberUpdatedState(visibleGroups)
    val currentTailKey by rememberUpdatedState(if (recoveryCount > 0) "answer-version-recovery" else displayRows.lastOrNull()?.key)
    val currentTail by rememberUpdatedState(if (contextLoading) null else projection?.tail)
    val currentLogicalCount by rememberUpdatedState(logicalGroups)
    val currentPresentation by rememberUpdatedState(if (contextLoading) null else projection)
    LaunchedEffect(scroll, thread) {
        snapshotFlow { Triple(scroll.isScrollInProgress, scroll.layoutInfo.visibleItemsInfo.firstOrNull()?.key,
            scroll.firstVisibleItemScrollOffset) }.collect { (scrolling, key, offset) ->
            if (!scrolling && !followTail && !restoreAnchor && !autoScrolling && key is String && key != "timeline-older-pages") {
                anchorKey = key; anchorOffset = offset
                val presentation = currentPresentation
                anchorRowKey = presentation?.displayRows?.getOrNull(presentation.displayIndex(key))?.row?.key
            }
        }
    }
    LaunchedEffect(displayRows, followTail, contextLoading) {
        val anchor = anchorKey
        if (!contextLoading && !followTail && !scroll.isScrollInProgress && anchor != null &&
            (restoreAnchor || projection?.displayIndex(anchor) == -1)) {
            val direct = projection?.displayIndex(anchor) ?: -1
            val logical = if (direct < 0) ReplyReadingNavigation.replacementIndex(rows, anchorRowKey ?: anchor) else -1
            val replacement = if (direct >= 0) direct else if (logical >= 0) projection?.displayIndex(rows[logical].key) ?: -1 else -1
            if (replacement in displayRows.indices) {
                autoScrolling = true
                try {
                    scroll.scrollToItem(replacement + if (olderPageVisible) 1 else 0, anchorOffset.coerceAtLeast(0))
                    anchorKey = displayRows[replacement].key
                    anchorRowKey = displayRows[replacement].row.key
                    restoreAnchor = false
                } finally { autoScrolling = false }
            }
        }
    }
    var previousViewportHeight by remember { mutableIntStateOf(0) }
    var previousOlderPage by remember { mutableStateOf(false) }
    var previousMeasuredCount by remember { mutableIntStateOf(-1) }
    var previousTailSize by remember { mutableIntStateOf(-1) }
    LaunchedEffect(scroll, thread, contextLoading) {
        if (contextLoading) return@LaunchedEffect
        var pendingFollow = followTail
        var previousFollowing = followTail
        // One collector owns automatic follow. Read one actual layout snapshot
        // and confirm both the newest row's identity and its geometry.
        snapshotFlow {
            val info = scroll.layoutInfo
            val index = TimelineViewportPolicy.latestIndex(currentGroupCount, hasOlderPage)
            val tailSize = info.visibleItemsInfo.lastOrNull {
                it.index == index && it.key == currentTailKey
            }?.size ?: -1
            TimelineRenderTarget(currentGroupCount, currentLogicalCount, currentTail, hasOlderPage,
                info.viewportSize.height, info.totalItemsCount, scroll.isScrollInProgress,
                followTail, tailSize, scroll.canScrollForward, autoScrolling)
        }.collect { (count, logicalCount, tail, older, viewportHeight, measuredCount, scrolling, following, tailSize, canForward, automatic) ->
                val resumedFollowing = following && !previousFollowing
                previousFollowing = following
                val viewportChanged = viewportHeight != previousViewportHeight || older != previousOlderPage ||
                    measuredCount != previousMeasuredCount || TimelineViewportPolicy.tailResized(previousTailSize, tailSize)
                previousMeasuredCount = measuredCount
                previousTailSize = tailSize
                previousViewportHeight = viewportHeight
                previousOlderPage = older
                val threadChanged = observedThread != thread
                val collapsed = logicalCount < lastKnownStepCount
                val change = TimelineViewportPolicy.change(lastKnownStepCount, lastKnownTail, logicalCount, tail)
                observedThread = thread
                lastKnownStepCount = logicalCount
                lastKnownTail = tail
                if (threadChanged) {
                    followTail = true
                    unreadSteps = 0
                }
                val target = TimelineViewportPolicy.latestIndex(count, older)
                if (!following || !followTail) {
                    pendingFollow = false
                    unreadSteps += change.newSteps
                } else {
                    // Preserve a request until the actual lazy layout has measured the
                    // new item count. Visibility changes caused by scrolling cannot
                    // create a fresh request and pull a reader away from history.
                    pendingFollow = pendingFollow || resumedFollowing || threadChanged || change.changed || viewportChanged || collapsed
                    if (pendingFollow && followTail && !automatic && !autoScrolling && !scrolling && !scroll.isScrollInProgress) {
                        // The next measured geometry, not a frame-clock tick or a
                        // cancelled scroll coroutine, acknowledges a follow request.
                        when (TimelineViewportPolicy.followAction(target, measuredCount, viewportHeight, tailSize, canForward)) {
                            TimelineViewportPolicy.FollowAction.Await -> Unit
                            TimelineViewportPolicy.FollowAction.RequestTarget -> {
                                // Compose owns this request at the next lazy remeasure.
                                // Keep pendingFollow until the requested item is measured.
                                scroll.requestScrollToItem(target)
                            }
                            TimelineViewportPolicy.FollowAction.AlignTail -> {
                                autoScrolling = true
                                try {
                                    kotlinx.coroutines.coroutineScope {
                                        launch { scroll.scrollToLatest(target, animate = false) }
                                    }
                                } finally { autoScrolling = false }
                            }
                            TimelineViewportPolicy.FollowAction.AtEnd -> {
                                pendingFollow = false
                                unreadSteps = 0
                            }
                        }
                    }
                }
            }
    }
    BoxWithConstraints(modifier.fillMaxWidth().clipToBounds()) {
        if (contextLoading || frame == null) {
            ConversationLoadingSkeleton(Modifier.fillMaxSize())
        } else if (items.isEmpty()) {
            val shortViewport = compactWorkArea || maxHeight < 345.dp
            Column(
                modifier = Modifier.fillMaxWidth().align(Alignment.Center)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp, vertical = if (shortViewport) 6.dp else 20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(if (shortViewport) 6.dp else 12.dp)
            ) {
                if (fallbackVersion != null) {
                    Text(if (busy) "正在生成此版本" else "此版本尚无完整回答", color = Ink.muted)
                    AnswerVersionSwitcher(fallbackVersion, if (canSwitchVersion) ({ target -> vm.chooseThread(target) }) else null, "empty-version")
                } else if (!compactWorkArea) {
                    if (!shortViewport) {
                        CodexStateArtwork(R.drawable.ic_empty_thread,
                            Modifier.size(width = 80.dp, height = 54.dp))
                    }
                    Text("今天想做什么？",
                        style = if (shortViewport) MaterialTheme.typography.titleLarge
                            else MaterialTheme.typography.headlineSmall,
                        color = Ink.parchment, textAlign = TextAlign.Center)
                    if (setupHint != null && !busy && !firstThreadStarting) {
                        ChatSetupGuide(setupHint, onNavigate = navigate)
                    } else if (!shortViewport) {
                        Text("提出问题，或交给 Codex 一项任务",
                            color = Ink.muted, style = MaterialTheme.typography.bodyMedium,
                            textAlign = TextAlign.Center)
                    }
                }
            }
        } else LazyColumn(state = scroll, modifier = Modifier.fillMaxSize().testTag("conversation-timeline"), contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (olderPageVisible) item(key = "timeline-older-pages") {
                CodexSecondaryButton(
                    onClick = { vm.loadEarlierTimeline() }, enabled = !loadingEarlier,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .testTag("timeline-load-older")
                ) {
                    Text(if (loadingEarlier) "正在加载…" else "加载更早记录")
                }
            }
            items(displayRows, key = { it.key }, contentType = { display ->
                when {
                    display.page != null -> "reply-page"
                    display.row.forceActivity || display.row.group.size > 1 -> "activity-group"
                    else -> display.row.group.singleOrNull()?.kind ?: "message"
                }
            }) { display ->
                val row = display.row
                val message = if (!display.lastPage) null else row.actionItem ?: row.group.singleOrNull()?.takeIf {
                    row.showActions && ProgressiveReplyProjection.answer(it)
                }
                val version = message?.let { item -> thread?.let { answerVersions.choice(it, item.turnId) } }
                val heading = headingTarget?.takeIf { it.rowKey == row.key &&
                    (display.page?.ownsHeading(it.heading) ?: true) }
                val openFile: ((String) -> Unit)? = remember(thread, connected, row.key, frame.remote, frame.workspace) {
                    if (thread != null && connected) { path: String ->
                        val epoch = vm.bridge.connectedSession.value
                        if (epoch != null && vm.activeThread.value == thread) {
                            val remote = frame.remote
                            if (remote != null) remoteDelivery = RemoteDeliveryRequest(thread, remote, path, epoch, vm.catalogWarmup.accountRevision.value)
                            else filePreview = ModelPreviewRequest("reply-file:" + row.key, thread, epoch,
                                vm.catalogWarmup.accountRevision.value, frame.workspace, path, null)
                        }
                    } else null
                }
                CompositionLocalProvider(LocalReplyHeadingNavigation provides heading?.let { entry ->
                    ReplyHeadingNavigation(entry.heading) { headingTarget = null }
                }, LocalReplyFileOpen provides openFile) {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val safety = row.group.singleOrNull()?.takeIf { it.kind == "safetyRecourse" }
                if (safety != null) NativeSafetyRecourseCard(vm, thread, safety,
                    projection?.byId("turn-error:" + safety.turnId))
                else TimelineActivityGroup(row.group, workspaceRoot = vm.workingDirectory,
                    onTurnAction = if (canChangeTurn) ({ item, action -> turnAction = item to action }) else null,
                    version = version, onVersion = if (canSwitchVersion) ({ target -> vm.chooseThread(target) }) else null,
                    showMessageActions = row.showActions, actionItem = row.actionItem,
                    forceActivity = row.forceActivity, note = row.note, liveProcess = row.liveProcess,
                    partialCopy = row.partialCopy, liveVisibleIds = row.liveVisibleIds,
                    replyPage = display.page, lastPage = display.lastPage, firstPage = display.pageIndex == 0)
                if (thread != null && display.lastPage) {
                    NativeReplyMetadata(vm, thread, row.group, canSwitchVersion)
                    val questions = remember(row.group) { row.group.flatMap(AsyncReplyContract::questions).distinctBy { it.id } }
                    questions.forEach { question ->
                        NativeAsyncReplyCard(vm, thread, question,
                            answered(question.id) || answered(question.messageId),
                            frame.running && frame.turnId == question.turnId,
                            connected && !contextLoading && !savingPermissions && !restarting && !steering && !queueBusy)
                    }
                    val resourceItems = remember(row.group) { row.group.filter { it.kind == "mcpToolCall" } }
                    resourceItems.forEach { item ->
                        NativeMcpResourceCard(vm, thread, item, connected && !contextLoading && !restarting)
                    }
                }
                }
                }
            }
            if (fallbackVersion != null) item(key = "answer-version-recovery") {
                Column { Text(if (busy) "正在生成此版本" else "此版本尚无完整回答", color = Ink.muted, style = MaterialTheme.typography.labelMedium)
                    AnswerVersionSwitcher(fallbackVersion, if (canSwitchVersion) ({ target -> vm.chooseThread(target) }) else null, "recovery") }
            }
        }
        if (!contextLoading && frame?.running == false && projection?.hasFormalReply == true) {
            CodexSecondaryButton(onClick = { outlineOpen = true }, modifier = Modifier.align(Alignment.TopEnd)
                .padding(4.dp).heightIn(min = 48.dp).testTag("reply-outline")) { Text("目录") }
        }
        if (!contextLoading && latestIndex >= 0 && (!followTail || unreadSteps > 0)) {
            Surface(
                modifier = Modifier.align(Alignment.BottomCenter)
                    .padding(bottom = 10.dp).heightIn(min = 48.dp)
                    .testTag("timeline-return-latest")
                    .clickable(enabled = !autoScrolling) {
                        if (autoScrolling) return@clickable
                        scope.launch {
                            followTail = true
                            restoreAnchor = false
                            userScrolling = false
                            autoScrolling = true
                            try {
                                // One intentional animated return; the collector
                                // acknowledges the latest measured tail or continues
                                // following if another streamed row arrived meanwhile.
                                scroll.scrollToLatest(latestIndex, animate = !reducedMotion)
                            } finally {
                                autoScrolling = false
                            }
                        }
                    },
                shape = RoundedCornerShape(99.dp),
                color = Ink.canvas,
                border = BorderStroke(1.dp, Ink.copper),
                shadowElevation = 1.dp
            ) {
                Text(if (unreadSteps > 0) "↓ ${unreadSteps} 条新步骤" else "返回最新进度",
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                    color = Ink.copper, style = MaterialTheme.typography.labelMedium)
            }
        }
    }
    if (outlineOpen) {
        val outline by loadCodexUiState<List<ReplyHeadingEntry>?>(null, rows, dispatcher = kotlinx.coroutines.Dispatchers.Default) { ReplyReadingNavigation.outline(rows) }
        CodexDialogFrame(onDismissRequest = { outlineOpen = false }, title = { Text("回答目录") },
            text = { LazyColumn(Modifier.heightIn(max = codexSheetContentLimit(.6f))) {
                if (outline == null) item { Text("正在整理目录") }
                else if (outline.orEmpty().isEmpty()) item { Text("当前回答没有标题") }
                items(outline.orEmpty()) { entry ->
                    CodexTextAction(onClick = {
                        outlineOpen = false; followTail = false
                        val index = projection?.headingIndex(entry.rowKey, entry.heading) ?: -1
                        if (index >= 0) scope.launch { scroll.scrollToItem(index + if (olderPageVisible) 1 else 0); headingTarget = entry }
                    }, modifier = Modifier.fillMaxWidth().padding(start = ((entry.level - 1).coerceIn(0, 3) * 8).dp)) {
                        Text(entry.title, Modifier.fillMaxWidth())
                    }
                }
            } }, confirmButton = { CodexTextAction(onClick = { outlineOpen = false }) { Text("关闭") } })
    }
    remoteDelivery?.let { request -> NativeRemoteDeliveryDialog(vm, request) { remoteDelivery = null } }
    filePreview?.let { preview -> ModelDocumentDialog(preview, java.io.File(vm.workingDirectory)) { filePreview = null } }
    turnAction?.let { (item, action) ->
        val clientId = items.firstOrNull { it.turnId == item.turnId && it.kind in setOf("user", "userMessage") }
            ?.metadata()?.optString("clientId")
        val baseline = remember(clientId, item.turnId) { vm.answerWorkspaces.hasBaseline(clientId) }
        CodexConfirmDialog(
            title = when (action) {
                MessageTurnAction.Fork -> "创建会话分支"
                MessageTurnAction.Retry -> "重新回答"
                MessageTurnAction.Revert -> "回退会话历史"
            },
            message = when (action) {
                MessageTurnAction.Fork -> "保留原会话，复制到此回合结束为止。"
                MessageTurnAction.Retry -> if (baseline) "在当前对话生成新回答，使用该回合执行前的文件快照。原回答和文件保留，可在消息下方切换版本。" else "该历史回合没有可核实的执行前文件快照。将复制当前文件到独立目录后重新执行，原回答和原文件保留。后续引导不自动重放。"
                MessageTurnAction.Revert -> "移除该回合及其之后的会话记录；已经修改的本机文件保持现状。"
            },
            confirmLabel = when (action) {
                MessageTurnAction.Fork -> "创建分支"
                MessageTurnAction.Retry -> "重新执行"
                MessageTurnAction.Revert -> "确认回退"
            },
            destructive = action == MessageTurnAction.Revert,
            onConfirm = {
                turnAction = null
                if (canChangeTurn && thread != null && vm.activeThread.value == thread) {
                    when (action) {
                        MessageTurnAction.Fork -> vm.conversationActions.fork(thread, item.turnId)
                        MessageTurnAction.Retry -> vm.conversationActions.retry(thread, item.turnId, allowCurrentFiles = !baseline)
                        MessageTurnAction.Revert -> vm.conversationActions.revert(thread, item.turnId)
                    }
                }
            },
            onDismiss = { turnAction = null })
    }
}

private data class TimelineRenderTarget(
    val count: Int, val logicalCount: Int, val tail: TimelineItem?, val older: Boolean, val viewportHeight: Int,
    val measuredCount: Int, val scrolling: Boolean, val following: Boolean, val tailSize: Int,
    val canScrollForward: Boolean, val automatic: Boolean
)

/** 末项可能是长流式消息，滚动到末项后还要让消息尾部可见。 */
private suspend fun LazyListState.scrollToLatest(index: Int, animate: Boolean) {
    if (index < 0) return
    // Streaming changes often extend the already visible last item. Avoid jumping to its start.
    if (layoutInfo.visibleItemsInfo.none { it.index == index }) {
        if (animate) animateScrollToItem(index) else scrollToItem(index)
    }
    val info = layoutInfo
    val last = info.visibleItemsInfo.lastOrNull { it.index == index } ?: return
    val remaining = (last.offset + last.size - info.viewportEndOffset +
        info.afterContentPadding).coerceAtLeast(0)
    if (remaining > 0 && canScrollForward) {
        if (animate) animateScrollBy(remaining.toFloat()) else scrollBy(remaining.toFloat())
    }
}

/** Step count and kind are stable across text deltas; keep the composer out of these updates. */
@Composable
internal fun ConversationExecutionNotice(vm: CodexViewModel, stopping: Boolean) {
    val turnId by vm.activeTurn.collectAsStateWithLifecycle()
    val progress by vm.timeline.collectProjection { items ->
        items.lastOrNull { it.turnId == turnId && it.status in setOf("inProgress", "running", "streaming", "in_progress") }?.kind
    }
    CodexNotice(
        if (stopping) "已请求停止任务，正在等待内核确认。"
        else progress?.let { "执行中 · " + PresentationPolicy.timelineKind(it) } ?: "任务进行中",
        NoticeTone.Info, Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
    )
}
