package io.github.sy220284.codexandroid

import org.junit.Assert.*
import org.junit.Test

class TerminalExecutionConfirmationTest {
    @Test fun approvedCommandAndExecutionIdentityAreImmutable() {
        val original = TerminalExecutionConfirmation("pwd", true, false, "/project/a", "thread-a", 7L, 4L)
        assertTrue(original.matches("/project/a", "thread-a", 7L, 4L, false))
        assertFalse(original.matches("/project/b", "thread-a", 7L, 4L, false))
        assertFalse(original.matches("/project/a", "thread-b", 7L, 4L, false))
        assertFalse(original.matches("/project/a", "thread-a", 8L, 4L, false))
        assertFalse(original.matches("/project/a", "thread-a", 7L, 5L, false))
        assertFalse(original.matches("/project/a", "thread-a", 7L, 4L, true))
        assertFalse(original.risk.dangerous)
        assertTrue(original.tty)
        assertFalse(original.network)
        assertEquals(TaskRequestOwner(7L, 4L),
            original.executionOwner("/project/a", "thread-a", 7L, 4L, false))
        assertNull(original.executionOwner("/project/b", "thread-a", 7L, 4L, false))
        assertNull(original.executionOwner("/project/a", "thread-b", 7L, 4L, false))
        assertNull(original.executionOwner("/project/a", "thread-a", 8L, 4L, false))
        assertNull(original.executionOwner("/project/a", "thread-a", 7L, 5L, false))
        assertNull(original.executionOwner("/project/a", "thread-a", 7L, 4L, true))
    }

    @Test fun disconnectedPreviewDoesNotBecomeAuthorizationForAReconnectedCore() {
        val preview = TerminalExecutionConfirmation("pwd", false, false, "/project", null, null, 1L)
        assertTrue(preview.matches("/project", null, null, 1L, false))
        assertFalse(preview.matches("/project", null, 9L, 1L, false))
        assertNull(preview.executionOwner("/project", null, null, 1L, false))
        assertNull(preview.executionOwner("/project", null, 9L, 1L, false))
    }
}
