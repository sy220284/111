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
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch

/** The viewport exposes the identity of its applied presentation without copying reply text. */
internal val TimelinePresentedTail = SemanticsPropertyKey<TimelineItem?>("TimelinePresentedTail")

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
    var mode by rememberSaveable { mutableStateOf(ReadingViewportPolicy.Mode.Following) }
    val followTail = mode.followsTail
    var executingScroll by remember { mutableStateOf(false) }
    var executingCommand by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var userScrolling by remember { mutableStateOf(false) }
    var dragging by remember { mutableStateOf(false) }
    var lastKnownStepCount by rememberSaveable { mutableIntStateOf(0) }
    var lastKnownTail by remember { mutableStateOf<TimelineItem?>(null) }
    var unreadSteps by rememberSaveable { mutableIntStateOf(0) }
    var observedThread by remember { mutableStateOf(thread) }
    var turnAction by remember(thread) { mutableStateOf<Pair<TimelineItem, MessageTurnAction>?>(null) }
    var outlineOpen by remember(thread) { mutableStateOf(false) }
    var headingRequest by remember(thread) { mutableStateOf<ReplyHeadingEntry?>(null) }
    var headingTarget by remember(thread) { mutableStateOf<ReplyHeadingEntry?>(null) }
    var composedTail by remember(thread) { mutableStateOf<TimelineTailReceipt?>(null) }
    var filePreview by remember(thread) { mutableStateOf<ModelPreviewRequest?>(null) }
    var remoteDelivery by remember(thread) { mutableStateOf<RemoteDeliveryRequest?>(null) }
    var anchorKey by rememberSaveable(thread) { mutableStateOf<String?>(null) }
    var anchorRowKey by rememberSaveable(thread) { mutableStateOf<String?>(null) }
    var anchorOffset by rememberSaveable(thread) { mutableIntStateOf(0) }
    var restoreAnchor by remember(thread) { mutableStateOf(!followTail && anchorKey != null) }
    val contentReading = remember(thread) { ReplyContentReading() }
    var pendingNestedClaim by remember(contentReading) { mutableStateOf<ReplyContentReading.Address?>(null) }
    var contentAnchor by rememberSaveable(thread, stateSaver = ReplyContentReading.anchorSaver) {
        mutableStateOf<ReplyContentReading.Anchor?>(null)
    }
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
    // On the first real list mount, schedule its next measurement at the
    // tail rather than measuring the history head and then jumping to the end.
    var initialTailRequested by remember(scroll, thread) { mutableStateOf(false) }
    SideEffect {
        if (contextLoading || items.isEmpty()) {
            initialTailRequested = false
        } else if (!initialTailRequested) {
            initialTailRequested = true
            val target = TimelineViewportPolicy.initialTailIndex(visibleGroups, olderPageVisible, mode.followsTail)
            if (target >= 0 && scroll.layoutInfo.totalItemsCount == 0)
                scroll.requestScrollToItem(target)
        }
    }

    val hasOlderPage by rememberUpdatedState(olderPageVisible)
    val currentGroupCount by rememberUpdatedState(visibleGroups)
    val expectedTail by rememberUpdatedState(if (recoveryCount > 0) TimelineTailReceipt("answer-version-recovery", null)
        else displayRows.lastOrNull()?.let { TimelineTailReceipt(it.key, it) })
    val currentTail by rememberUpdatedState(if (contextLoading) null else projection?.tail)
    val currentLogicalCount by rememberUpdatedState(logicalGroups)
    val currentPresentation by rememberUpdatedState(if (contextLoading) null else projection)
    val currentReducedMotion by rememberUpdatedState(reducedMotion)
    val readNested: (ReplyContentReading.Address, ReplyContentReading.NestedPosition, Boolean) -> Unit = remember(contentReading) {
        { address, position, claim ->
            // A genuine inner drag owns reading intent immediately, even if the
            // current text/table measurement has not been published yet.
            if (claim) {
                executingCommand?.cancel()
                mode = ReadingViewportPolicy.Mode.Reading
                userScrolling = false
                restoreAnchor = false
                anchorKey = TimelineDisplayRow.keyFor(address.row, address.ordinal / TimelineReplyPages.BLOCKS_PER_PAGE)
                anchorRowKey = address.row
                anchorOffset = 0
                headingRequest = null
                headingTarget = null
                pendingNestedClaim = address
                if (contentAnchor?.let { it.row == address.row && it.token.ordinal == address.ordinal && it.nested != null } != true)
                    contentAnchor = null
            }
            contentReading.captureNested(address, currentPresentation, position)?.let { captured ->
                val previous = contentAnchor?.takeIf { it.row == captured.row &&
                    it.token.ordinal == captured.token.ordinal && it.prepared === captured.prepared && it.nested != null }
                if (mode == ReadingViewportPolicy.Mode.Reading && (previous != null || pendingNestedClaim == address)) {
                    contentAnchor = if (previous == null) captured else captured.copy(
                        relativeY = previous.relativeY, withinBlock = previous.withinBlock,
                        viewportOriginY = previous.viewportOriginY)
                    pendingNestedClaim = null
                }
            }
            if (!claim && pendingNestedClaim == address) pendingNestedClaim = null
        }
    }
    val savedNested: (ReplyContentReading.Address, PreparedReplyBlock) -> ReplyContentReading.NestedPosition? = remember(contentReading) {
        { address, block -> contentAnchor?.takeIf { it.row == address.row && it.token.ordinal == address.ordinal &&
            it.prepared === block }?.nested }
    }

    // Touch input only changes intent. Native MutatorMutex cancels a competing
    // programmatic scroll; every programmatic position change below has one owner.
    LaunchedEffect(scroll, thread) {
        scroll.interactionSource.interactions.collect { interaction ->
            when (interaction) {
                is DragInteraction.Start -> {
                    dragging = true
                    userScrolling = true
                    mode = ReadingViewportPolicy.Mode.Reading
                    restoreAnchor = false
                    anchorKey = null
                    anchorRowKey = null
                    contentAnchor = null
                    pendingNestedClaim = null
                    headingRequest = null
                    headingTarget = null
                }
                is DragInteraction.Stop, is DragInteraction.Cancel -> dragging = false
                else -> Unit
            }
        }
    }

    LaunchedEffect(scroll, thread, contextLoading) {
        if (contextLoading) return@LaunchedEffect
        // A directory request cannot survive disposal without its actual heading.
        if (mode == ReadingViewportPolicy.Mode.Heading && headingRequest == null && headingTarget == null)
            mode = ReadingViewportPolicy.Mode.Reading
        var pendingFollow = mode.followsTail
        var previousMode = mode
        var previousHeight = 0
        var previousOlder = false
        var previousCount = -1
        var previousTailSize = -1
        var previousReceipt: TimelineTailReceipt? = null
        var lastReadingCorrection: ReplyContentReading.Measurement? = null
        // A child scroll can be cancelled by real touch without cancelling this
        // collector. All commands complete here before the next snapshot is read.
        suspend fun execute(block: suspend () -> Unit) {
            executingScroll = true
            try {
                kotlinx.coroutines.coroutineScope {
                    val command = launch(start = kotlinx.coroutines.CoroutineStart.LAZY) { block() }
                    executingCommand = command
                    command.start()
                    command.join()
                }
            } finally { executingCommand = null; executingScroll = false }
        }
        snapshotFlow {
            val info = scroll.layoutInfo
            val target = TimelineViewportPolicy.latestIndex(currentGroupCount, hasOlderPage)
            val expected = expectedTail
            val tailKey = expected?.key
            val tailSize = info.visibleItemsInfo.lastOrNull {
                it.index == target && it.key == tailKey
            }?.size ?: -1
            val presentation = currentPresentation
            val anchor = anchorKey
            val direct = if (mode == ReadingViewportPolicy.Mode.Reading && anchor != null)
                presentation?.displayIndex(anchor) ?: -1 else -1
            val replacement = if (mode == ReadingViewportPolicy.Mode.Reading && anchor != null &&
                direct < 0 && presentation != null && !dragging && !scroll.isScrollInProgress) {
                val logical = ReplyReadingNavigation.replacementIndex(presentation.rows, anchorRowKey ?: anchor)
                if (logical >= 0) presentation.displayIndex(presentation.rows[logical].key) else -1
            } else direct
            val heading = headingRequest
            // firstVisibleItemScrollOffset belongs to firstVisibleItemIndex, not a
            // preceding item visible only inside content padding.
            val firstKey = info.visibleItemsInfo.firstOrNull { it.index == scroll.firstVisibleItemIndex }?.key as? String
            val contentDestination = if (mode == ReadingViewportPolicy.Mode.Reading)
                contentAnchor?.let { contentReading.destination(it, presentation) } else null
            val contentCandidate = if (mode == ReadingViewportPolicy.Mode.Reading && contentAnchor == null &&
                !dragging && !scroll.isScrollInProgress) contentReading.capture(firstKey, presentation) else null
            TimelineRenderTarget(currentGroupCount, currentLogicalCount, currentTail, hasOlderPage,
                info.viewportSize.height, info.totalItemsCount, scroll.isScrollInProgress, mode,
                expected, tailSize, scroll.canScrollForward, composedTail,
                firstKey, scroll.firstVisibleItemScrollOffset,
                anchor, direct, replacement, restoreAnchor, heading,
                heading?.let { presentation?.headingIndex(it.rowKey, it.heading) } ?: -1,
                contentCandidate, contentDestination)
        }.collect { sample ->
            val resumed = sample.mode.followsTail && !previousMode.followsTail ||
                sample.mode == ReadingViewportPolicy.Mode.Returning && previousMode != sample.mode
            previousMode = sample.mode
            val changed = TimelineViewportPolicy.change(lastKnownStepCount, lastKnownTail,
                sample.logicalCount, sample.tail)
            val collapsed = sample.logicalCount < lastKnownStepCount
            val threadChanged = observedThread != thread
            observedThread = thread
            lastKnownStepCount = sample.logicalCount
            lastKnownTail = sample.tail
            val target = TimelineViewportPolicy.latestIndex(sample.count, sample.older)
            val geometryChanged = sample.viewportHeight != previousHeight || sample.older != previousOlder ||
                sample.measuredCount != previousCount || sample.expected != previousReceipt ||
                TimelineViewportPolicy.tailResized(previousTailSize, sample.tailSize)
            previousHeight = sample.viewportHeight
            previousOlder = sample.older
            previousCount = sample.measuredCount
            previousTailSize = sample.tailSize
            previousReceipt = sample.expected
            if (threadChanged) {
                mode = ReadingViewportPolicy.Mode.Following
                contentAnchor = null
                pendingNestedClaim = null
                unreadSteps = 0
                pendingFollow = true
            }
            // Ignore a queued observation of a scroll that has already ended.
            // Native accessibility/keyboard scrolling also takes reading ownership.
            if (sample.scrolling && scroll.isScrollInProgress && !executingScroll &&
                (mode == ReadingViewportPolicy.Mode.Following || mode == ReadingViewportPolicy.Mode.Reading)) {
                userScrolling = true
                mode = ReadingViewportPolicy.Mode.Reading
                restoreAnchor = false
                anchorKey = null
                anchorRowKey = null
                contentAnchor = null
                pendingNestedClaim = null
            }
            if (sample.mode != mode) {
                if (!mode.followsTail) unreadSteps += changed.newSteps
                return@collect
            }
            if (!mode.followsTail) {
                pendingFollow = false
                unreadSteps += changed.newSteps
            } else {
                pendingFollow = pendingFollow || resumed || changed.changed || collapsed || geometryChanged
            }
            if (dragging || scroll.isScrollInProgress) return@collect
            val measured = TimelineViewportPolicy.measuredTargetReady(target, sample.measuredCount, sample.viewportHeight)
            when (mode) {
                ReadingViewportPolicy.Mode.Reading -> {
                    if (userScrolling) {
                        userScrolling = false
                        if (ReadingViewportPolicy.resumesFollowing(true, measured && sample.tailSize >= 0, sample.canForward)) {
                            mode = ReadingViewportPolicy.Mode.Following
                            contentAnchor = null
                            pendingNestedClaim = null
                            unreadSteps = 0
                            return@collect
                        }
                    }
                    val destination = sample.contentDestination
                    if (contentAnchor != null && destination != null && measured) {
                        val index = destination.index + if (sample.older) 1 else 0
                        val visible = scroll.layoutInfo.visibleItemsInfo.any { it.index == index && it.key == destination.pageKey }
                        if (!visible) {
                            execute { scroll.scrollToItem(index) }
                        } else destination.measurement?.let { delta ->
                            if (kotlin.math.abs(delta) <= .5f ||
                                !(if (delta > 0) scroll.canScrollForward else scroll.canScrollBackward)) {
                                // After the actual destination is measured, transfer the anchor
                                // to its new content identity; future appends take the fast path.
                                contentAnchor = destination.mapped
                                lastReadingCorrection = null
                            } else if (destination.receipt !== lastReadingCorrection) {
                                lastReadingCorrection = destination.receipt
                                execute { scroll.scrollBy(delta) }
                            }
                        }
                        // A new layout cannot silently replace the user-owned anchor.
                        return@collect
                    }
                    if (contentAnchor != null && destination == null && measured) contentAnchor = null
                    if ((sample.restore || sample.anchor != null && sample.directAnchor < 0) &&
                        sample.replacementAnchor >= 0 && measured) {
                        val replacement = sample.replacementAnchor
                        val presentation = currentPresentation
                        val row = presentation?.displayRows?.getOrNull(replacement)
                        if (row != null) {
                            execute { scroll.scrollToItem(replacement + if (sample.older) 1 else 0,
                                anchorOffset.coerceAtLeast(0)) }
                            if (mode == ReadingViewportPolicy.Mode.Reading && !userScrolling) {
                                anchorKey = row.key
                                anchorRowKey = row.row.key
                                restoreAnchor = false
                            }
                        }
                    } else if (measured && sample.firstKey != null &&
                        sample.firstKey != "timeline-older-pages") {
                        val presentation = currentPresentation
                        val index = presentation?.displayIndex(sample.firstKey) ?: -1
                        // When a previous row was actually removed and no native
                        // identity remains, the visible row owns the new anchor.
                        if (presentation != null && index >= 0) {
                            anchorKey = sample.firstKey
                            anchorOffset = sample.firstOffset
                            anchorRowKey = presentation.displayRows[index].row.key
                            restoreAnchor = false
                            contentAnchor = sample.contentCandidate
                            lastReadingCorrection = null
                        }
                    }
                }
                ReadingViewportPolicy.Mode.Heading -> {
                    val heading = sample.heading
                    if (heading != null && sample.headingIndex >= 0 && measured) {
                        execute { scroll.scrollToItem(sample.headingIndex + if (sample.older) 1 else 0) }
                        if (mode == ReadingViewportPolicy.Mode.Heading && headingRequest == heading) {
                            headingRequest = null
                            headingTarget = heading
                        }
                    } else if (heading != null && sample.headingIndex < 0 && measured) {
                        headingRequest = null
                        mode = ReadingViewportPolicy.Mode.Reading
                    }
                }
                ReadingViewportPolicy.Mode.Following, ReadingViewportPolicy.Mode.Returning -> {
                    if (mode == ReadingViewportPolicy.Mode.Returning) pendingFollow = true
                    if (!pendingFollow) return@collect
                    when (TimelineViewportPolicy.followAction(target, sample.measuredCount,
                        sample.viewportHeight, sample.tailSize, sample.canForward)) {
                        ReadingViewportPolicy.FollowAction.Await -> Unit
                        ReadingViewportPolicy.FollowAction.RequestTarget, ReadingViewportPolicy.FollowAction.AlignTail -> {
                            val animate = mode == ReadingViewportPolicy.Mode.Returning && !currentReducedMotion
                            execute { scroll.scrollToLatest(target, animate) }
                            // Retain follow intent across all later layouts, even
                            // when a final reply replaces text during the movement.
                            if (mode == ReadingViewportPolicy.Mode.Returning)
                                mode = ReadingViewportPolicy.Mode.Following
                        }
                        ReadingViewportPolicy.FollowAction.AtEnd -> {
                            // Matching count/key alone can describe the previous
                            // streaming body. Confirm its actual composed revision.
                            if (sample.expected != null && sample.receipt == sample.expected) {
                                pendingFollow = false
                                unreadSteps = 0
                                mode = ReadingViewportPolicy.Mode.Following
                            }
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
        } else LazyColumn(state = scroll, modifier = Modifier.fillMaxSize().testTag("conversation-timeline")
            .onGloballyPositioned(contentReading::viewportPosition)
            .semantics { this[TimelinePresentedTail] = currentTail }, contentPadding = PaddingValues(16.dp),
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
                            if (remote != null) remoteDelivery = RemoteDeliveryRequest(thread, remote, path, epoch,
                                vm.catalogWarmup.accountRevision.value, vm.timelineEpoch)
                            else filePreview = ModelPreviewRequest("reply-file:" + row.key, thread, epoch,
                                vm.catalogWarmup.accountRevision.value, frame.workspace, path, null)
                        }
                    } else null
                }
                // Only the previous and current last row observe ownership
                // changes; historical rows never subscribe to the tail body.
                val ownsTail by remember(display.key) { derivedStateOf { expectedTail?.key == display.key } }
                if (ownsTail) {
                    val receipt = TimelineTailReceipt(display.key, display)
                    SideEffect { composedTail = receipt }
                }
                CompositionLocalProvider(LocalReplyHeadingNavigation provides heading?.let { entry ->
                    ReplyHeadingNavigation(entry.heading) {
                        if (headingTarget == entry) {
                            headingTarget = null
                            if (mode == ReadingViewportPolicy.Mode.Heading) mode = ReadingViewportPolicy.Mode.Reading
                        }
                    }
                }, LocalReplyFileOpen provides openFile,
                    LocalReplyReadingPage provides display.page?.let { ReplyReadingPageScope(contentReading, row.key, display.pageIndex, readNested, savedNested) }) {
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
                val receipt = TimelineTailReceipt("answer-version-recovery", null)
                SideEffect { composedTail = receipt }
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
                    .clickable(enabled = mode != ReadingViewportPolicy.Mode.Returning && !executingScroll,
                        role = androidx.compose.ui.semantics.Role.Button, onClickLabel = "返回最新进度") {
                        headingRequest = null
                        headingTarget = null
                        restoreAnchor = false
                        anchorKey = null
                        anchorRowKey = null
                        contentAnchor = null
                        pendingNestedClaim = null
                        userScrolling = false
                        mode = ReadingViewportPolicy.Mode.Returning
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
                        outlineOpen = false
                        restoreAnchor = false
                        anchorKey = null
                        anchorRowKey = null
                        contentAnchor = null
                        pendingNestedClaim = null
                        userScrolling = false
                        headingTarget = null
                        headingRequest = entry
                        mode = ReadingViewportPolicy.Mode.Heading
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

private data class TimelineTailReceipt(val key: String, val row: TimelineDisplayRow?)

private data class TimelineRenderTarget(
    val count: Int, val logicalCount: Int, val tail: TimelineItem?, val older: Boolean, val viewportHeight: Int,
    val measuredCount: Int, val scrolling: Boolean, val mode: ReadingViewportPolicy.Mode,
    val expected: TimelineTailReceipt?, val tailSize: Int, val canForward: Boolean,
    val receipt: TimelineTailReceipt?, val firstKey: String?, val firstOffset: Int,
    val anchor: String?, val directAnchor: Int, val replacementAnchor: Int, val restore: Boolean,
    val heading: ReplyHeadingEntry?, val headingIndex: Int,
    val contentCandidate: ReplyContentReading.Anchor?, val contentDestination: ReplyContentReading.Destination?
)

/** Long jumps never animate through a large historical document. Near jumps
 * retain native animation, then align the final measured item's bottom. */
private suspend fun LazyListState.scrollToLatest(index: Int, animate: Boolean) {
    if (index < 0) return
    val before = layoutInfo.visibleItemsInfo
    if (before.none { it.index == index }) {
        val last = before.lastOrNull()?.index ?: -1
        if (animate && TimelineViewportPolicy.animateReturn(last, before.size, index))
            animateScrollToItem(index)
        else scrollToItem(index)
    }
    val info = layoutInfo
    val last = info.visibleItemsInfo.lastOrNull { it.index == index } ?: return
    val remaining = (last.offset + last.size - info.viewportEndOffset +
        info.afterContentPadding).coerceAtLeast(0)
    if (remaining > 0 && canScrollForward) {
        if (animate && remaining <= info.viewportSize.height) animateScrollBy(remaining.toFloat())
        else scrollBy(remaining.toFloat())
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
