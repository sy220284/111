package io.github.sy220284.codexandroid

import org.junit.Assert.*
import org.junit.Test

class LocalCrashReporterTest {
    @Test fun navigationJournalIsBoundedAndDoesNotExposeUnregisteredValues() {
        repeat(24) { i ->
            LocalCrashReporter.recordNavigation("chat", i % 2 == 0, false, null)
        }
        LocalCrashReporter.recordNavigation("private-route-token", true, true, "private-sheet-token")
        val snapshot = LocalCrashReporter.navigationSnapshot()
        assertEquals(16, snapshot.size)
        assertTrue(snapshot.last().contains("route=unknown"))
        assertTrue(snapshot.last().contains("drawerMoving=true"))
        assertFalse(snapshot.joinToString().contains("private-"))
        val report = LocalCrashReporter.format(IllegalArgumentException("private-exception"), 1795330000000L, snapshot)
        assertTrue(report.contains("Navigation:"))
        assertTrue(report.contains("route=chat"))
        assertFalse(report.contains("private-"))
    }

    @Test fun journalDoesNotRecordPotentiallySensitiveExceptionMessage() {
        val throwable = IllegalStateException("token=secret-user-data-abc123")
        val report = LocalCrashReporter.format(throwable, 1795330000000L)
        assertTrue(report.contains("IllegalStateException"))
        assertFalse(report.contains("secret-user-data-abc123"))
    }
}
