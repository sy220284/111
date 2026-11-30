package io.github.sy220284.codexandroid

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

/** One bounded owner of independent file checkpoints. Call only under the
 * delivery service mutex. Slot zero retains the pre-pool on-disk format so an
 * existing authorized durable checkpoint is still recoverable after upgrade.
 * No file is reused without the original checkpoint's fresh source validation. */
internal class RemoteTransferPool(private val directory: File) {
    companion object {
        const val MAX_FILES = 4
        const val MAX_RESERVED_BYTES = RemoteTransferCheckpoint.MAX_BYTES
    }

    data class Ticket(val store: RemoteTransferCheckpoint, val entry: RemoteTransferCheckpoint.Entry)

    private class Slot(val store: RemoteTransferCheckpoint) {
        var touched = 0L
    }
    private val slots = List(MAX_FILES) { index ->
        Slot(RemoteTransferCheckpoint(if (index == 0) directory else File(directory, "slot-$index")))
    }

    fun begin(source: RemoteTransferCheckpoint.Source): Ticket {
        check(!Files.exists(directory.toPath(), NOFOLLOW_LINKS) ||
            Files.isDirectory(directory.toPath(), NOFOLLOW_LINKS)) { "远端暂存目录不安全" }
        val reservations = slots.associateWith { it.store.reservation() }.toMutableMap()
        fun touched(slot: Slot) = maxOf(slot.touched, reservations[slot]?.touched ?: 0L)
        val target = slots.firstOrNull { reservations[it]?.sameFile(source) == true }
            ?: slots.firstOrNull { reservations[it] == null }
            ?: slots.minByOrNull(::touched)!!
        // The existing 512 MiB storage budget is now shared by up to four files.
        // Under pressure retire oldest unrelated reservations before allocating.
        var reserved = slots.filter { it !== target }.sumOf { reservations[it]?.size ?: 0L }
        for (slot in slots.filter { it !== target && reservations[it] != null }.sortedBy(::touched)) {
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
        return Ticket(target.store, entry)
    }
}
