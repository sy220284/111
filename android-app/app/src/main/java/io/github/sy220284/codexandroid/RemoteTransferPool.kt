package io.github.sy220284.codexandroid

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

/** One bounded owner of independent file checkpoints. A live ticket pins its
 * slot from download admission through the user's save/dismiss lifecycle.
 * Slot zero retains the previously published durable checkpoint format. */
internal class RemoteTransferPool(private val directory: File) {
    companion object {
        const val MAX_FILES = 4
        const val MAX_RESERVED_BYTES = RemoteTransferCheckpoint.MAX_BYTES
    }

    class Ticket internal constructor(
        val store: RemoteTransferCheckpoint,
        val entry: RemoteTransferCheckpoint.Entry,
        private val pool: RemoteTransferPool
    ) : AutoCloseable {
        internal var closing = false
        internal var saving = false
        fun requireActive() = pool.requireActive(this)
        fun acquireSave(): AutoCloseable = pool.acquireSave(this)
        override fun close() = pool.release(this)
    }

    private class Slot(val store: RemoteTransferCheckpoint) {
        var touched = 0L
        var active: Ticket? = null
    }
    private val slots = List(MAX_FILES) { index ->
        Slot(RemoteTransferCheckpoint(if (index == 0) directory else File(directory, "slot-$index")))
    }

    @Synchronized
    private fun requireActive(ticket: Ticket) {
        check(!ticket.closing && slots.any { it.active === ticket }) { "文件交付已结束，请重新读取" }
    }

    @Synchronized
    private fun acquireSave(ticket: Ticket): AutoCloseable {
        requireActive(ticket)
        check(!ticket.saving) { "文件正在保存" }
        ticket.saving = true
        val released = java.util.concurrent.atomic.AtomicBoolean(false)
        return AutoCloseable {
            if (released.compareAndSet(false, true)) finishSave(ticket)
        }
    }

    @Synchronized
    private fun finishSave(ticket: Ticket) {
        ticket.saving = false
        if (ticket.closing) free(ticket)
    }

    @Synchronized
    private fun release(ticket: Ticket) {
        ticket.closing = true
        if (!ticket.saving) free(ticket)
    }

    private fun free(ticket: Ticket) {
        slots.firstOrNull { it.active === ticket }?.let {
            it.active = null
            it.touched = System.currentTimeMillis()
        }
    }

    @Synchronized
    fun begin(source: RemoteTransferCheckpoint.Source): Ticket {
        check(!Files.exists(directory.toPath(), NOFOLLOW_LINKS) ||
            Files.isDirectory(directory.toPath(), NOFOLLOW_LINKS)) { "远端暂存目录不安全" }
        // Active stores may be appending or verifying on another dispatcher.
        val reservations = slots.associateWith { slot ->
            val active = slot.active
            if (active != null) active.entry.source.let {
                RemoteTransferCheckpoint.Reservation(it.owner, it.resumeKey, it.size, slot.touched)
            } else slot.store.reservation()
        }.toMutableMap()
        fun touched(slot: Slot) = maxOf(slot.touched, reservations[slot]?.touched ?: 0L)
        check(slots.none { it.active != null && reservations[it]?.sameFile(source) == true }) {
            "同一文件正在交付，请先完成或关闭原交付"
        }
        val available = slots.filter { it.active == null }
        val target = available.firstOrNull { reservations[it]?.sameFile(source) == true }
            ?: available.firstOrNull { reservations[it] == null }
            ?: available.minByOrNull(::touched)
            ?: error("所有文件交付位置均在使用，请先完成或关闭原交付")
        // Check active reservations first: an impossible request must not
        // discard other resumable files while trying to make room.
        val activeBytes = slots.filter { it.active != null }.sumOf { reservations[it]?.size ?: 0L }
        check(activeBytes + source.size <= MAX_RESERVED_BYTES) { "暂存容量正被其他交付占用，请先完成或关闭原交付" }
        var reserved = slots.filter { it !== target }.sumOf { reservations[it]?.size ?: 0L }
        for (slot in available.filter { it !== target && reservations[it] != null }.sortedBy(::touched)) {
            if (reserved + source.size <= MAX_RESERVED_BYTES) break
            val size = requireNotNull(reservations[slot]).size
            slot.store.discard()
            reservations[slot] = null
            slot.touched = 0L
            reserved -= size
        }
        check(reserved + source.size <= MAX_RESERVED_BYTES) { "远端暂存容量不足" }
        val entry = target.store.begin(source)
        target.touched = System.currentTimeMillis()
        return Ticket(target.store, entry, this).also { target.active = it }
    }
}
