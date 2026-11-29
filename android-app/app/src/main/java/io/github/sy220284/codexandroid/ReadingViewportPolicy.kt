package io.github.sy220284.codexandroid

/** Shared reading intent and actual-layout decisions; surface adapters own their geometry. */
internal object ReadingViewportPolicy {
    enum class Mode(val followsTail: Boolean) {
        Following(true), Reading(false), Returning(true), Heading(false)
    }

    enum class FollowAction { Await, RequestTarget, AlignTail, AtEnd }

    fun canLocate(index: Int, measuredCount: Int, viewportHeight: Int): Boolean =
        index >= 0 && index < measuredCount && viewportHeight > 0

    fun followAction(ready: Boolean, tailVisible: Boolean, canScrollForward: Boolean): FollowAction = when {
        !ready -> FollowAction.Await
        !tailVisible -> FollowAction.RequestTarget
        canScrollForward -> FollowAction.AlignTail
        else -> FollowAction.AtEnd
    }

    /** Only an intentional user scroll to the measured end resumes passive following. */
    fun resumesFollowing(userScrolled: Boolean, ready: Boolean, canScrollForward: Boolean): Boolean =
        userScrolled && ready && !canScrollForward

    /** Keep the original physical reading point when surrounding UI changes.
     * A previously clipped line may keep its offset in the unchanged viewport. */
    fun anchorTarget(originalTop: Float, relativeY: Float, currentTop: Float, currentHeight: Int): Float {
        val minimum = currentTop + if (originalTop == currentTop) minOf(0f, relativeY) else 0f
        val maximum = currentTop + (currentHeight - 1).coerceAtLeast(0)
        return (originalTop + relativeY).coerceIn(minimum, maximum)
    }

    fun measuredScrollRange(viewportSize: Int, maxValue: Int): Boolean =
        viewportSize > 0 && maxValue != Int.MAX_VALUE
}
