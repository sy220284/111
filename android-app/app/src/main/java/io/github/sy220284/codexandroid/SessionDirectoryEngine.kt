package io.github.sy220284.codexandroid

import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** A directory query owns its identity, filters and data snapshot. No list
 * filtering, grouping, remote binding reads or sorting run in composition. */
internal data class SessionDirectoryScope(
    val session: Long?, val account: Long, val sectionId: String?,
    val fullText: Boolean, val archived: Boolean, val query: String,
    val projectOnly: Boolean, val workspace: String, val remote: RemoteExecutionBinding?
)
internal data class SessionDirectoryInput(
    val scope: SessionDirectoryScope, val response: JSONObject?,
    val sectionRows: List<JSONObject>?, val versions: AnswerVersionState,
    val searchResult: Pair<Pair<Boolean, String>, List<JSONObject>>?, val pins: Set<String>,
    val activeId: String? = null, val runningIds: Set<String> = emptySet()
) {
    val available: Boolean get() = if (scope.sectionId != null && !scope.fullText) sectionRows != null
        else response != null || (scope.fullText && searchResult?.first == (scope.archived to scope.query.trim()))
}
internal data class SessionDirectoryPresentation(val rows: List<JSONObject>, val pinned: Set<String>,
    val activeId: String? = null, val runningIds: Set<String> = emptySet(),
    val groups: List<Pair<String, List<JSONObject>>> = emptyList()) {
    fun matchesGroups(active: String?, running: Set<String>) = activeId == active && runningIds == running
}

internal fun groupSessionDirectory(ordered: List<JSONObject>, pinned: Set<String>,
    activeId: String?, runningIds: Set<String>): List<Pair<String, List<JSONObject>>> {
    val buckets = Array(4) { ArrayList<JSONObject>() }
    for (row in ordered) {
        val id = SessionListPolicy.id(row)
        buckets[when {
            id in pinned -> 0
            id == activeId -> 1
            id in runningIds -> 2
            else -> 3
        }].add(row)
    }
    return listOf("置顶", "当前会话", "后台运行", "历史会话")
        .mapIndexedNotNull { index, label -> buckets[index].takeIf { it.isNotEmpty() }?.let { label to it } }
}

internal object SessionDirectoryEngine {
    fun project(input: SessionDirectoryInput, binding: (String) -> RemoteExecutionBinding?): SessionDirectoryPresentation =
        Cache().project(input, binding)

    /** A title edit only selects logical families from a preordered snapshot.
     * Source/version/pin changes invalidate the index; project ownership is
     * checked on every request, including when the title index is reused. */
    class Cache {
        private data class Title(val root: String, val title: String)
        private data class Entry(val row: JSONObject, val id: String, val root: String)
        private data class Index(val input: SessionDirectoryInput, val titles: List<Title>, val entries: List<Entry>)
        private var index: Index? = null

        @Synchronized
        fun project(input: SessionDirectoryInput, binding: (String) -> RemoteExecutionBinding?): SessionDirectoryPresentation {
            val scope = input.scope
            val entries = if (!scope.fullText) {
                val cached = index?.takeIf {
                    val old = it.input
                    old.scope.session == scope.session && old.scope.account == scope.account &&
                        old.scope.sectionId == scope.sectionId && old.scope.archived == scope.archived &&
                        old.response === input.response && old.sectionRows === input.sectionRows &&
                        old.versions == input.versions && old.pins == input.pins
                } ?: run {
                    val raw = if (scope.sectionId == null) records(input.response) else input.sectionRows.orEmpty()
                    val titles = raw.map { Title(input.versions.root(SessionListPolicy.id(it)), SessionListPolicy.title(it)) }
                    Index(input, titles, ordered(input, input.versions.rows(raw))).also { index = it }
                }
                val query = scope.query.trim()
                if (query.isEmpty()) cached.entries else {
                    val roots = cached.titles.asSequence().filter { it.title.contains(query, ignoreCase = true) }
                        .mapTo(hashSetOf()) { it.root }
                    cached.entries.filter { it.root in roots }
                }
            } else {
                val raw = records(input.response)
                val matching = if (scope.query.isNotBlank())
                    input.searchResult?.takeIf { it.first == (scope.archived to scope.query.trim()) }?.second.orEmpty()
                else emptyList()
                ordered(input, input.versions.rows(raw, matching))
            }
            val rows = if (!scope.projectOnly) entries else entries.filter { entry ->
                val bound = binding(entry.id)
                val remote = scope.remote
                if (remote != null) bound != null && bound.id == remote.id && bound.cwd == remote.cwd
                else bound == null && entry.row.optString("cwd") == scope.workspace
            }
            val orderedRows = rows.map { it.row }
            val pinnedIds = rows.filter { it.root in input.pins }.mapTo(hashSetOf()) { it.id }
            return SessionDirectoryPresentation(orderedRows, pinnedIds, input.activeId, input.runningIds,
                groupSessionDirectory(orderedRows, pinnedIds, input.activeId, input.runningIds))
        }

