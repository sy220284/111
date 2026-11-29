package io.github.sy220284.codexandroid

import androidx.compose.runtime.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.text.TextLayoutResult

internal data class ReplyReadingPageScope(val viewport: ReplyContentReading,
    val rowKey: String, val pageIndex: Int)
internal val LocalReplyReadingPage = staticCompositionLocalOf<ReplyReadingPageScope?> { null }

/** Only composed reply blocks publish measured geometry. The viewport remains
 * the sole owner of scroll commands; this registry never scrolls by itself. */
internal class ReplyContentReading {
    data class Address(val row: String, val ordinal: Int)
    data class Anchor(val row: String, val token: ReplyContentAnchorPolicy.Token,
        val originalVisible: String, val relativeY: Float, val withinBlock: Float, val prepared: PreparedReplyBlock)
    data class Destination(val index: Int, val pageKey: String, val measurement: Float?,
        val receipt: Measurement?, val mapped: Anchor)
    internal data class Measurement(val owner: Node, val block: PreparedReplyBlock,
        val pageKey: String, val top: Float, val height: Int, val layout: TextLayoutResult?)
    private val measurements = mutableStateMapOf<Address, Measurement>()
    private var viewportTop by mutableFloatStateOf(0f)
    private var viewportHeight by mutableIntStateOf(0)

    fun viewportPosition(coordinates: LayoutCoordinates) {
        viewportTop = coordinates.localToRoot(Offset.Zero).y
        viewportHeight = coordinates.size.height
    }

    internal class Node(private val scope: ReplyReadingPageScope, index: Int,
        private val block: PreparedReplyBlock) {
        private val ordinal = scope.pageIndex * TimelineReplyPages.BLOCKS_PER_PAGE + index
        private val address = Address(scope.rowKey, ordinal)
        private var top: Float? = null
        private var height = 0
        private var layout: TextLayoutResult? = null
        private val pageKey = TimelineDisplayRow.keyFor(scope.rowKey, scope.pageIndex)

        fun position(coordinates: LayoutCoordinates) {
            top = coordinates.localToRoot(Offset.Zero).y
            height = coordinates.size.height
            publish()
        }
        fun textLayout(value: TextLayoutResult) { layout = value; publish() }
        private fun publish() {
            val y = top ?: return
            if (!y.isFinite()) return
            scope.viewport.measurements[address] = Measurement(this, block, pageKey, y, height, layout)
        }
        fun dispose() {
            if (scope.viewport.measurements[address]?.owner === this)
                scope.viewport.measurements.remove(address)
        }
    }

    private fun blockAt(presentation: TimelinePresentation, row: String, ordinal: Int): PreparedReplyBlock? {
        if (ordinal < 0) return null
        val page = presentation.displayRows.getOrNull(presentation.displayIndex(
            TimelineDisplayRow.keyFor(row, ordinal / TimelineReplyPages.BLOCKS_PER_PAGE))) ?: return null
        return page.page?.blocks?.getOrNull(ordinal % TimelineReplyPages.BLOCKS_PER_PAGE)
    }

    fun capture(pageKey: String?, presentation: TimelinePresentation?): Anchor? {
        if (pageKey == null || viewportHeight <= 0 || presentation == null) return null
        val page = presentation.displayRows.getOrNull(presentation.displayIndex(pageKey)) ?: return null
        val blocks = page.page?.blocks ?: return null
        val candidates = blocks.indices.mapNotNull { index ->
            val ordinal = page.pageIndex * TimelineReplyPages.BLOCKS_PER_PAGE + index
            val measured = measurements[Address(page.row.key, ordinal)]
            if (measured == null || measured.block != blocks[index] ||
                measured.top + measured.height <= viewportTop || measured.top >= viewportTop + viewportHeight) null
            else ordinal to measured
        }
        // Prefer the first fully visible block. For a large block spanning the
        // viewport, preserve its first visible text line, not the block top.
        val (ordinal, measured) = candidates.firstOrNull { it.second.top >= viewportTop }
            ?: candidates.firstOrNull() ?: return null
        val inside = (viewportTop - measured.top).coerceIn(0f, measured.height.toFloat())
        val layout = measured.layout
        val line = layout?.let { it.getLineForVerticalPosition(inside) }
        val offset = if (layout != null && line != null) layout.getLineStart(line) else 0
        val y = measured.top + if (layout != null && line != null) layout.getLineTop(line) else inside
        return Anchor(page.row.key,
            ReplyContentAnchorPolicy.Token(measured.block.block, ordinal, offset, line != null,
                blockAt(presentation, page.row.key, ordinal - 1)?.block, blockAt(presentation, page.row.key, ordinal + 1)?.block),
            layout?.layoutInput?.text?.text ?: ReplyContentAnchorPolicy.displayed(measured.block),
            y - viewportTop, inside, measured.block)
    }

