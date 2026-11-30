package io.github.sy220284.codexandroid

import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test

class RemoteTransferPoolTest {
    private fun source(n: Int, bytes: ByteArray, owner: String = "connection-$n") =
        RemoteTransferCheckpoint.Source(owner, bytes.size.toLong(),
            RemoteTransferCheckpoint.hex(MessageDigest.getInstance("SHA-256").digest(bytes)),
            n.toString(16).padStart(64, '0'))

    @Test fun independentFileCheckpointsSurviveInterleavedReadsAndRecreation() {
        val dir = kotlin.io.path.createTempDirectory().toFile()
        try {
            val first = ByteArray(RemoteTransferCheckpoint.CHUNK_BYTES + 1) { (it % 251).toByte() }
            val second = byteArrayOf(4, 5, 6)
            val a = source(1, first)
            val b = source(2, second)
            val legacy = RemoteTransferCheckpoint(dir)
            val old = legacy.begin(a)
            legacy.append(old, 0, first.copyOfRange(0, RemoteTransferCheckpoint.CHUNK_BYTES))
            val pool = RemoteTransferPool(dir)
            val one = pool.begin(a.copy(owner = "new-connection"))
            assertEquals(RemoteTransferCheckpoint.CHUNK_BYTES.toLong(), one.entry.offset)
            val two = pool.begin(b)
            two.store.append(two.entry, 0, second)
            two.store.verify(two.entry)
            assertTrue(one.entry.file.exists())
            assertNotEquals(one.entry.file, two.entry.file)
            one.close()
            two.close()
            val recreated = RemoteTransferPool(dir)
            val resumed = recreated.begin(a.copy(owner = "restarted"))
            assertEquals(RemoteTransferCheckpoint.CHUNK_BYTES.toLong(), resumed.entry.offset)
            resumed.store.append(resumed.entry, resumed.entry.offset, first.takeLast(1).toByteArray())
            resumed.store.verify(resumed.entry)
            resumed.close()
            val saved = recreated.begin(b.copy(owner = "restarted"))
            assertEquals(b.size, saved.entry.offset)
            saved.store.verify(saved.entry)
            saved.close()
        } finally { dir.deleteRecursively() }
    }

    @Test fun reservationsNeverExpandTheSharedBudgetAndRetiredTicketCannotBeSaved() {
        val dir = kotlin.io.path.createTempDirectory().toFile()
        try {
            val pool = RemoteTransferPool(dir)
            val one = pool.begin(source(1, byteArrayOf(1)).copy(size = RemoteTransferPool.MAX_RESERVED_BYTES))
            one.close()
            val two = pool.begin(source(2, byteArrayOf(2)))
            assertFalse(one.entry.file.exists())
            assertTrue(runCatching { one.store.verify(one.entry) }.isFailure)
            two.store.append(two.entry, 0, byteArrayOf(2))
            two.store.verify(two.entry)
            two.close()
            val retained = (3..6).map { n ->
                val bytes = byteArrayOf(n.toByte())
                pool.begin(source(n, bytes)).also { ticket ->
                    ticket.store.append(ticket.entry, 0, bytes)
                    ticket.store.verify(ticket.entry)
                    ticket.close()
                }
            }
            // A slot's physical filename can be reused; only its current ticket
            // has authority to verify or save the newly stored bytes.
            val valid = (listOf(two) + retained).count { ticket ->
                runCatching { ticket.store.verify(ticket.entry) }.isSuccess
            }
            assertEquals(RemoteTransferPool.MAX_FILES, valid)
        } finally { dir.deleteRecursively() }
    }

    @Test fun volatileFilesNeverResumeAcrossNewProcessAndChangedSourceIsReset() {
        val dir = kotlin.io.path.createTempDirectory().toFile()
        try {
            val pool = RemoteTransferPool(dir)
            val old = source(1, byteArrayOf(1))
            val volatile = old.copy(resumeKey = null)
            val item = pool.begin(volatile)
            item.store.append(item.entry, 0, byteArrayOf(1))
            item.close()
            val recovered = RemoteTransferPool(dir).begin(volatile)
            assertEquals(0L, recovered.entry.offset)
            assertNotEquals(item.entry.file, recovered.entry.file)
            recovered.close()
            val secondPool = RemoteTransferPool(dir)
            val first = secondPool.begin(old)
            first.store.append(first.entry, 0, byteArrayOf(1))
            first.close()
            val changed = secondPool.begin(source(1, byteArrayOf(9)))
            assertEquals(0L, changed.entry.offset)
            assertTrue(runCatching { first.store.verify(first.entry) }.isFailure)
        } finally { dir.deleteRecursively() }
    }

    @Test fun activeDeliverySurvivesCapacityPressureAndReleaseCannotRevokeNewTicket() {
        val dir = kotlin.io.path.createTempDirectory().toFile()
        try {
            val pool = RemoteTransferPool(dir)
            val a = source(1, byteArrayOf(1)).copy(size = RemoteTransferPool.MAX_RESERVED_BYTES - 1)
            val active = pool.begin(a)
            val cached = pool.begin(source(2, byteArrayOf(2)))
            cached.store.append(cached.entry, 0, byteArrayOf(2))
            cached.close()
            assertTrue(runCatching { pool.begin(a) }.isFailure)
            assertTrue(runCatching { pool.begin(source(3, byteArrayOf(3, 4))) }.isFailure)
            active.requireActive()
            assertTrue(active.entry.file.exists())
            cached.store.verify(cached.entry)
            active.close()
            val again = pool.begin(a)
            active.close()
            again.requireActive()
            assertTrue(runCatching { active.requireActive() }.isFailure)
            again.close()
        } finally { dir.deleteRecursively() }
    }

    @Test fun closedTicketRetainsCapacityUntilSavingActuallyFinishes() {
        val dir = kotlin.io.path.createTempDirectory().toFile()
        try {
            val pool = RemoteTransferPool(dir)
            val ticket = pool.begin(source(1, byteArrayOf(1)).copy(size = RemoteTransferPool.MAX_RESERVED_BYTES))
            val save = ticket.acquireSave()
            assertTrue(runCatching { ticket.acquireSave() }.isFailure)
            ticket.close()
            assertTrue(runCatching { ticket.requireActive() }.isFailure)
            assertTrue(runCatching { pool.begin(source(2, byteArrayOf(2))) }.isFailure)
            assertTrue(ticket.entry.file.exists())
            save.close()
            val next = pool.begin(source(2, byteArrayOf(2)))
            save.close()
            ticket.close()
            next.requireActive()
            next.close()
        } finally { dir.deleteRecursively() }
    }

    @Test fun allActiveSlotsAreProtectedUntilExplicitRelease() {
        val dir = kotlin.io.path.createTempDirectory().toFile()
        try {
            val pool = RemoteTransferPool(dir)
            val active = (1..RemoteTransferPool.MAX_FILES).map { n ->
                val bytes = byteArrayOf(n.toByte())
                pool.begin(source(n, bytes)).also {
                    it.store.append(it.entry, 0, bytes)
                    it.store.verify(it.entry)
                }
            }
            assertTrue(runCatching { pool.begin(source(5, byteArrayOf(5))) }.isFailure)
            active.forEach { it.requireActive(); it.store.verify(it.entry) }
            active.first().close()
            val next = pool.begin(source(5, byteArrayOf(5)))
            assertTrue(runCatching { active.first().requireActive() }.isFailure)
            active.drop(1).forEach { it.requireActive(); it.store.verify(it.entry); it.close() }
            next.close()
        } finally { dir.deleteRecursively() }
    }
}
