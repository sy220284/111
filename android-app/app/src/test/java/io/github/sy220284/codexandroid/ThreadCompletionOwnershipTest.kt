package io.github.sy220284.codexandroid

import org.junit.Assert.*
import org.junit.Test

class ThreadCompletionOwnershipTest {
    @Test fun lateTerminalCannotReleaseNewSubmission() {
        val old = ThreadExecution("old")
        val next = ThreadExecution("next")
        assertFalse(ThreadExecutionPolicy.ownsCompletion(old, next, "old", false))
        assertFalse(ThreadExecutionPolicy.ownsCompletion(null, next, "old", false))
        assertFalse(ThreadExecutionPolicy.ownsCompletion(old, null, "old", false))
        assertFalse(ThreadExecutionPolicy.ownsCompletion(next, next, "old", false))
        assertTrue(ThreadExecutionPolicy.ownsCompletion(next, next, "next", false))
    }

    @Test fun duplicateTerminalCannotReleaseUnidentifiedReservation() {
        val reserved = ThreadExecution()
        assertFalse(ThreadExecutionPolicy.ownsCompletion(reserved, reserved, "old", true))
        assertFalse(ThreadExecutionPolicy.ownsCompletion(null, null, "old", true))
        val started = reserved.copy(turnId = "new")
        assertTrue(ThreadExecutionPolicy.ownsCompletion(reserved, started, "new", false))
        assertFalse(ThreadExecutionPolicy.ownsCompletion(reserved, started, "old", false))
    }
}
