package io.github.sy220284.codexandroid

import org.junit.Assert.*
import org.junit.Test

class ReplyContentAnchorPolicyTest {
    private fun p(text: String) = PreparedReplyBlock.prepare(MessageBlock("paragraph", text))
    private fun locate(text: String, index: Int, values: List<PreparedReplyBlock>): ReplyContentAnchorPolicy.Match? =
        ReplyContentAnchorPolicy.resolve(ReplyContentAnchorPolicy.Token(MessageBlock("paragraph", text), index, 0, true),
            values.size, values::get, text)

    @Test fun insertionAndDeletionCrossPageBoundariesWithoutMovingTheReadingContent() {
        val blocks = (0..80).map { p("正文 $it") }
        val insertion = List(27) { p("前置新增 $it") }
        assertEquals(67, locate("正文 40", 40, insertion + blocks)?.ordinal)
        assertEquals(15, locate("正文 40", 40, blocks.drop(25))?.ordinal)
        assertEquals(40, locate("正文 40", 40, blocks + p("后续"))?.ordinal)
    }
    @Test fun rawTailBecomingParsedParagraphsKeepsTheVisibleLine() {
        val raw = "第一段\n\n正在阅读的句子\n\n下一段"
        val token = ReplyContentAnchorPolicy.Token(MessageBlock("stream-tail", raw), 0, raw.indexOf("正在"), true)
        val blocks = listOf(p("第一段"), p("正在阅读的句子"), p("下一段"))
        assertEquals(ReplyContentAnchorPolicy.Match(1, 0, true),
            ReplyContentAnchorPolicy.resolve(token, blocks.size, blocks::get, raw))
    }
    @Test fun repeatedParagraphUsesItsActualNeighborsAfterInsertion() {
        val original = listOf(p("开头"), p("重复"), p("阅读后文"))
        val token = ReplyContentAnchorPolicy.Token(original[1].block, 1, 0, true, original[0].block, original[2].block)
        val changed = listOf(p("插入"), p("重复"), p("无关")) + original
        assertEquals(4, ReplyContentAnchorPolicy.resolve(token, changed.size, changed::get, "重复")?.ordinal)
    }
    @Test fun removedTextUsesNearestContentWithinTheSameReply() {
        assertEquals(2, locate("已删除", 8, listOf(p("甲"), p("乙"), p("丙")))?.ordinal)
        assertNull(locate("已删除", 8, emptyList()))
    }
}
