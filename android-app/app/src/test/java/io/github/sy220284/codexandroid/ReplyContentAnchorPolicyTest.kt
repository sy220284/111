package io.github.sy220284.codexandroid

import org.junit.Assert.*
import org.junit.Test

class ReplyContentAnchorPolicyTest {
    private fun p(text: String) = PreparedReplyBlock.prepare(MessageBlock("paragraph", text))
    private fun token(values: List<PreparedReplyBlock>, index: Int, character: Int = 0) =
        ReplyContentAnchorPolicy.token(values.size, values::get, index, character, true)
    private fun locate(token: ReplyContentAnchorPolicy.Token, values: List<PreparedReplyBlock>) =
        ReplyContentAnchorPolicy.resolve(token, values.size, values::get)

    @Test fun insertionAndDeletionCrossPageBoundariesWithoutMovingTheReadingContent() {
        val blocks = (0..80).map { p("正文 $it") }
        val anchor = token(blocks, 40)
        val insertion = List(27) { p("前置新增 $it") }
        assertEquals(67, locate(anchor, insertion + blocks)?.ordinal)
        assertEquals(15, locate(anchor, blocks.drop(25))?.ordinal)
        assertEquals(40, locate(anchor, blocks + p("后续"))?.ordinal)
    }
    @Test fun rawTailBecomingParsedParagraphsKeepsTheVisibleLine() {
        val raw = "第一段\n\n正在阅读的句子\n\n下一段"
        val original = listOf(PreparedReplyBlock.tail(raw))
        val anchor = token(original, 0, raw.indexOf("正在"))
        val blocks = listOf(p("第一段"), p("正在阅读的句子"), p("下一段"))
        assertEquals(ReplyContentAnchorPolicy.Match(1, 0, true), locate(anchor, blocks))
    }
    @Test fun repeatedParagraphUsesNeighborIdentityInsteadOfOldPagePosition() {
        val old = listOf(p("甲"), p("重复内容"), p("乙"), p("丙"), p("重复内容"), p("丁"))
        val anchor = token(old, 4)
        val revised = listOf(p("甲"), p("重复内容"), p("乙"), p("额外"), p("重复内容"),
            p("丙"), p("重复内容"), p("丁"))
        assertEquals(6, locate(anchor, revised)?.ordinal)
    }
    @Test fun insertedTextInsideSameBlockPreservesCharacter() {
        val old = listOf(p("前文内容相当明确，正在阅读的关键句还有后续文字。"))
        val anchor = token(old, 0, 10)
        val added = "额外插入前文"
        assertEquals(10 + added.length, locate(anchor, listOf(p(added + old[0].block.text)))?.character)
    }
    @Test fun removedAnchorUsesItsSurvivingNeighborEvenAfterOtherPagesAreInserted() {
        val old = listOf(p("前一段"), p("将删除的段落"), p("后一段"))
        val revised = List(18) { p("新增 $it") } + listOf(old[0], old[2])
        assertEquals(18, locate(token(old, 1), revised)?.ordinal)
    }
    @Test fun deletedReadingContentUsesEitherSurvivingNeighborAtItsActualBoundary() {
        val old = listOf(p("前文保留"), p("原本正在阅读且已删除的内容"), p("后文保留"))
        val anchor = token(old, 1, 5)
        val inserted = List(24) { p("无关新增段落 $it") }
        assertEquals(ReplyContentAnchorPolicy.Match(24, old[0].block.text.length, true),
            locate(anchor, inserted + old[0]))
        assertEquals(ReplyContentAnchorPolicy.Match(24, 0, true),
            locate(anchor, inserted + old[2]))
    }
    @Test fun removedTextUsesNearestContentWithinTheSameReply() {
        val old = List(9) { p("已删除 $it") }
        val anchor = token(old, 8)
        assertEquals(2, locate(anchor, listOf(p("甲"), p("乙"), p("丙")))?.ordinal)
        assertNull(locate(anchor, emptyList()))
    }
}
