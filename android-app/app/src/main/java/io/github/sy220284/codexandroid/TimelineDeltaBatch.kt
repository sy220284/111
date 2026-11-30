package io.github.sy220284.codexandroid

import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.produceIn
import org.json.JSONObject

/** The decoded notification keeps the wire envelope untouched. Batched text is
 * passed directly to the reducer, without reconstructing JSON. */
internal data class CoreNotification(
    val wire: JSONObject,
    val method: String = wire.optString("method"),
    val params: JSONObject = wire.optJSONObject("params") ?: JSONObject(),
    val mergedDelta: String? = null,
    val accountRevision: Long? = null
) {
    val delta: String get() = mergedDelta ?: params.optString("delta")
}

/** Adjacent native deltas are appended in bounded chunks before materializing a snapshot.
 * A different thread, turn, item, summary segment or lifecycle event ends the batch. */
internal class TimelineDeltaBatch(private val first: JSONObject) {
    private val method = first.optString("method")
    private val params = first.getJSONObject("params")
    private val text = StringBuilder(params.optString("delta"))
    private val key = identity(params)

    private fun identity(value: JSONObject) = listOf(value.optString("threadId"),
        value.optString("turnId"), value.optString("itemId"), value.optString("summaryIndex"))
    fun append(next: JSONObject): Boolean {
        val incoming = next.optJSONObject("params") ?: return false
        if (next.optLong(CORE_SESSION_FIELD, -1L) != first.optLong(CORE_SESSION_FIELD, -1L) ||
            next.optString("method") != method || identity(incoming) != key ||
            text.length + incoming.optString("delta").length > 65536) return false
        text.append(incoming.optString("delta"))
        return true
    }
    fun notification(): CoreNotification = CoreNotification(first, method, params, text.toString())
    companion object {
        private val methods = setOf("item/agentMessage/delta", "item/plan/delta",
            "item/reasoning/summaryTextDelta", "item/commandExecution/outputDelta", "item/fileChange/outputDelta")
        fun accepts(message: JSONObject): Boolean {
            val params = message.optJSONObject("params") ?: return false
            return message.optString("method") in methods &&
                params.optString("threadId").isNotBlank() && params.optString("turnId").isNotBlank() &&
                params.optString("itemId").isNotBlank() && params.opt("delta") is String
        }
    }
}

/** Only notifications with audited thread ownership enter a per-thread lane.
 * Unknown, global account/configuration and core-epoch events retain the global barrier. */
internal object NotificationLane {
    private val threadMethods = TimelineEventReducer.methods + setOf(
        "turn/started", "turn/diff/updated", "thread/status/changed",
        "thread/tokenUsage/updated", "thread/readState/changed",
        "thread/goal/updated", "thread/goal/cleared", "thread/queue/changed"
    )

    fun thread(notification: CoreNotification): String? =
        if (notification.method in threadMethods && !notification.params.isNull("threadId"))
            notification.params.optString("threadId").takeIf(String::isNotBlank)
        else null
}

/** Independent thread event lanes share bounded backpressure. Only global or
 * unclassified notifications and core-epoch transitions drain all lanes. */
@OptIn(FlowPreview::class)
internal suspend fun collectTimelineNotifications(events: Flow<JSONObject>,
    accountRevision: () -> Long? = { null },
    dispatch: suspend (CoreNotification) -> Unit) = coroutineScope {
    val channel = events.produceIn(this)
    val scheduler = ThreadEventScheduler<String>(this)
    var epoch: Long? = null
    var pending: JSONObject? = null
    while (true) {
        val first = pending ?: channel.receiveCatching().let { result ->
            if (result.isClosed) {
                result.exceptionOrNull()?.let { throw it }
                scheduler.drain()
                return@coroutineScope
            }
            result.getOrThrow()
        }
        pending = null
        val nextEpoch = first.optLong(CORE_SESSION_FIELD, -1L)
        if (epoch != nextEpoch) {
            scheduler.drain()
            epoch = nextEpoch
        }
        if (!TimelineDeltaBatch.accepts(first)) {
            val notification = CoreNotification(first)
            val thread = NotificationLane.thread(notification)
            if (thread == null) scheduler.barrier { dispatch(notification.copy(accountRevision = accountRevision())) }
            else {
                val admitted = notification.copy(accountRevision = accountRevision())
                scheduler.submit(thread) { dispatch(admitted) }
            }
            continue
        }
        val batch = TimelineDeltaBatch(first)
        // Drain queued events immediately; display cadence belongs to presentation.
        for (i in 0 until 63) {
            val next = channel.tryReceive().getOrNull() ?: break
            if (!TimelineDeltaBatch.accepts(next) || !batch.append(next)) { pending = next; break }
        }
        val notification = batch.notification().copy(accountRevision = accountRevision())
        scheduler.submit(notification.params.getString("threadId")) { dispatch(notification) }
    }
}
