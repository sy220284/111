package io.github.sy220284.codexandroid

import org.junit.Assert.*
import org.junit.Test

class TimelinePresentationEngineTest {
    @Test fun pristineNewConversationIsDisplayableButAnonymousContentIsRejected() = kotlinx.coroutines.runBlocking {
        val owner = TimelinePresentationOwner()
        val identity = TimelinePresentationIdentity(account = 4, session = 7, thread = null, epoch = 1)
        val pristine = ActiveConversationContext("/workspace")
        val empty = owner.prepare(identity, pristine, false)
        assertTrue(empty.rows.isEmpty())
        assertSame(empty, owner.prepared(identity, pristine, false))

        val anonymousContent = pristine.copy(timeline = IndexedTimeline.from(listOf(
            TimelineItem("foreign", "agentMessage", "不得显示"))))
        assertNull(owner.prepared(identity, anonymousContent, false))
        assertTrue(runCatching { owner.prepare(identity, anonymousContent, false) }.isFailure)
    }

    @Test fun ownedContentRemainsReadableOfflineButCannotCrossAccountOrNewCore() {
        val frame = ActiveConversationContext("/work", threadId = "t",
            timeline = listOf(TimelineItem("reply", "agentMessage", "已收到")),
            source = ConversationSourceIdentity(7, 4))
        assertTrue(frame.displayOwnedBy(7, 4))
        assertTrue(frame.displayOwnedBy(null, 4))
        assertFalse(frame.displayOwnedBy(8, 4))
        assertFalse(frame.displayOwnedBy(null, 5))
        assertFalse(frame.copy(source = null).displayOwnedBy(null, 4))
        assertTrue(ActiveConversationContext("/work", source = ConversationSourceIdentity(7, 4))
            .displayOwnedBy(8, 5))
    }

    @Test fun pageReentryReusesCompletedProjectionAndIdentityChangeInvalidates() = kotlinx.coroutines.runBlocking {
        val owner = TimelinePresentationOwner()
        val frame = ActiveConversationContext("/workspace", threadId = "thread",
            source = ConversationSourceIdentity(2, 1),
            timeline = IndexedTimeline.from(listOf(TimelineItem("a", "agentMessage", "内容", "completed", turnId = "turn"))))
        val id = TimelinePresentationIdentity(1, 2, "thread", 3)
        assertNull(owner.prepared(id, frame, false))
        val first = owner.prepare(id, frame, false)
        assertSame(first, owner.prepared(id, frame, false))
        val again = owner.prepare(id, frame, false)
        assertSame(first, again)
        assertNull(owner.prepared(id, frame, true))
        assertNull(owner.prepared(id.copy(account = 2), frame, false))
        assertNull(owner.prepared(id.copy(session = 4), frame, false))
        assertNull(owner.prepared(id.copy(epoch = 5), frame, false))
        assertNull(owner.prepared(id.copy(thread = "other"), frame, false))
        assertNull(owner.prepared(id, frame.copy(source = ConversationSourceIdentity(2, 9)), false))
        assertNull(owner.prepared(id, frame.copy(source = ConversationSourceIdentity(8, 1)), false))
        val revised = frame.copy(timeline = IndexedTimeline.from(listOf(
            TimelineItem("a", "agentMessage", "离开页面后的新内容", "completed", turnId = "turn"))))
        assertNull(owner.prepared(id, revised, false))
        val next = owner.prepare(id, revised, false)
        assertSame(next, owner.prepared(id, revised, false))
        assertNull(owner.prepared(id, frame, false))
        assertEquals("离开页面后的新内容", next.tail!!.text)
        owner.invalidate()
        assertNull(owner.prepared(id, revised, false))
        val fresh = owner.prepare(id, frame, false)
        assertNotSame(first.active, fresh.active)
        val other = owner.prepare(id.copy(account = 2),
            frame.copy(source = ConversationSourceIdentity(2, 2)), false)
        assertNotSame(fresh.active, other.active)
        assertNull(owner.prepared(id, frame, false))
    }

