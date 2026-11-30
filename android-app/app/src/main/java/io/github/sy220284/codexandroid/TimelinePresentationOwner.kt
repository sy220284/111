package io.github.sy220284.codexandroid

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class TimelinePresentationIdentity(
    val account: Long, val session: Long?, val thread: String?, val epoch: Long
)

/** Owns exactly one selected conversation's incremental projection.
 * Leaving the page cancels its subscription, not the completed preparation.
 * Account/connection invalidation cannot be undone by a suspended worker.
 */
internal class TimelinePresentationOwner {
    private data class Entry(val identity: TimelinePresentationIdentity, val engine: TimelinePresentationEngine,
        val earlier: Boolean, val presentation: TimelinePresentation)
    private val writer = Mutex()
    private val monitor = Any()
    private var generation = 0L
    private var retained: Entry? = null

    fun invalidate() = synchronized(monitor) {
        generation++
        retained = null
    }

    /** Reentry may reuse only the exact authoritative frame and ownership.
     * Never display a stale result while an offscreen revision is pending. */
    fun prepared(identity: TimelinePresentationIdentity, frame: ActiveConversationContext,
        earlier: Boolean): TimelinePresentation? = synchronized(monitor) {
        if (frame.source?.matches(identity.session, identity.account) != true) return@synchronized null
        retained?.takeIf { it.identity == identity && it.earlier == earlier &&
            it.presentation.frame === frame }?.presentation
    }

    suspend fun prepare(identity: TimelinePresentationIdentity, frame: ActiveConversationContext,
        earlier: Boolean): TimelinePresentation = writer.withLock {
        check(frame.source?.matches(identity.session, identity.account) == true) {
            "会话快照不属于当前账号或连接"
        }
        prepared(identity, frame, earlier)?.let { return@withLock it }
        val (token, engine) = synchronized(monitor) {
            generation to (retained?.takeIf { it.identity == identity }?.engine
                ?: TimelinePresentationEngine())
        }
        val result = withContext(Dispatchers.Default) { engine.project(frame, earlier) }
        synchronized(monitor) {
            if (generation == token) retained = Entry(identity, engine, earlier, result)
        }
        result
    }
}
