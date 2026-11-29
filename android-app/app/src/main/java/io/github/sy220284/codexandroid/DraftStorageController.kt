package io.github.sy220284.codexandroid

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** All draft restoration, debounce, local persistence and safe cleanup lives here. */
internal class DraftStorageController(
    private val context: Context, private val scope: CoroutineScope
) {
    private val initial = DraftPersistence.restore(context)
    val drafts = MutableStateFlow(initial.drafts)
    private val diskWriter = Mutex()
    private var pendingRecovery = initial.recovery
    private var committed: Map<String, ComposerDraft>? = null

    /** Read the current draft only when this writer owns the disk commit. */
    suspend fun persistCurrent() = diskWriter.withLock {
        withContext(Dispatchers.IO) {
            val snapshot = drafts.value.toMap()
            DraftPersistence.save(context, snapshot, pendingRecovery, committed)
            committed = snapshot
            pendingRecovery = null
        }
    }

    fun start(report: (String, String?) -> Unit) {
        if (initial.recovery != null) report("draftRecovery",
            "发现无法读取的旧草稿，原始记录会随本机草稿保存一并保留，可通过本机备份导出")
        if (initial.missingImages > 0) report("attachments",
            "有 ${initial.missingImages} 张旧草稿图片已失效或路径异常；文字和有效附件已保留")

        scope.launch {
            drafts.collectLatest {
                delay(350)
                try {
                    AppDataTransfer.persistDrafts(::persistCurrent)
                    report("drafts", null)
                } catch (cancel: kotlinx.coroutines.CancellationException) {
                    throw cancel
                } catch (failure: Exception) {
                    report("drafts", failure.message ?: "本机草稿无法保存，请检查存储空间")
                }
            }
        }
        // If the original draft index is unreadable, preserve every image for
        // recovery: without its references no image can safely be called orphaned.
        if (initial.recovery == null) scope.launch {
            try {
                AppDataTransfer.withLocalMutation {
                    LocalImageAttachments.cleanExpired(context, drafts.value.values.flatMap { it.images }.toSet())
                }
            } catch (failure: Exception) {
                report("attachments", failure.message ?: "无引用图片清理失败")
            }
        }
    }
}
