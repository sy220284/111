package io.github.sy220284.codexandroid

import org.junit.Assert.*
import org.junit.Test

class ReadingViewportPolicyTest {
    @Test fun onlyMeasuredEndCompletesFollowing() {
        with(ReadingViewportPolicy) {
            assertFalse(measuredScrollRange(0, 100))
            assertFalse(measuredScrollRange(200, Int.MAX_VALUE))
            assertTrue(measuredScrollRange(200, 0))
            assertEquals(ReadingViewportPolicy.FollowAction.Await, followAction(false, true, false))
            assertEquals(ReadingViewportPolicy.FollowAction.RequestTarget, followAction(true, false, true))
            assertEquals(ReadingViewportPolicy.FollowAction.AlignTail, followAction(true, true, true))
            assertEquals(ReadingViewportPolicy.FollowAction.AtEnd, followAction(true, true, false))
            assertFalse(resumesFollowing(false, true, false))
            assertFalse(resumesFollowing(true, false, false))
            assertFalse(resumesFollowing(true, true, true))
            assertTrue(resumesFollowing(true, true, false))
        }
    }

    @Test fun explicitReaderLocationsWaitForActualItemLayout() {
        with(ReadingViewportPolicy) {
            assertFalse(canLocate(3, 3, 400))
            assertFalse(canLocate(3, 4, 0))
            assertFalse(canLocate(-1, 4, 400))
            assertTrue(canLocate(3, 4, 400))
        }
    }

    @Test fun readingPointSurvivesHeaderAndViewportChanges() {
        with(ReadingViewportPolicy) {
            assertEquals(170f, anchorTarget(100f, 70f, 40f, 500), 0f)
            assertEquals(170f, anchorTarget(100f, 70f, 130f, 500), 0f)
            assertEquals(190f, anchorTarget(100f, 70f, 190f, 500), 0f)
            assertEquals(149f, anchorTarget(100f, 70f, 100f, 50), 0f)
            assertEquals(95f, anchorTarget(100f, -5f, 100f, 500), 0f)
        }
    }

    @Test fun pageReadIdentityDoesNotExistWithoutOwnerAndConnection() {
        assertNull(ConversationReadScope.create(null, 1, 2))
        assertNull(ConversationReadScope.create("a", 1, null))
        assertEquals(ConversationReadScope("a", 1, 2), ConversationReadScope.create("a", 1, 2))
        assertNotEquals(ConversationReadScope.create("a", 1, 2), ConversationReadScope.create("a", 1, 3))
    }
}
