package io.github.sy220284.codexandroid

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Persist user text, portable image filenames, explicit choices and local references. */
internal data class DraftRestoreResult(
    val drafts: Map<String, ComposerDraft>,
    val missingImages: Int = 0,
    val recovery: DraftRecovery? = null
)

internal data class DraftRecovery(val key: String, val raw: String)

internal object DraftPersistence {
    private const val STORE = "codex-unsent-drafts"
    private const val KEY = "drafts"

    /** Accept pre-upgrade text-only records without migrating user content. */
    fun decode(raw: String): Map<String, ComposerDraft> {
        val source = JSONObject(raw)
        val result = linkedMapOf<String, ComposerDraft>()
        val keys = source.keys()
        while (keys.hasNext()) {
            val id = keys.next()
            val entry = source.getJSONObject(id)
            val names = entry.optJSONArray("images") ?: JSONArray()
            val saved = ComposerDraft(
                text = entry.optString("text"),
                images = (0 until names.length()).map { names.getString(it) },
                options = ComposerTaskOptions.decode(entry.optJSONObject("options")),
                references = entry.optJSONArray("references")?.let { array ->
                    (0 until array.length()).map { ComposerReference.decode(array.getJSONObject(it)) }
                }.orEmpty()
            )
            if (saved.hasStoredState) result[id] = saved
        }
        return result
    }

    fun encode(drafts: Map<String, ComposerDraft>): String {
        val source = JSONObject()
        drafts.forEach { (id, draft) ->
            val names = draft.images.map { absolute ->
                val name = File(absolute).name
                require(PortableMediaFormat.original(name)) {
                    "未发送草稿包含未受管理的媒体附件：$name"
                }
                name
            }.distinct()
            if (draft.hasStoredState) {
                val entry = JSONObject().put("text", draft.text).put("images", JSONArray(names))
                if (draft.options != ComposerTaskOptions()) entry.put("options", draft.options.encode())
                if (draft.references.isNotEmpty()) entry.put("references", JSONArray(draft.references.map { it.encode() }))
                source.put(id, entry)
            }
        }
        return source.toString()
    }

    /** Restore only existing images inside our own durable attachment directory. */
    internal fun resolveStoredImages(
        directory: File, entries: Map<String, ComposerDraft>
    ): DraftRestoreResult {
        val folder = directory.canonicalFile
        var missing = 0
        val resolved = linkedMapOf<String, ComposerDraft>()
        for ((id, draft) in entries) {
            val files = mutableListOf<String>()
            for (name in draft.images) {
                if (!PortableMediaFormat.original(name) || files.size >= LocalImageAttachments.MAX_FILES) {
                    missing++
                    continue
                }
                val file = File(folder, name).canonicalFile
                if (file.parentFile == folder && file.isFile && file.length() > 0L) {
                    if (file.path !in files) files += file.path
                } else missing++
            }
            val saved = draft.copy(images = files)
            if (saved.hasStoredState) resolved[id] = saved
        }
        return DraftRestoreResult(resolved, missing)
    }

    fun restore(context: Context): DraftRestoreResult {
        val prefs = context.getSharedPreferences(STORE, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY, null) ?: return DraftRestoreResult(emptyMap())
        val decoded = try {
            decode(raw)
        } catch (failure: Exception) {
            // Delay the recovery write until the first commit, making backup and replacement atomic.
            return DraftRestoreResult(emptyMap(), recovery =
                DraftRecovery("drafts-recovery-" + System.currentTimeMillis(), raw))
        }
        val relocated = linkedMapOf<String, ComposerDraft>()
        for ((id, draft) in decoded) {
            val prefix = listOf(ThreadComposerDrafts.NEW_THREAD, ThreadComposerDrafts.AGENT_ACTION)
                .map { "$it:" }.firstOrNull { id.startsWith(it) }
            val owner = if (prefix != null)
                prefix + WorkspaceStorage.remap(context, id.removePrefix(prefix)) else id
            val updated = draft.copy(references = draft.references.map { reference ->
                if (reference.kind == "file") reference.copy(path = WorkspaceStorage.remap(context, reference.path))
                else reference
            })
            val previous = relocated[owner]
            relocated[owner] = if (previous == null || previous == updated) updated
                else previous.copy(text = listOf(previous.text, updated.text).filter { it.isNotBlank() }.distinct().joinToString("\n"),
                    images = (previous.images + updated.images).distinct(),
                    references = (previous.references + updated.references).distinct())
        }
        return resolveStoredImages(LocalImageAttachments.directory(context), relocated)
    }

    fun save(context: Context, drafts: Map<String, ComposerDraft>, recovery: DraftRecovery? = null) {
        val editor = context.getSharedPreferences(STORE, Context.MODE_PRIVATE)
            .edit().putString(KEY, encode(drafts))
        if (recovery != null) editor.putString(recovery.key, recovery.raw)
        check(editor.commit()) { "本机草稿保存失败，请检查存储空间" }
    }
}
