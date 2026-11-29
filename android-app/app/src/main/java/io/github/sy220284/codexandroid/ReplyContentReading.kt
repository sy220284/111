package io.github.sy220284.codexandroid

import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.text.TextLayoutResult
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

internal data class ReplyReadingPageScope(val viewport: ReplyContentReading,
    val rowKey: String, val pageIndex: Int,
    val readNested: (ReplyContentReading.Address, ReplyContentReading.NestedPosition, Boolean) -> Unit,
    val savedNested: (ReplyContentReading.Address, PreparedReplyBlock) -> ReplyContentReading.NestedPosition?)
internal val LocalReplyReadingPage = staticCompositionLocalOf<ReplyReadingPageScope?> { null }

/** The main viewport remains the sole owner of outer scroll commands.
 * Actual composed text/rows supply measurements; virtual code and table
 * viewports own their own scroll state and return one content-based position. */
internal class ReplyContentReading {
    data class Address(val row: String, val ordinal: Int)
    data class NestedPosition(val entry: ReplyContentAnchorPolicy.Token, val offset: Int, val sourceOffset: Int)
    data class Anchor(val row: String, val token: ReplyContentAnchorPolicy.Token,
        val relativeY: Float, val withinBlock: Float, val tableRow: Boolean = false,
        val nested: NestedPosition? = null, val prepared: PreparedReplyBlock? = null,
        val viewportOriginY: Float = 0f)
    data class Destination(val index: Int, val pageKey: String, val measurement: Float?,
        val receipt: Measurement?, val mapped: Anchor)
    internal data class RowPosition(val top: Float, val height: Int)
    internal data class Measurement(val owner: Node, val block: PreparedReplyBlock,
        val pageKey: String, val top: Float, val height: Int, val textTop: Float?,
        val layout: TextLayoutResult?, val rows: Map<Int, RowPosition>)
    companion object {
        private fun encode(t: ReplyContentAnchorPolicy.Token): List<Any> =
            listOf(t.kind, t.fingerprint, t.ordinal, t.character, t.line, t.before, t.after,
                t.previous != null, t.previous ?: 0, t.next != null, t.next ?: 0)
        private fun decode(v: List<Any>, i: Int) = ReplyContentAnchorPolicy.Token(v[i] as String,
            v[i + 1] as Int, v[i + 2] as Int, v[i + 3] as Int, v[i + 4] as Boolean,
            v[i + 5] as String, v[i + 6] as String, (v[i + 8] as Int).takeIf { v[i + 7] as Boolean },
            (v[i + 10] as Int).takeIf { v[i + 9] as Boolean })
        // Neither the prepared block nor the entire reply enters saved state.
        val anchorSaver = listSaver<Anchor?, Any>(
            save = { a -> if (a == null) emptyList() else
                listOf(a.row, a.relativeY, a.withinBlock, a.tableRow, a.nested != null) + encode(a.token) +
                    (a.nested?.let { listOf(it.offset, it.sourceOffset) + encode(it.entry) } ?: emptyList()) +
                    a.viewportOriginY },
            restore = { v -> if (v.isEmpty()) null else Anchor(v[0] as String, decode(v, 5),
                v[1] as Float, v[2] as Float, v[3] as Boolean,
                if (v[4] as Boolean) NestedPosition(decode(v, 18), v[16] as Int, v[17] as Int) else null,
                viewportOriginY = v.last() as Float) }
        )
    }
    private data class BlockRange(val first: Int, val pages: List<ReplyRenderPage>) {
        val count = (pages.size - 1) * TimelineReplyPages.BLOCKS_PER_PAGE + pages.last().blocks.size
        fun at(ordinal: Int): PreparedReplyBlock = pages[ordinal / TimelineReplyPages.BLOCKS_PER_PAGE]
            .blocks[ordinal % TimelineReplyPages.BLOCKS_PER_PAGE]
    }
    private fun range(row: String, presentation: TimelinePresentation): BlockRange? {
        val first = presentation.displayIndex(row)
        val pages = presentation.replyPages(row)?.takeIf { it.isNotEmpty() } ?: return null
        return if (first < 0) null else BlockRange(first, pages)
    }
    private data class Resolved(val range: BlockRange, val mapped: Anchor)
    private var cachedPresentation: TimelinePresentation? = null
    private var cachedToken: Anchor? = null
    private var cached: Resolved? = null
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
        private var container: LayoutCoordinates? = null
        private var textCoordinates: LayoutCoordinates? = null
        private var layout: TextLayoutResult? = null
        private val rows = linkedMapOf<Int, LayoutCoordinates>()
        private val pageKey = TimelineDisplayRow.keyFor(scope.rowKey, scope.pageIndex)

