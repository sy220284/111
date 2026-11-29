package io.github.sy220284.codexandroid

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Bound the live Compose timeline while keeping every older item locally readable.
 * Full authoritative history continues to live in the Codex core. The scratch
 * index is discarded on thread change; it is not a second data source.
 */
internal class TimelineWindowStore(
    private val cache: File,
    private val encode: (TimelineItem) -> ByteArray = ::encodeItem
) {
    companion object {
        const val WINDOW_SIZE = 480
        const val COMPACT_AT = 720
        const val PAGE_SIZE = 120

        internal fun encodeItem(item: TimelineItem): ByteArray = JSONObject()
            .put("id", item.id).put("kind", item.kind)
            .put("text", item.text).put("status", item.status)
            .put("evidence", item.evidence).put("turnId", item.turnId).put("phase", item.phase)
            .toString().toByteArray(Charsets.UTF_8)
    }

    private val lock = Mutex()
    private val positions = ArrayList<Long>()
    private var threadId: String? = null
    private var visibleStart = 0
    private var committedBytes = 0L
    private var epoch = 0L
    val olderCount = MutableStateFlow(0)

    private data class Written(val offsets: List<Long>, val bytes: Long)

    /** Offsets become readable only after every record and the file have been synced.
     * A failed append may leave a tail, but readers never see uncommitted bytes. */
    private fun write(file: File, start: Long, items: List<TimelineItem>): Written {
        val offsets = ArrayList<Long>(items.size)
        val end = RandomAccessFile(file, "rw").use { output ->
            if (output.length() < start) throw IOException("已提交历史暂存内容缺失，请重新加载会话")
            output.setLength(start)
            output.seek(start)
            for (item in items) {
                offsets += output.filePointer
                output.write(encode(item))
                output.write(10)
            }
            output.fd.sync()
            output.filePointer
        }
        return Written(offsets, end)
    }

    private fun replacePrefix(id: String?, items: List<TimelineItem>, owner: Long) {
        val parent = requireNotNull(cache.absoluteFile.parentFile)
        check(parent.isDirectory || parent.mkdirs()) { "无法建立历史暂存目录" }
        val staging = File.createTempFile("timeline-window-", ".partial", parent)
        try {
            val written = write(staging, 0, items)
            Files.move(staging.toPath(), cache.toPath(), StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING)
            positions.clear()
            positions.addAll(written.offsets)
            committedBytes = written.bytes
            visibleStart = positions.size
            threadId = id
            epoch = owner
            olderCount.value = visibleStart
        } finally { Files.deleteIfExists(staging.toPath()) }
    }

    private fun persist(items: List<TimelineItem>) {
        if (items.isEmpty()) return
        val written = write(cache, committedBytes, items)
        positions.addAll(written.offsets)
        committedBytes = written.bytes
    }

    suspend fun replace(id: String, history: List<TimelineItem>, owner: Long = 0): List<TimelineItem> =
        withContext(Dispatchers.IO) {
            lock.withLock {
                if (owner < epoch) return@withLock history
                replacePrefix(id, history.take((history.size - WINDOW_SIZE).coerceAtLeast(0)), owner)
                history.takeLast(WINDOW_SIZE)
            }
        }

    suspend fun compact(id: String?, visible: List<TimelineItem>, owner: Long = 0): List<TimelineItem> {
        if (id == null || visible.size <= COMPACT_AT) return visible
        return withContext(Dispatchers.IO) {
            lock.withLock {
                if (owner < epoch) return@withLock visible
                val removing = visible.size - WINDOW_SIZE
                if (owner > epoch || threadId != id) {
                    replacePrefix(id, visible.take(removing), owner)
                } else {
                    // Earlier-page entries are already on disk; avoid storing duplicates.
                    val alreadyPersisted = removing.coerceAtMost(positions.size - visibleStart)
                    persist(visible.subList(alreadyPersisted, removing))
                    visibleStart += removing
                    olderCount.value = visibleStart
                }
                visible.drop(removing)
            }
        }
    }

    suspend fun readEarlier(id: String, owner: Long = 0,
        accept: (List<TimelineItem>) -> Boolean = { true }): List<TimelineItem> = lock.withLock {
            if (owner != epoch || threadId != id || visibleStart == 0) return@withLock emptyList()
            val start = (visibleStart - PAGE_SIZE).coerceAtLeast(0)
            val previous = withContext(Dispatchers.IO) {
                val items = ArrayList<TimelineItem>(visibleStart - start)
                RandomAccessFile(cache, "r").use { file ->
                for (index in start until visibleStart) {
                    file.seek(positions[index])
                    val end = if (index + 1 < positions.size) positions[index + 1]
                        else committedBytes
                    val length = end - positions[index]
                    if (length !in 1..Int.MAX_VALUE.toLong())
                        throw IOException("历史分页记录长度无效")
                    val bytes = ByteArray(length.toInt())
                    file.readFully(bytes)
                    val entry = JSONObject(String(bytes, Charsets.UTF_8).trimEnd('\n'))
                    items += TimelineItem(
                        entry.getString("id"), entry.getString("kind"),
                        entry.getString("text"), entry.optString("status"),
                        entry.optString("evidence"), entry.optString("turnId"), entry.optString("phase"))
                }
            }
                items
            }
            // Caller commits the accepted page on its own dispatcher before the cursor moves.
            if (!accept(previous)) return@withLock emptyList()
            visibleStart = start
            olderCount.value = start
            previous
    }

    suspend fun clear(owner: Long = 0) = withContext(Dispatchers.IO) {
        lock.withLock {
            if (owner < epoch) return@withLock
            replacePrefix(null, emptyList(), owner)
        }
    }
}
