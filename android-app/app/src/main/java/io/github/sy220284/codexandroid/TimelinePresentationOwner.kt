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
    private class Entry(val identity: TimelinePresentationIdentity, val engine: TimelinePresentationEngine)
    private val writer = Mutex()
    private val monitor = Any()
    private var generation = 0L
    private var retained: Entry? = null

    fun invalidate() = synchronized(monitor) {
        generation++
        retained = null
    }

    suspend fun prepare(identity: TimelinePresentationIdentity, frame: ActiveConversationContext,
        earlier: Boolean): TimelinePresentation = writer.withLock {
        val (token, entry) = synchronized(monitor) {
            generation to (retained?.takeIf { it.identity == identity }
                ?: Entry(identity, TimelinePresentationEngine()))
        }
        val result = withContext(Dispatchers.Default) { entry.engine.project(frame, earlier) }
        synchronized(monitor) {
            if (generation == token) retained = entry
        }
        result
    }
}