        fun position(coordinates: LayoutCoordinates) {
            container = coordinates
            publish()
        }
        fun textPosition(coordinates: LayoutCoordinates) {
            textCoordinates = coordinates
            publish()
        }
        fun textLayout(value: TextLayoutResult) { layout = value; publish() }
        fun rowPosition(index: Int, coordinates: LayoutCoordinates) {
            rows[index] = coordinates
            publish()
        }
        fun savedNested(): NestedPosition? = scope.savedNested(address, block)
        fun nestedReading(position: NestedPosition, claim: Boolean) = scope.readNested(address, position, claim)
        private fun publish() {
            val root = container?.takeIf { it.isAttached } ?: return
            val y = root.localToRoot(Offset.Zero).y
            if (!y.isFinite()) return
            // Read all attached coordinates from the same current layout.
            // Reusing an old absolute text/row origin after an outer scroll
            // would create a spurious corrective scroll.
            val textTop = textCoordinates?.takeIf { it.isAttached }?.localToRoot(Offset.Zero)?.y
            val rowPositions = rows.mapNotNull { (index, coordinates) ->
                if (!coordinates.isAttached) null else {
                    val top = coordinates.localToRoot(Offset.Zero).y
                    if (top.isFinite()) index to RowPosition(top, coordinates.size.height) else null
                }
            }.toMap()
            scope.viewport.measurements[address] = Measurement(this, block, pageKey, y, root.size.height,
                textTop?.takeIf { it.isFinite() }, layout, rowPositions)
        }
        fun dispose() {
            if (scope.viewport.measurements[address]?.owner === this)
                scope.viewport.measurements.remove(address)
        }
    }

    private fun visible(top: Float, height: Int): Boolean =
        top + height > viewportTop && top < viewportTop + viewportHeight

    private fun blockAnchor(row: String, range: BlockRange, ordinal: Int,
        measured: Measurement, nested: NestedPosition? = null): Anchor {
        val inside = (viewportTop - measured.top).coerceIn(0f, measured.height.toFloat())
        return Anchor(row, ReplyContentAnchorPolicy.token(range.count, range::at, ordinal,
            nested?.sourceOffset ?: 0, false), measured.top + inside - viewportTop, inside,
            nested = nested, prepared = measured.block, viewportOriginY = viewportTop)
    }
    fun captureNested(address: Address, presentation: TimelinePresentation?, nested: NestedPosition): Anchor? {
        val p = presentation ?: return null
        val range = range(address.row, p) ?: return null
        if (address.ordinal !in 0 until range.count) return null
        val measured = measurements[address]?.takeIf { it.block == range.at(address.ordinal) } ?: return null
        return blockAnchor(address.row, range, address.ordinal, measured, nested)
    }
    fun capture(pageKey: String?, presentation: TimelinePresentation?): Anchor? {
        if (pageKey == null || viewportHeight <= 0 || presentation == null) return null
        val page = presentation.displayRows.getOrNull(presentation.displayIndex(pageKey)) ?: return null
        val blocks = page.page?.blocks ?: return null
        val candidates = blocks.indices.mapNotNull { index ->
            val ordinal = page.pageIndex * TimelineReplyPages.BLOCKS_PER_PAGE + index
            val measured = measurements[Address(page.row.key, ordinal)]
            if (measured == null || measured.block != blocks[index] || !visible(measured.top, measured.height)) null
            else ordinal to measured
        }
        val (ordinal, measured) = candidates.firstOrNull { it.second.top >= viewportTop }
            ?: candidates.firstOrNull() ?: return null
        val range = range(page.row.key, presentation) ?: return null
        val row = page.row.key
        val block = measured.block
        val layout = measured.layout
        val textTop = measured.textTop
        // Text and its decorated container can have different origins (code
        // header, heading padding, quote). Wait for the actual text receipt.
        if (block.readingLineLayout && (layout == null || textTop == null)) return null
        if (layout != null && textTop != null && visible(textTop, layout.size.height)) {
            val inside = (viewportTop - textTop).coerceIn(0f, layout.size.height.toFloat())
            val line = layout.getLineForVerticalPosition(inside)
            val character = layout.getLineStart(line)
            val y = textTop + layout.getLineTop(line)
            return Anchor(row, ReplyContentAnchorPolicy.token(range.count, range::at, ordinal,
                character, true, layout.layoutInput.text.text), y - viewportTop, inside, prepared = block,
                viewportOriginY = viewportTop)
        }
        if (block.block.kind == "table" && block.block.rows.size <= 24) {
            if (measured.rows.size < block.block.rows.size) return null
            val rows = measured.rows.entries.filter { visible(it.value.top, it.value.height) }.sortedBy { it.key }
            val entry = rows.firstOrNull { it.value.top >= viewportTop } ?: rows.firstOrNull()
            if (entry != null) {
                val inside = (viewportTop - entry.value.top).coerceIn(0f, entry.value.height.toFloat())
                return Anchor(row, ReplyContentAnchorPolicy.token(range.count, range::at, ordinal,
                    block.readingTableOffsets[entry.key], false), entry.value.top + inside - viewportTop,
                    inside, tableRow = true, prepared = block, viewportOriginY = viewportTop)
            }
        }
        return blockAnchor(row, range, ordinal, measured)
    }

    private fun rowAt(block: PreparedReplyBlock, character: Int): Int {
        val index = block.readingTableOffsets.binarySearch(character)
        return (if (index >= 0) index else -index - 2).coerceIn(0, block.readingTableOffsets.lastIndex)
    }
    private fun resolve(anchor: Anchor, presentation: TimelinePresentation): Resolved? {
        val range = range(anchor.row, presentation) ?: return null
        val ordinal = anchor.token.ordinal
        val match = if (ordinal in 0 until range.count && range.at(ordinal) === anchor.prepared)
            ReplyContentAnchorPolicy.Match(ordinal, anchor.token.character, anchor.token.line)
        else ReplyContentAnchorPolicy.resolve(anchor.token, range.count, range::at) ?: return null
        val block = range.at(match.ordinal)
        val table = block.block.kind == "table"
        val nestedTable = table && block.block.rows.size > 24
        val nestedCode = block.block.kind == "code" && block.codeSlices.isNotEmpty()
        var mapped = anchor.copy(token = ReplyContentAnchorPolicy.token(range.count, range::at,
            match.ordinal, match.character, match.line), prepared = block)
        // A streaming revision may change a small rich block into its
        // virtualized form or vice versa. Transfer the same content position.
        if (nestedTable && anchor.tableRow) {
            val row = rowAt(block, match.character).coerceAtLeast(1)
            val count = block.block.rows.size - 1
            fun at(i: Int) = PreparedReplyBlock.tail(block.block.rows[i + 1].joinToString(" | "))
            mapped = mapped.copy(tableRow = false, withinBlock = 0f,
                nested = NestedPosition(ReplyContentAnchorPolicy.token(count, ::at, row - 1, 0, false),
                    anchor.withinBlock.roundToInt(), block.readingTableOffsets[row]))
        } else if (nestedCode && anchor.token.line && anchor.nested == null) {
            val slices = block.codeSlices
            val index = slices.indexOfLast { it.start <= match.character }.coerceAtLeast(0)
            fun at(i: Int) = PreparedReplyBlock.tail(slices[i].text)
            val entry = ReplyContentAnchorPolicy.token(slices.size, ::at, index,
                match.character - slices[index].start, true)
            mapped = mapped.copy(token = mapped.token.copy(line = false), withinBlock = 0f,
                nested = NestedPosition(entry, 0, match.character))
        } else if (!nestedCode && !nestedTable && anchor.nested != null) {
            mapped = mapped.copy(nested = null, tableRow = table,
                token = mapped.token.copy(line = block.readingLineLayout && !table),
                withinBlock = anchor.nested.offset.toFloat())
        } else if (!table && anchor.tableRow) mapped = mapped.copy(tableRow = false)
        return Resolved(range, mapped)
    }

    fun destination(anchor: Anchor, presentation: TimelinePresentation?): Destination? {
        if (presentation == null) return null
        if (cachedPresentation !== presentation || cachedToken != anchor) {
            cachedPresentation = presentation
            cachedToken = anchor
            cached = resolve(anchor, presentation)
        }
        val resolved = cached ?: return null
        val range = resolved.range
        val mapped = resolved.mapped
        val token = mapped.token
        val index = range.first + token.ordinal / TimelineReplyPages.BLOCKS_PER_PAGE
        val page = presentation.displayRows[index]
        val block = range.at(token.ordinal)
        val measured = measurements[Address(anchor.row, token.ordinal)]
            ?.takeIf { it.block == block && it.pageKey == page.key }
        val y = measured?.let {
            val origin = when {
                mapped.tableRow && block.readingTableOffsets.isNotEmpty() -> {
                    val row = it.rows[rowAt(block, token.character)] ?: return@let null
                    row.top + mapped.withinBlock.coerceIn(0f, row.height.toFloat())
                }
                token.line && block.readingLineLayout -> {
                    val layout = it.layout ?: return@let null
                    val top = it.textTop ?: return@let null
                    val offset = token.character.coerceIn(0, layout.layoutInput.text.length)
                    top + layout.getLineTop(layout.getLineForOffset(offset))
                }
                else -> it.top + mapped.withinBlock.coerceIn(0f, it.height.toFloat())
            }
            // The user reads at a physical screen position. A disappearing
            // execution banner, approval or other header can move the viewport
            // without moving the content's reading identity.
            origin - ReadingViewportPolicy.anchorTarget(mapped.viewportOriginY, mapped.relativeY,
                viewportTop, viewportHeight)
        }
        return Destination(index, page.key, y, measured, mapped)
    }
}

