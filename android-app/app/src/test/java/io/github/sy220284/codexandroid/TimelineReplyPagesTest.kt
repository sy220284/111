package io.github.sy220284.codexandroid

import org.junit.Assert.*
import org.junit.Test

class TimelineReplyPagesTest {
    @Test fun streamedReplacementAndUnchangedCompletionKeepTheExactBody() {
        val engine = TimelineReplyPages()
        fun project(text: String, status: String): TimelineDisplayRows {
            val item = TimelineItem("motion-tail", "agentMessage", text, status, turnId = "motion-live")
            return engine.project(listOf(ProgressiveReplyProjection.Row(item.id, listOf(item))))
        }
        val live = project("流式阶段末尾", "inProgress")
        assertEquals("流式阶段末尾", live.single().page!!.blocks.single().block.text)
        repeat(10) { n -> project("流式阶段末尾 " + "新增内容 ".repeat(n + 1), "inProgress") }
        val final = project("流式最终成果", "completed")
        assertEquals("motion-tail", final.single().key)
        assertEquals("流式最终成果", final.single().page!!.blocks.single().block.text)
        assertEquals("paragraph", final.single().page!!.blocks.single().block.kind)
        assertTrue(final.single().lastPage)
        val document = ReplyDocumentEngine()
        val stable = document.prepare("正文\n\n", true)
        val completed = document.prepare("正文\n\n", false)
        assertFalse(completed.stable)
        assertSame(stable.blocks, completed.blocks)
        assertEquals(stable.prefix, completed.prefix)
        assertSame(stable.revision, completed.reusedFrom)
        val replaced = document.prepare("完全替换", false)
        assertNull(replaced.reusedFrom)
        assertEquals("完全替换", replaced.blocks.single().block.text)
    }

    @Test fun completedBlocksHaveStableLazyKeysAndOneActionOwner() {
        val engine = TimelineReplyPages()
        val prefix = (1..36).joinToString("") { "## 标题 $it\n\n正文 $it\n\n" }
        fun project(text: String, status: String): List<TimelineDisplayRow> {
            val item = TimelineItem("answer", "agentMessage", text, status, turnId = "turn", phase = "final_answer")
            return engine.project(listOf(ProgressiveReplyProjection.Row("answer", listOf(item))))
        }
        val live = project(prefix + "尾部", "streaming")
        val final = project(prefix + "尾部完成", "completed")
        assertTrue(live.size > 1)
        assertEquals("answer", live.first().key)
        assertEquals(live.map { it.key }, final.map { it.key })
        assertEquals(1, final.count { it.lastPage })
        assertEquals(36, final.sumOf { it.page?.headingCount ?: 0 })
        assertEquals(1, final.count { it.page?.ownsHeading(25) == true })
        assertSame(live.first().page!!.blocks.first(), final.first().page!!.blocks.first())
        for (index in 0 until live.lastIndex) assertSame(live[index].page, final[index].page)
        val replaced = project("## 新标题\n\n替换正文", "completed")
        assertEquals(1, replaced.size)
        assertNotSame(final.first().page, replaced.first().page)
        assertEquals(1, replaced.first().page!!.headingCount)
        assertEquals(prefix + "尾部完成", final.last().row.group.single().text)
    }

    @Test fun commentaryUsesTheSameIncrementalPagesWithoutChangingNativeContent() {
        val engine = TimelineReplyPages()
        val prefix = (1..40).joinToString("") { "## 过程 $it\n\n" + "字😀".repeat(1000) + "\n\n" }
        val original = TimelineItem("progress", "agentMessage", "", "inProgress",
            evidence = """{"id":"progress","type":"agentMessage","text":"","phase":"commentary"}""",
            turnId = "turn", phase = "commentary")
        fun project(item: TimelineItem, forceActivity: Boolean = false): TimelineDisplayRows =
            engine.project(listOf(ProgressiveReplyProjection.Row(item.id, listOf(item), forceActivity = forceActivity)))
        val firstItem = original.appendNative("text", prefix + "尾部", 0L, "inProgress")
        val first = project(firstItem)
        assertTrue(first.size > 8)
        assertEquals("progress", first.first().key)
        assertEquals(1, first.count { it.lastPage })
        assertTrue(first.all { it.page!!.blocks.size <= TimelineReplyPages.BLOCKS_PER_PAGE })
        val updatedItem = firstItem.appendNative("text", "更新", 0L, "inProgress")
        val updated = project(updatedItem)
        assertEquals(first.map { it.key }, updated.map { it.key })
        assertSame(first.first().page, updated.first().page)
        assertEquals(prefix + "尾部更新", updated.last().row.group.single().text)
        assertEquals("尾部更新", updated.last().page!!.blocks.last().block.text)
        val done = project(updatedItem.withStatus("completed"))
        assertEquals(updated.map { it.key }, done.map { it.key })
        assertSame(updated.first().page, done.first().page)
        assertEquals("paragraph", done.last().page!!.blocks.last().block.kind)
        assertEquals(prefix + "尾部更新", done.last().row.group.single().text)
        // Completed process groups preserve the existing collapse and display
        // policy; an independent commentary page cannot take over group actions.
        assertNull(project(updatedItem.withStatus("completed"), forceActivity = true).single().page)
    }

