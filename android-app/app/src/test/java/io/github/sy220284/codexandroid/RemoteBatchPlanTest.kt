package io.github.sy220284.codexandroid

import org.junit.Assert.*
import org.junit.Test

class RemoteBatchPlanTest {
    @Test fun selectsBoundedDistinctSafeFiles() {
        val binding = RemoteExecutionBinding("work", "wss://example.org/exec", "/home/work")
        assertEquals(listOf("a.txt", "folder/b.txt"),
            RemoteBatchPlan.paths(binding, listOf("a.txt", "folder/b.txt")).map { it.relative })
        for (bad in listOf(emptyList(), listOf("../escape"), listOf("x", "/home/work/x"),
            listOf("a/x", "b/X"), List(RemoteBatchPlan.MAX_FILES + 1) { "file$it" })) {
            assertTrue(runCatching { RemoteBatchPlan.paths(binding, bad) }.isFailure)
        }
    }
}
