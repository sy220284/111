package io.github.sy220284.codexandroid

import org.junit.Assert.*
import org.junit.Test

class TimelineViewportLayoutPolicyTest {
    @Test fun sameTailGrowthAtBottomNeedsNoPixelDeltaScroll() {
        // Reverse layout maintains the bottom edge for the same row, even as
        // the streamed text changes height. Reading away from the bottom is
        // independently covered by the actual touch/anchor instrumented test.
        val old = TimelineItem("tail", "agentMessage", "第一段", "inProgress")
        val grown = old.copy(text = "第一段第二段")
        val shrunk = grown.copy(text = "第一段")
        assertTrue(TimelineViewportPolicy.change(37, old, 37, grown).changed)
        assertTrue(TimelineViewportPolicy.change(37, grown, 37, shrunk).changed)
        assertFalse(TimelineViewportPolicy.change(37, grown, 37, grown).changed)
        for (item in listOf(old, grown, shrunk)) {
            assertEquals(TimelineViewportPolicy.FollowAction.AtEnd,
                TimelineViewportPolicy.followAction(37, 37, 800, item.id, item.id, false))
        }
        assertEquals(TimelineViewportPolicy.FollowAction.RequestTarget,
            TimelineViewportPolicy.followAction(37, 37, 800, "tail", null, true))
        assertEquals(TimelineViewportPolicy.FollowAction.RequestTarget,
            TimelineViewportPolicy.followAction(37, 37, 800, "tail", "history", true))
    }

    @Test fun targetMustMatchActualMeasuredListAndNewestRowIdentity() {
        val expected = TimelineViewportPolicy.measuredCount(36, true)
        assertEquals(37, expected)
        assertEquals(TimelineViewportPolicy.FollowAction.Await,
            TimelineViewportPolicy.followAction(expected, 0, 800, "tail", null, true))
        assertEquals(TimelineViewportPolicy.FollowAction.Await,
            TimelineViewportPolicy.followAction(expected, 36, 800, "tail", "tail", false))
        assertEquals(TimelineViewportPolicy.FollowAction.Await,
            TimelineViewportPolicy.followAction(expected, 37, 0, "tail", "tail", false))
        assertEquals(TimelineViewportPolicy.FollowAction.AtEnd,
            TimelineViewportPolicy.followAction(expected, 37, 800, "tail", "tail", false))
        assertEquals(TimelineViewportPolicy.FollowAction.Await,
            TimelineViewportPolicy.followAction(0, 0, 800, null, null, false))
        // A same-sized replacement is not proof that the new tail is visible.
        assertEquals(TimelineViewportPolicy.FollowAction.RequestTarget,
            TimelineViewportPolicy.followAction(expected, 37, 800, "new-tail", "tail", false))
        assertEquals(TimelineViewportPolicy.FollowAction.AtEnd,
            TimelineViewportPolicy.followAction(expected, 37, 800, "new-tail", "new-tail", false))
    }
}