    fun destination(anchor: Anchor, presentation: TimelinePresentation?): Destination? {
        if (presentation == null) return null
        val first = presentation.displayIndex(anchor.row)
        if (first < 0) return null
        val firstPage = presentation.displayRows[first].page ?: return null
        val blockLimit = TimelineReplyPages.BLOCKS_PER_PAGE
        // Find the last physical page by its indexed continuation key. The
        // stable-page path does not traverse accumulated reply content.
        val oldPageIndex = anchor.token.ordinal / blockLimit
        val oldBlockIndex = anchor.token.ordinal % blockLimit
        val oldPageKey = TimelineDisplayRow.keyFor(anchor.row, oldPageIndex)
        val oldIndex = presentation.displayIndex(oldPageKey)
        val oldBlock = presentation.displayRows.getOrNull(oldIndex)?.page?.blocks?.getOrNull(oldBlockIndex)
        val match = if (oldBlock === anchor.prepared ||
            (oldBlock != null && oldBlock.block == anchor.token.block &&
                blockAt(presentation, anchor.row, anchor.token.ordinal - 1)?.block == anchor.token.before &&
                blockAt(presentation, anchor.row, anchor.token.ordinal + 1)?.block == anchor.token.after)) {
            ReplyContentAnchorPolicy.Match(anchor.token.ordinal, anchor.token.character, anchor.token.line)
        } else {
            var last = first
            while (last + 1 < presentation.displayRows.size &&
                !presentation.displayRows[last].lastPage) last++
            val lastPage = presentation.displayRows[last].page ?: firstPage
            val count = (last - first) * blockLimit + lastPage.blocks.size
            ReplyContentAnchorPolicy.resolve(anchor.token, count, { ordinal ->
                presentation.displayRows[first + ordinal / blockLimit].page!!.blocks[ordinal % blockLimit]
            }, anchor.originalVisible) ?: return null
        }
        val index = first + match.ordinal / blockLimit
        val page = presentation.displayRows[index]
        val block = page.page?.blocks?.getOrNull(match.ordinal % blockLimit) ?: return null
        val measured = measurements[Address(anchor.row, match.ordinal)]
            ?.takeIf { it.block == block && it.pageKey == page.key }
        val y = measured?.let {
            val layout = it.layout
            val local = if (match.line && layout != null) {
                val offset = match.character.coerceIn(0, layout.layoutInput.text.length)
                layout.getLineTop(layout.getLineForOffset(offset))
            } else if (match.line) 0f else anchor.withinBlock.coerceIn(0f, it.height.toFloat())
            it.top + local - viewportTop - anchor.relativeY
        }
        val mapped = if (anchor.prepared === block && anchor.token.ordinal == match.ordinal &&
            anchor.token.character == match.character && anchor.token.line == match.line) anchor
        else anchor.copy(token = ReplyContentAnchorPolicy.Token(block.block, match.ordinal, match.character, match.line,
            blockAt(presentation, anchor.row, match.ordinal - 1)?.block, blockAt(presentation, anchor.row, match.ordinal + 1)?.block),
            originalVisible = ReplyContentAnchorPolicy.displayed(block), prepared = block)
        return Destination(index, page.key, y, measured, mapped)
    }
}
