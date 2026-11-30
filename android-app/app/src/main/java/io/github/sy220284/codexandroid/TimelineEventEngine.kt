package io.github.sy220284.codexandroid

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.update

/**
 * Per-thread ordered workers prepare immutable timeline snapshots on Default.
 * Commit stays on Main, checking the original core session, timeline ownership
 * and snapshot identity. Selected and offscreen tasks use the same engine.
 */
internal class TurnCompletionCommit(
    val turnId: String,
    val accepts: (List<TimelineItem>) -> Boolean,
    val committed: () -> Unit
)

internal object TimelineEventEngine {
    suspend fun applyEvent(vm: CodexViewModel, event: CoreNotification, completion: TurnCompletionCommit? = null): Boolean {
        val thread = event.params.getString("threadId")
        val account = event.accountRevision ?: vm.catalogWarmup.accountRevision.value
        fun current() = vm.bridge.isCurrentEvent(event.wire) &&
            vm.catalogWarmup.accountRevision.value == account
        fun canFinish(state: ActiveConversationContext, accepted: TurnCompletionCommit?) = accepted != null &&
            state.threadId == thread && (state.turnId.isNullOrBlank() || state.turnId == accepted.turnId)
        fun visible() = vm.activeThread.value == thread && vm.hydratingThread != thread &&
            vm.conversationState.value.source?.matches(vm.bridge.connectedSession.value, account) == true
        while (current()) {
            val selected = visible()
            val before = if (selected) vm.timeline.value else vm.liveTimelines.snapshot(thread)
            val epoch = vm.timelineEpoch
            val next = try {
                withContext(Dispatchers.Default) {
                    TimelineEventReducer.reduce(event.method, event.params, before.orEmpty(), event.mergedDelta)
                }
            } catch (failure: InvalidNativeSummaryIndex) {
                if (current())
                    vm.errors.value = vm.errors.value + ("protocol" to (failure.message ?: "摘要分段协议错误"))
                // Keep consuming events. A completed item supplies the authoritative full summary.
                return false
            }
            if (!current()) return false
            if (selected != visible()) continue
            if (selected) {
                if (vm.timelineEpoch != epoch || vm.timeline.value !== before) continue
                // No suspension between ownership validation and publication.
                val accepted = completion?.takeIf { it.accepts(before.orEmpty()) }
                vm.conversationState.update { state ->
                    if (canFinish(state, accepted)) state.copy(timeline = next, running = false, turnId = null)
                    else if (next !== before) state.copy(timeline = next) else state
                }
                accepted?.committed?.invoke()
                return true
            }
            if (vm.liveTimelines.publish(thread, before, next, vm.threadExecutions.value.keys)) {
                // Hydration will merge the event into the selected history. Its header
                // may still belong to this turn, but a newer turn must remain running.
                val accepted = completion?.takeIf { it.accepts(before.orEmpty()) }
                vm.conversationState.update { state ->
                    if (canFinish(state, accepted)) state.copy(running = false, turnId = null) else state
                }
                accepted?.committed?.invoke()
                return false
            }
        }
        return false
    }
}