        private fun ordered(input: SessionDirectoryInput, rows: List<JSONObject>): List<Entry> {
            val pins = rows.map(SessionListPolicy::id).filter { input.versions.root(it) in input.pins }.toSet()
            return SessionListPolicy.ordered(rows, pins).map { row ->
                val id = SessionListPolicy.id(row)
                Entry(row, id, input.versions.root(id))
            }
        }
    }
}

/** Normal directory preparation has no UI rows, animations or transient controls.
 * The exact scope prevents reuse across a different account, device or filter. */
internal data class NormalSessionDirectory(
    val scope: SessionDirectoryScope,
    val presentation: State<Result<SessionDirectoryPresentation>?>
)

@Composable
internal fun collectNormalSessionDirectory(vm: CodexViewModel, publishDirectory: Boolean): NormalSessionDirectory {
    val data by vm.data.collectEntries("sidebarThreads")
    val session by vm.bridge.connectedSession.collectAsStateWithLifecycle()
    val account by vm.catalogWarmup.accountRevision.collectAsStateWithLifecycle()
    val versions by vm.answerVersions.state.collectAsStateWithLifecycle()
    val pins by vm.sessions.pins.collectAsStateWithLifecycle()
    val workspace by vm.activeWorkspace.collectAsStateWithLifecycle()
    val remote by vm.conversationState.collectProjection { it.remote }
    val activeId by vm.activeThread.collectAsStateWithLifecycle()
    val runningIds by vm.threadExecutions.collectProjection { it.keys }
    val scope = SessionDirectoryScope(session, account, null, false, false, "", false, workspace, remote)
    val input = SessionDirectoryInput(scope, data["sidebarThreads"], null, versions, null, pins, activeId, runningIds)
    return NormalSessionDirectory(scope, collectSessionDirectory(vm, input, publishDirectory))
}

@Composable
internal fun collectSessionDirectory(
    vm: CodexViewModel, input: SessionDirectoryInput, publishDirectory: Boolean = true
): State<Result<SessionDirectoryPresentation>?> {
    val latest by rememberUpdatedState(input)
    val canPublish by rememberUpdatedState(publishDirectory)
    // Scope changes (account, session, filter) start with no old presentation.
    // Only same-scope directory updates wait for a moving drawer to settle.
    return produceCodexUiState<Result<SessionDirectoryPresentation>?>(null, vm, input.scope) {
        var lastPublished: SessionDirectoryInput? = null
        snapshotFlow { latest to canPublish }.collectLatest { (request, publish) ->
            if (!request.available) {
                lastPublished = null
                value = null
            } else if (publish) {
                // Opening and closing changes permission to publish, not directory data.
                // Project-only membership still requires checking external bindings.
                if (!request.scope.projectOnly && lastPublished == request && value?.isSuccess == true)
                    return@collectLatest
                val engine = vm.sessions.directoryCache
                val prepared = codexLoadResult {
                    // Project-only rows consult persistent remote ownership, so that work belongs on IO.
                    withContext(if (request.scope.projectOnly) Dispatchers.IO else Dispatchers.Default) {
                        engine.project(request, vm.remoteBindings::forThread)
                    }
                }
                if (latest == request && canPublish) {
                    value = prepared
                    lastPublished = request.takeIf { prepared.isSuccess }
                }
            }
        }
    }
}
