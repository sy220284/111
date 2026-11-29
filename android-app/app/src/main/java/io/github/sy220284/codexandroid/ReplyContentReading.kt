package io.github.sy220284.codexandroid

import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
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
        val relativeY: Float, val withinBlock: Float)
    data class Destination(val index: Int, val pageKey: String, val measurement: Float?,
        val receipt: Measurement?, val mapped: Anchor)
    internal data class Measurement(val owner: Node, val block: PreparedReplyBlock,
        val pageKey: String, val top: Float, val height: Int, val layout: TextLayoutResult?)
    companion object {
        val anchorSaver = listSaver<Anchor?, Any>(
            save = { a -> if (a == null) emptyList() else listOf(a.row, a.token.kind, a.token.fingerprint, a.token.ordinal,
                a.token.character, a.token.line, a.token.before, a.token.after,
                a.token.previous != null, a.token.previous ?: 0,
                a.token.next != null, a.token.next ?: 0, a.relativeY, a.withinBlock) },
            restore = { v -> if (v.isEmpty()) null else Anchor(v[0] as String, ReplyContentAnchorPolicy.Token(v[1] as String,
                v[2] as Int, v[3] as Int, v[4] as Int, v[5] as Boolean, v[6] as String, v[7] as String,
                (v[9] as Int).takeIf { v[8] as Boolean }, (v[11] as Int).takeIf { v[10] as Boolean }),
                v[12] as Float, v[13] as Float) }
        )
    }
    private data class BlockRange(val first: Int, val count: Int, val presentation: TimelinePresentation) {
        fun at(ordinal: Int): PreparedReplyBlock = presentation.displayRows[
            first + ordinal / TimelineReplyPages.BLOCKS_PER_PAGE].page!!.blocks[
            ordinal % TimelineReplyPages.BLOCKS_PER_PAGE]
    }
    private fun range(row: String, presentation: TimelinePresentation): BlockRange? {
        val first = presentation.displayIndex(row)
        if (first < 0 || presentation.displayRows[first].page == null) return null
        var low = 0
        var high = presentation.displayRows.size - first
        while (low + 1 < high) {
            val mid = low + (high - low) / 2
            if (presentation.displayIndex(TimelineDisplayRow.keyFor(row, mid)) >= 0) low = mid else high = mid
        }
        val last = presentation.displayRows[first + low].page ?: return null
        return BlockRange(first, low * TimelineReplyPages.BLOCKS_PER_PAGE + last.blocks.size, presentation)
    }
    private var cachedPresentation: TimelinePresentation? = null
    private var cachedToken: Anchor? = null
    private var cachedMatch: ReplyContentAnchorPolicy.Match? = null
    private var cachedRange: BlockRange? = null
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
        val range = range(page.row.key, presentation) ?: return null
        return Anchor(page.row.key, ReplyContentAnchorPolicy.token(range.count, range::at,
            ordinal, offset, line != null, layout?.layoutInput?.text?.text
                ?: ReplyContentAnchorPolicy.displayed(measured.block)), y - viewportTop, inside)
    }

    fun destination(anchor: Anchor, presentation: TimelinePresentation?): Destination? {
        if (presentation == null) return null
        if (cachedPresentation !== presentation || cachedToken != anchor) {
            cachedPresentation = presentation
            cachedToken = anchor
            cachedRange = range(anchor.row, presentation)
            cachedMatch = cachedRange?.let { ReplyContentAnchorPolicy.resolve(anchor.token, it.count, it::at) }
        }
        val range = cachedRange ?: return null
        val match = cachedMatch ?: return null
        val index = range.first + match.ordinal / TimelineReplyPages.BLOCKS_PER_PAGE
        val page = presentation.displayRows[index]
        val block = range.at(match.ordinal)
        val measured = measurements[Address(anchor.row, match.ordinal)]
            ?.takeIf { it.block == block && it.pageKey == page.key }
        val y = measured?.let {
            val layout = it.layout
            val local = if (match.line && layout != null) {
                val offset = match.character.coerceIn(0, layout.layoutInput.text.length)
                layout.getLineTop(layout.getLineForOffset(offset))
            } else anchor.withinBlock.coerceIn(0f, it.height.toFloat())
            it.top + local - viewportTop - anchor.relativeY
        }
        val updated = ReplyContentAnchorPolicy.token(range.count, range::at, match.ordinal,
            match.character, match.line)
        val mapped = if (updated == anchor.token) anchor else anchor.copy(token = updated)
        return Destination(index, page.key, y, measured, mapped)
    }
}