    @Test fun metadataOnlyUpdatesRetainBothPreparedPartitions() {
        val timeline = IndexedTimeline.from(listOf(
            TimelineItem("history", "agentMessage", "历史", "completed", turnId = "previous"),
            TimelineItem("tail", "agentMessage", "运行", "inProgress", turnId = "current")))
        val first = ActiveConversationContext(workspace = "/tmp", threadId = "t",
            turnId = "current", running = true, timeline = timeline)
        val engine = TimelinePresentationEngine()
        val a = engine.project(first, false)
        val b = engine.project(first.copy(diff = "changed", modelProvider = "other"), false)
        assertSame(a.history, b.history)
        assertSame(a.active, b.active)
        assertEquals("changed", b.frame.diff)
        val updated = timeline.put(timeline.byId("tail")!!.copy(text = "运行更新"))
        val c = engine.project(first.copy(timeline = updated), false)
        assertSame(b.history, c.history)
        assertNotSame(b.active, c.active)
        assertEquals("运行更新", c.tail!!.text)
    }

    @Test fun activityBudgetPreservesAllRowsAndRunningSteps() {
        val items = (0 until 120).map { i -> TimelineItem("step-$i", "commandExecution", "step",
            if (i == 2 || i == 70) "running" else "completed", turnId = "turn") }
        val rows = ProgressiveReplyProjection.rows(TimelineEventReducer.groups(items), true, "turn", false)
        assertEquals(items.map { it.id }, rows.flatMap { it.group }.map { it.id })
        assertTrue(rows.all { it.group.size <= 12 })
        val visible = rows.flatMap { it.liveVisibleIds.orEmpty() }.toSet()
        assertEquals(setOf("step-2", "step-70", "step-115", "step-116", "step-117", "step-118", "step-119"), visible)
    }

    @Test fun offscreenPublicationRejectsReplacedSnapshot() {
        val timeline = ConversationLiveTimeline()
        val before = timeline.snapshot("a")
        val first = listOf(TimelineItem("id", "agentMessage", "one"))
        assertTrue(timeline.publish("a", before, first, setOf("a")))
        assertFalse(timeline.publish("a", before, emptyList(), setOf("a")))
        assertSame(first, timeline.snapshot("a"))
    }

    @Test fun incrementalActivityIndexMatchesCompleteRecordsAfterUpdates() {
        val random = kotlin.random.Random(116)
        val items = (0 until 5000).map { i ->
            TimelineItem("step-$i", "commandExecution", "", if (i % 127 == 0) "running" else "completed", turnId = "turn")
        }.toMutableList()
        var grouping = TimelineGrouping.from(items)
        repeat(300) { n ->
            val pos = random.nextInt(items.size)
            val item = items[pos].copy(text = "delta-$n", status = if (random.nextInt(5) == 0) "running" else "completed")
            items[pos] = item
            grouping = grouping.replace(pos, item)
            val expected = (items.filter(TimelineActivityPolicy::running) +
                items.filterNot(TimelineActivityPolicy::running).takeLast(5)).map { it.id }.toSet()
            val actual = TimelineActivityVisibility.byGroup(grouping.groups).values.flatMap { it.values }.flatten().toSet()
            assertEquals(expected, actual)
            assertEquals(items, grouping.groups.flatten())
        }
        val indexed = ProgressiveReplyProjection.rows(grouping.groups, true, "turn", false)
        val plain = ProgressiveReplyProjection.rows(grouping.groups.map { it.toList() }, true, "turn", false)
        assertEquals(plain, indexed)
        assertEquals(items, indexed.flatMap { it.group })
        assertTrue(indexed.all { it.group.size <= TimelineActivityPolicy.GROUP_PAGE_SIZE })
    }

    @Test fun turnBoundaryTracksAppendAndHistoryIdentity() {
        val a = TimelineItem("a", "commandExecution", "", "running", turnId = "t")
        val b = TimelineItem("b", "agentMessage", "", "streaming", turnId = "t")
        val first = TimelineGrouping.from(listOf(a))
        val second = first.append(b)
        assertEquals(0, second.lastTurnStart)
        assertTrue(first.sameIdentityPrefix(second, 1))
        val third = second.append(b.copy(id = "c", turnId = "next"))
        assertEquals(2, third.lastTurnStart)
        val fourth = third.append(b.copy(id = "d", turnId = ""))
        assertEquals(3, fourth.lastTurnStart)
    }
}