/** A virtualized rich block is a separate native scroll viewport. Only actual
 * inner drags claim outer reading intent; programmatic restoration never does. */
internal class NestedReplyReader(val state: LazyListState) {
    private val layouts = mutableStateMapOf<Int, TextLayoutResult>()
    fun layout(index: Int) = layouts[index]
    fun report(index: Int, layout: TextLayoutResult) { layouts[index] = layout }
    fun dispose(index: Int) { layouts.remove(index) }
}

@Composable
internal fun rememberNestedReplyReader(node: ReplyContentReading.Node?, count: Int,
    entryAt: (Int) -> PreparedReplyBlock, sourceOffset: (Int) -> Int, readLines: Boolean): NestedReplyReader {
    val state = rememberLazyListState()
    val reader = remember(state, node) { NestedReplyReader(state) }
    val saved = node?.savedNested()
    // Capturing a user drag's starting position must not start a restoration
    // that races the drag's eventual reading position. New content has a new node.
    var userOwned by remember(node) { mutableStateOf(false) }
    val currentAt by rememberUpdatedState(entryAt)
    val currentOffset by rememberUpdatedState(sourceOffset)
    fun position(): ReplyContentReading.NestedPosition? {
        if (count == 0) return null
        val info = state.layoutInfo
        val item = if (readLines) null else info.visibleItemsInfo.firstOrNull {
            it.offset >= info.viewportStartOffset && it.offset + it.size <= info.viewportEndOffset
        } ?: if (readLines) null else info.visibleItemsInfo.firstOrNull()
        val index = (item?.index ?: state.firstVisibleItemIndex).coerceIn(0, count - 1)
        // Preserve a fully readable row's signed displacement. A negative
        // scroll offset puts that row below the inner viewport's leading edge.
        val offset = if (item != null) info.viewportStartOffset - item.offset
            else state.firstVisibleItemScrollOffset
        val layout = if (readLines) reader.layout(index) else null
        val line = layout?.getLineForVerticalPosition(offset.toFloat())
        val character = if (line != null && layout != null) layout.getLineStart(line) else 0
        val within = if (line != null && layout != null) offset - layout.getLineTop(line).roundToInt() else offset
        return ReplyContentReading.NestedPosition(ReplyContentAnchorPolicy.token(count, currentAt,
            index, character, line != null), within, currentOffset(index) + character)
    }
    LaunchedEffect(node, saved, count, userOwned) {
        if (node == null || saved == null || userOwned) return@LaunchedEffect
        snapshotFlow { state.isScrollInProgress }.first { !it }
        if (node.savedNested() != saved) return@LaunchedEffect
        val match = ReplyContentAnchorPolicy.resolve(saved.entry, count, currentAt) ?: return@LaunchedEffect
        var offset = saved.offset
        if (match.line && readLines) {
            if (reader.layout(match.ordinal) == null) state.scrollToItem(match.ordinal)
            val layout = snapshotFlow { reader.layout(match.ordinal) }.filterNotNull().first()
            offset += layout.getLineTop(layout.getLineForOffset(
                match.character.coerceIn(0, layout.layoutInput.text.length))).roundToInt()
        }
        if (readLines) offset = offset.coerceAtLeast(0)
        val aligned = if (readLines) {
            state.firstVisibleItemIndex == match.ordinal && state.firstVisibleItemScrollOffset == offset
        } else {
            val info = state.layoutInfo
            info.visibleItemsInfo.any { it.index == match.ordinal && info.viewportStartOffset - it.offset == offset }
        }
        if (!aligned) state.scrollToItem(match.ordinal, offset)
        if (node.savedNested() == saved) position()?.let { node.nestedReading(it, false) }
    }
    LaunchedEffect(node, reader, count) {
        if (node == null) return@LaunchedEffect
        launch {
            state.interactionSource.interactions.collect { event ->
                if (event is DragInteraction.Start) {
                    userOwned = true
                    position()?.let { node.nestedReading(it, true) }
                }
            }
        }
        // An idle transition between drag and fling is not the final reading
        // receipt. Observe actual row/line geometry for this user-owned node
        // and publish every distinct settled position until its content changes.
        snapshotFlow { if (userOwned && !state.isScrollInProgress) position() else null }
            .filterNotNull().collect { node.nestedReading(it, false) }
    }
    return reader
}
