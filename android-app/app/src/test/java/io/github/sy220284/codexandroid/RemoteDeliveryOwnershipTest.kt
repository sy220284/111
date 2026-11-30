package io.github.sy220284.codexandroid

import org.junit.Assert.*
import org.junit.Test

class RemoteDeliveryOwnershipTest {
    @Test fun originalAdmissionCannotBeRecreatedByReturningToSameThread() {
        val binding = RemoteExecutionBinding("work", "wss://example.org/exec", "/work")
        val admitted = RemoteDeliveryRequest("thread-a", binding, "README.md", 7, 4, 10)
        assertTrue(admitted.matches("thread-a", 7, 4, 10))
        assertFalse(admitted.matches("thread-b", 7, 4, 11))
        assertFalse(admitted.matches("thread-a", 7, 4, 12))
        assertFalse(admitted.matches("thread-a", 8, 4, 10))
        assertFalse(admitted.matches("thread-a", 7, 5, 10))
    }
}