    @Test fun logicalIndexHandlesThousandsOfPagesWithoutPerPageMap() {
        val row = ProgressiveReplyProjection.Row("answer:含冒号", listOf(TimelineItem("answer", "agentMessage", "text")))
        val pages = List(10000) { i -> ReplyRenderPage(listOf(PreparedReplyBlock.tail("page-$i")), 0) }
        val list = TimelineDisplayRows(listOf(TimelineDisplayRows.Span(row, pages),
            TimelineDisplayRows.Span(row.copy(key = "next"), emptyList())))
        assertEquals(10001, list.size)
        for (i in list.indices) assertEquals(i, list.position(list[i].key))
        assertEquals(10000, list.position("next"))
        assertNull(list.position("reply-page:2:no:999"))
        assertTrue(list[9999].lastPage)
        assertFalse(list[9998].lastPage)
    }

    @Test fun codeSlicesPreserveSourceAndTokenCoverage() {
        val source = (0 until 150).joinToString("\n") { "val x$it = \"字😀\"" } + "\n" + "😀".repeat(4000)
        val tokens = ReplyCodeHighlight.prepare(source, "kt")
        val slices = ReplyCodeSlices.prepare(source, tokens)
        assertTrue(slices.size > 1)
        assertEquals(source, slices.joinToString("") { it.text })
        assertTrue(slices.all { it.text.length <= 3200 })
        assertTrue(slices.none { Character.isHighSurrogate(it.text.last()) || Character.isLowSurrogate(it.text.first()) })
        for (slice in slices) for (token in slice.tokens) assertTrue(token.end <= slice.text.length)
        assertEquals(tokens.sumOf { it.end - it.start }, slices.sumOf { s -> s.tokens.sumOf { it.end - it.start } })
    }

    @Test fun rawTailChunksPreserveTextAndUnicodePairs() {
        val text = "a".repeat(TimelineReplyPages.TEXT_CHUNK - 1) + "😀" + "字".repeat(10000)
        val chunks = TimelineReplyPages.textChunks(text)
        assertEquals(text, chunks.joinToString(""))
        assertTrue(chunks.all { it.length <= TimelineReplyPages.TEXT_CHUNK })
        assertTrue(chunks.none { Character.isHighSurrogate(it.last()) || Character.isLowSurrogate(it.first()) })
    }

    @Test fun longLiteralParagraphUsesSeveralLazyPages() {
        val text = "字".repeat(TimelineReplyPages.TEXT_CHUNK * 20)
        val pages = TimelineReplyPages.paginate(listOf(PreparedReplyBlock.prepare(MessageBlock("paragraph", text))))
        assertTrue(pages.size >= 3)
        assertEquals(text, pages.flatMap { it.blocks }.joinToString("") { it.block.text })
    }

    @Test fun rawTailPagesAreCreatedOnlyOnDemand() {
        var reads = 0
        val raw = object : AbstractList<PreparedReplyBlock>() {
            override val size = 80000
            override fun get(index: Int): PreparedReplyBlock {
                reads++
                return PreparedReplyBlock.tail("tail-$index")
            }
        }
        val head = PreparedReplyBlock.prepare(MessageBlock("heading", "title"))
        val pending = mutableListOf(head)
        val pages = ReplyTailPages(pending, raw, 5)
        pending.clear()
        assertEquals(10001, pages.size)
        assertEquals(0, reads)
        val first = pages.first()
        val last = pages.last()
        assertEquals(5, first.firstHeading)
        assertEquals(1, first.headingCount)
        assertSame(head, first.blocks.first())
        assertEquals(6, last.firstHeading)
        assertEquals("tail-79999", last.blocks.last().block.text)
        assertTrue(reads <= 16)
    }

    @Test fun lazyTailPagesMatchEagerPagination() {
        val random = kotlin.random.Random(111)
        repeat(300) {
            val pending = List(random.nextInt(8)) { i ->
                if (random.nextBoolean()) PreparedReplyBlock.prepare(MessageBlock("heading", "h$i"))
                else PreparedReplyBlock.tail("p$i")
            }
            val tail = List(random.nextInt(300)) { PreparedReplyBlock.tail("tail-$it") }
            val start = random.nextInt(100)
            var heading = start
            val expected = (pending + tail).chunked(8).map {
                ReplyRenderPage(it, heading).also { page -> heading += page.headingCount }
            }
            val lazy = ReplyTailPages(pending, tail, start)
            assertEquals(expected, lazy)
            assertEquals(lazy, expected)
            assertEquals(expected.hashCode(), lazy.hashCode())
            assertEquals(lazy, ReplyTailPages(pending, tail, start))
        }
    }

    @Test fun joinedListsRemainEqualAcrossDifferentPartitions() {
        val source = (0..100).toList()
        for (a in listOf(0, 1, 50, 101)) for (b in listOf(0, 1, 50, 101)) {
            val left = TimelineJoinedList(source.take(a), source.drop(a))
            val right = TimelineJoinedList(source.take(b), source.drop(b))
            assertEquals(left, right)
            assertEquals(source, left)
            assertEquals(left.hashCode(), right.hashCode())
        }
    }
}
