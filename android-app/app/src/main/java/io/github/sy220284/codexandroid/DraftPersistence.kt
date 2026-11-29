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
    private const val FORMAT_KEY = "drafts-format"
    private const val FORMAT = 2
    internal const val ENTRY_PREFIX = "draft-entry:"
    
    private fun decodeEntry(entry: JSONObject): ComposerDraft {
        val names = entry.optJSONArray("images") ?: JSONArray()
        return ComposerDraft(
            text = entry.optString("text"),
            images = (0 until names.length()).map { names.getString(it) },
            options = ComposerTaskOptions.decode(entry.optJSONObject("options")),
            references = entry.optJSONArray("references")?.let { array ->
                (0 until array.length()).map { ComposerReference.decode(array.getJSONObject(it)) }
            }.orEmpty()
        )
    }

    private fun encodeEntry(draft: ComposerDraft): JSONObject {
        val names = draft.images.map { absolute ->
            val name = File(absolute).name
            require(PortableMediaFormat.original(name)) {
                "未发送草稿包含未受管理的媒体附件：$name"
            }
            name
        }.distinct()
        return JSONObject().put("text", draft.text).put("images", JSONArray(names)).apply {
            if (draft.options != ComposerTaskOptions()) put("options", draft.options.encode())
            if (draft.references.isNotEmpty()) put("references", JSONArray(draft.references.map { it.encode() }))
        }
    }

    internal data class Changes(val writes: Map<String, String>, val removes: Set<String>)

    /** Encode only modified records after the first durable commit. */
    internal fun changes(previous: Map<String, ComposerDraft>, current: Map<String, ComposerDraft>): Changes {
        val writes = linkedMapOf<String, String>()
        val removes = linkedSetOf<String>()
        for ((id, draft) in current) {
            if (draft.hasStoredState) {
                if (previous[id] != draft) writes[ENTRY_PREFIX + id] = encodeEntry(draft).toString()
            } else if (previous[id]?.hasStoredState == true) removes += ENTRY_PREFIX + id
        }
        for (id in previous.keys) if (id !in current) removes += ENTRY_PREFIX + id
        return Changes(writes, removes)
    }

    internal fun decodeRecords(records: Map<String, *>): DraftRestoreResult {
        val valid = linkedMapOf<String, ComposerDraft>()
        val damaged = JSONObject()
        for ((key, raw) in records) {
            if (!key.startsWith(ENTRY_PREFIX)) continue
            try {
                val draft = decodeEntry(JSONObject(raw as String))
                if (draft.hasStoredState) valid[key.removePrefix(ENTRY_PREFIX)] = draft
            } catch (failure: Exception) {
                damaged.put(key, raw?.toString() ?: JSONObject.NULL)
            }
        }
        return DraftRestoreResult(valid, recovery = if (damaged.length() == 0) null else
            DraftRecovery("drafts-recovery-" + System.currentTimeMillis(), damaged.toString()))
    }

    /** Accept pre-upgrade text-only records without migrating user content. */
    fun decode(raw: String): Map<String, ComposerDraft> {
        val source = JSONObject(raw)
        val result = linkedMapOf<String, ComposerDraft>()
        val keys = source.keys()
        while (keys.hasNext()) {
            val id = keys.next()
            val saved = decodeEntry(source.getJSONObject(id))
            if (saved.hasStoredState) result[id] = saved
        }
        return result
    }

    fun encode(drafts: Map<String, ComposerDraft>): String {
        val source = JSONObject()
        drafts.forEach { (id, draft) ->
            if (draft.hasStoredState) source.put(id, encodeEntry(draft))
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
        val format = prefs.getInt(FORMAT_KEY, 0)
        require(format == 0 || format == FORMAT) { "草稿格式较新，请升级应用后重试" }
        val restored = if (format == FORMAT) decodeRecords(prefs.all) else {
            val raw = prefs.getString(KEY, null) ?: return DraftRestoreResult(emptyMap())
            try {
                DraftRestoreResult(decode(raw))
            } catch (failure: Exception) {
                // Preserve the original legacy bytes during the first atomic migration.
                DraftRestoreResult(emptyMap(), recovery =
                    DraftRecovery("drafts-recovery-" + System.currentTimeMillis(), raw))
            }
        }
        val relocated = linkedMapOf<String, ComposerDraft>()
        for ((id, draft) in restored.drafts) {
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
        return resolveStoredImages(LocalImageAttachments.directory(context), relocated).copy(recovery = restored.recovery)
    }

    fun save(context: Context, drafts: Map<String, ComposerDraft>, recovery: DraftRecovery? = null,
        previous: Map<String, ComposerDraft>? = null) {
        val prefs = context.getSharedPreferences(STORE, Context.MODE_PRIVATE)
        val format = prefs.getInt(FORMAT_KEY, 0)
        require(format == 0 || format == FORMAT) { "草稿格式较新，请升级应用后重试" }
        val full = format != FORMAT || previous == null
        val delta = changes(if (full) emptyMap() else requireNotNull(previous), drafts)
        val stale = if (full) prefs.all.keys.filter { it.startsWith(ENTRY_PREFIX) && it !in delta.writes }
            else delta.removes
        if (!full && delta.writes.isEmpty() && stale.isEmpty() && recovery == null) return
        val editor = prefs.edit().putInt(FORMAT_KEY, FORMAT).remove(KEY)
        stale.forEach { editor.remove(it) }
        delta.writes.forEach { (key, raw) -> editor.putString(key, raw) }
        if (recovery != null) editor.putString(recovery.key, recovery.raw)
        check(editor.commit()) { "本机草稿保存失败，请检查存储空间" }
    }
}
