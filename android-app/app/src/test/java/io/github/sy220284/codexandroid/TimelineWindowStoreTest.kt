package io.github.sy220284.codexandroid

import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class TimelineWindowStoreTest {
    @Test fun largeHistoryIsWindowedAndPagedWithoutLosingEntries() = runBlocking {
        val file = File.createTempFile("codex-timeline-", ".jsonl")
        try {
            val store = TimelineWindowStore(file)
            val all = (0 until 2060).map { TimelineItem("step-$it", "user", "记录 $it") }
            val newest = store.replace("thread-1", all)
            assertEquals(480, newest.size)
            assertEquals(1580, store.olderCount.value)
            var visible = newest
            while (store.olderCount.value > 0) visible = store.readEarlier("thread-1") + visible
            assertEquals(all, visible)
            store.clear()
            assertEquals(0, store.olderCount.value)
        } finally { file.delete() }
    }

    @Test fun compactionDoesNotDuplicatePreviouslyLoadedPages() = runBlocking {
        val file = File.createTempFile("codex-timeline-", ".jsonl")
        try {
            val store = TimelineWindowStore(file)
            val initial = (0 until 980).map { TimelineItem("id-$it", "event", "记录") }
            var window = store.replace("thread-1", initial)
            window = store.readEarlier("thread-1") + window
            window += (980 until 1280).map { TimelineItem("id-$it", "event", "新记录") }
            window = store.compact("thread-1", window)
            assertEquals(480, window.size)
            while (store.olderCount.value > 0) window = store.readEarlier("thread-1") + window
            assertEquals((0 until 1280).map { "id-$it" }, window.map { it.id })
        } finally { file.delete() }
    }
    @Test fun rejectedPageDoesNotAdvanceCursor() = runBlocking {
        val file = File.createTempFile("codex-timeline-page-", ".jsonl")
        try {
            val store = TimelineWindowStore(file)
            val records = (0 until 700).map { TimelineItem("id-$it", "user", "记录 $it") }
            store.replace("thread", records, 1)
            assertTrue(store.readEarlier("thread", 1) { false }.isEmpty())
            assertEquals(220, store.olderCount.value)
            assertEquals(records.subList(100, 220), store.readEarlier("thread", 1))
            assertEquals(100, store.olderCount.value)
        } finally { file.delete() }
    }

    @Test fun failedAppendDoesNotPublishPartialOffsetsAndRetryRecoversAllRecords() = runBlocking {
        val file = File.createTempFile("codex-timeline-fault-", ".jsonl")
        try {
            var remaining = Int.MAX_VALUE
            val store = TimelineWindowStore(file) { item ->
                if (--remaining == 0) throw java.io.IOException("injected encode failure")
                TimelineWindowStore.encodeItem(item)
            }
            val all = (0 until 1200).map { TimelineItem("id-$it", "user", "记录 $it") }
            val original = store.replace("thread", all.take(900), 1)
            val extended = original + all.drop(900)
            val before = store.olderCount.value
            remaining = 2
            try {
                store.compact("thread", extended, 1)
                fail("expected failure")
            } catch (_: java.io.IOException) { }
            assertEquals(before, store.olderCount.value)
            assertTrue(store.readEarlier("thread", 1) { page ->
                assertEquals(all.subList(before - 120, before), page)
                false
            }.isEmpty())
            remaining = Int.MAX_VALUE
            var restored = store.compact("thread", extended, 1)
            while (store.olderCount.value > 0) restored = store.readEarlier("thread", 1) + restored
            assertEquals(all, restored)
        } finally { file.delete() }
    }

    @Test fun failedReplacementPreservesPreviousGenerationAndBytes() = runBlocking {
        val file = File.createTempFile("codex-timeline-replace-", ".jsonl")
        try {
            var failEncode = false
            val store = TimelineWindowStore(file) { item ->
                if (failEncode) throw java.io.IOException("injected failure")
                TimelineWindowStore.encodeItem(item)
            }
            val all = (0 until 720).map { TimelineItem("old-$it", "user", "记录 $it") }
            store.replace("old", all, 1)
            failEncode = true
            try {
                store.replace("new", all, 2)
                fail("expected failure")
            } catch (_: java.io.IOException) { }
            assertEquals(240, store.olderCount.value)
            assertEquals(all.subList(120, 240), store.readEarlier("old", 1))
            assertTrue(store.readEarlier("new", 2).isEmpty())
        } finally { file.delete() }
    }

    @Test fun oldGenerationCannotReplaceOrClearNewHistory() = runBlocking {
        val file = File.createTempFile("codex-timeline-owner-", ".jsonl")
        try {
            val store = TimelineWindowStore(file)
            val records = (0 until 700).map { TimelineItem("new-$it", "user", "记录 $it") }
            val current = store.replace("new", records, 2)
            store.clear(1)
            store.replace("old", records, 1)
            assertTrue(store.readEarlier("old", 1).isEmpty())
            assertEquals(records.size - current.size, store.olderCount.value)
            assertTrue(store.readEarlier("new", 2).all { it.id.startsWith("new-") })
        } finally { file.delete() }
    }
}
