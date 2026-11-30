package io.github.sy220284.codexandroid

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class LocalMutationAdmissionTest {
    @Test fun activeMutationCountCoversSuspendingWorkAndCancellation() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val job = async {
            AppDataTransfer.withLocalMutation {
                entered.complete(Unit)
                release.await()
            }
        }
        entered.await()
        try {
            assertEquals(1, AppDataTransfer.localMutations.value)
            AppDataTransfer.withLocalMutation { assertEquals(2, AppDataTransfer.localMutations.value) }
            assertEquals(1, AppDataTransfer.localMutations.value)
        } finally {
            job.cancelAndJoin()
        }
        assertEquals(0, AppDataTransfer.localMutations.value)
    }

    @Test fun workspaceWriteExcludesOtherMutationsAndReleasesOnCancellation() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val admit: (() -> Unit) -> Boolean = { action -> action(); true }
        val job = async {
            AppDataTransfer.withWorkspaceMutation(admit) {
                entered.complete(Unit)
                release.await()
            }
        }
        entered.await()
        try {
            assertTrue(AppDataTransfer.workspaceWriting.value)
            assertTrue(runCatching { AppDataTransfer.withLocalMutation { error("unexpected") } }.isFailure)
            assertTrue(runCatching { AppDataTransfer.withWorkspaceMutation(admit) { error("unexpected") } }.isFailure)
        } finally { job.cancelAndJoin() }
        assertFalse(AppDataTransfer.workspaceWriting.value)
        assertEquals("ok", AppDataTransfer.withLocalMutation { "ok" })
        assertTrue(runCatching { AppDataTransfer.withWorkspaceMutation({ false }) { error("unexpected") } }.isFailure)
        assertFalse(AppDataTransfer.workspaceWriting.value)
    }

    @Test fun busyTransferRejectsMutationAndDeferredDraftSaveResumes() = runBlocking {
        val previous = AppDataTransfer.state.value
        AppDataTransfer.state.value = DataTransferState(busy = true)
        try {
            var invoked = false
            assertTrue(runCatching { AppDataTransfer.withLocalMutation { invoked = true } }.isFailure)
            assertFalse("备份时不得进入本机写入", invoked)
            val persisted = CompletableDeferred<Unit>()
            val pending = async { AppDataTransfer.persistDrafts { persisted.complete(Unit) } }
            kotlinx.coroutines.yield()
            assertFalse(persisted.isCompleted)
            AppDataTransfer.state.value = previous
            pending.await()
            assertTrue(persisted.isCompleted)
            assertEquals(0, AppDataTransfer.localMutations.value)
        } finally {
            AppDataTransfer.state.value = previous
        }
    }
}
