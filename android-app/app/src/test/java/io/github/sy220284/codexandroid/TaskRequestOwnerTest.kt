package io.github.sy220284.codexandroid

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test

class TaskRequestOwnerTest {
    @Test fun ownerCannotCrossConnectionOrAccount() {
        val owner = TaskRequestOwner(42L, 7L)
        assertTrue(owner.matches(42L, 7L))
        assertFalse(owner.matches(null, 7L))
        assertFalse(owner.matches(43L, 7L))
        assertFalse(owner.matches(42L, 8L))
    }

    @Test fun operationIdentityCannotMoveAcrossWorkspaceThreadProjectOrEnvironment() {
        val operation = TaskOperationIdentity(
            owner = TaskRequestOwner(42L, 7L),
            workspace = "/workspace/a",
            projectId = "project-a",
            threadId = "thread-a",
            environment = "remote-a|https://remote.example|/workspace/a",
            conversationEpoch = 9L
        )
        assertTrue(operation.matches(42L, 7L, 9L, "/workspace/a", "project-a", "thread-a",
            "remote-a|https://remote.example|/workspace/a"))
        assertFalse(operation.matches(42L, 7L, 10L, "/workspace/a", "project-a", "thread-a",
            "remote-a|https://remote.example|/workspace/a"))
        assertFalse(operation.matches(42L, 7L, 9L, "/workspace/b", "project-a", "thread-a",
            "remote-a|https://remote.example|/workspace/a"))
        assertFalse(operation.matches(42L, 7L, 9L, "/workspace/a", "project-b", "thread-a",
            "remote-a|https://remote.example|/workspace/a"))
        assertFalse(operation.matches(42L, 7L, 9L, "/workspace/a", "project-a", "thread-b",
            "remote-a|https://remote.example|/workspace/a"))
        assertFalse(operation.matches(42L, 7L, 9L, "/workspace/a", "project-a", "thread-a", null))
        assertFalse(operation.matches(42L, 8L, 9L, "/workspace/a", "project-a", "thread-a",
            "remote-a|https://remote.example|/workspace/a"))
    }

    @Test fun staleOwnerRejectsSendAndLateResponse() = runBlocking {
        val owner = TaskRequestOwner(42L, 7L)
        var account = 8L
        var sent = 0
        assertTrue(runCatching { owner.guarded({ owner.matches(42L, account) }) { ++sent } }.isFailure)
        assertEquals(0, sent)
        account = 7L
        val result = runCatching {
            owner.guarded({ owner.matches(42L, account) }) {
                sent++
                account = 8L
                "old response"
            }
        }
        assertTrue(result.isFailure)
        assertEquals(1, sent)
    }

    @Test fun retiredAccountCannotAcceptInFlightQueueOrSteerDraft() = runBlocking {
        for (method in listOf("thread/queue/add", "turn/steer")) {
            val owner = TaskRequestOwner(42L, 7L)
            var account = 7L
            var drafts = ThreadComposerDrafts.text(emptyMap(), "original", "待提交")
            drafts = ThreadComposerDrafts.text(drafts, "other", "其他草稿")
            val entered = CompletableDeferred<Unit>()
            val response = CompletableDeferred<Unit>()
            val requests = mutableListOf<String>()
            var settled = 0
            val operation = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching {
                    owner.guarded({ owner.matches(42L, account) }) {
                        requests += method
                        entered.complete(Unit)
                        response.await()
                    }
                    drafts = ThreadComposerDrafts.accepted(drafts, "original", "待提交", emptyList())
                    settled++
                }
            }
            entered.await()
            account = 8L
            // Same thread key, same text: a late acknowledgement must still
            // not clear the draft now held by another account.
            val before = drafts
            response.complete(Unit)
            assertTrue(operation.await().isFailure)
            assertEquals(listOf(method), requests)
            assertEquals(before, drafts)
            assertEquals(0, settled)
        }
    }

    @Test fun cancellationIsNotConvertedToSuccess() = runBlocking {
        val owner = TaskRequestOwner(42L, 7L)
        val result = runCatching {
            owner.guarded({ true }) { throw CancellationException("cancelled") }
        }
        assertTrue(result.exceptionOrNull() is CancellationException)
    }

    @Test fun mediaSummaryDoesNotMislabelAudioAndVideo() {
        assertEquals("媒体附件：图片 1 份、音频 1 份、视频 1 份",
            LocalMediaAttachmentPolicy.summary(listOf("a.jpg", "b.m4a", "c.mp4")))
    }
}
