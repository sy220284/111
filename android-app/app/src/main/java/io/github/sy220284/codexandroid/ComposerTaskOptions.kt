package io.github.sy220284.codexandroid

import kotlinx.coroutines.flow.update
import org.json.JSONObject
import org.json.JSONArray

/** Persist explicit overrides by conversation. Blank inherits the core's actual default. */
data class ComposerTaskOptions(
    val model: String = "",
    val mode: String = "default",
    val effort: String = "",
    val modelProvider: String = "",
    val modelEfforts: Map<String, String> = emptyMap(),
    val recentModels: List<String> = emptyList()
) {
    fun encode() = JSONObject().put("model", model).put("mode", mode).put("effort", effort).put("modelProvider", modelProvider)
        .put("modelEfforts", JSONObject(modelEfforts)).put("recentModels", JSONArray(recentModels))
    companion object {
        fun decode(value: JSONObject?): ComposerTaskOptions = ComposerTaskOptions(
            value?.optString("model").orEmpty(),
            value?.optString("mode")?.takeIf { it in setOf("default", "plan") } ?: "default",
            value?.optString("effort").orEmpty(),
            value?.optString("modelProvider").orEmpty(),
            value?.optJSONObject("modelEfforts")?.let { map ->
                map.keys().asSequence().associateWith { map.optString(it) }
            }.orEmpty(),
            value?.optJSONArray("recentModels")?.let { rows ->
                (0 until rows.length()).map { rows.optString(it) }.filter { it.isNotBlank() }.distinct()
            }.orEmpty()
        )
    }
}

internal data class ComposerCatalogModel(val provider: String, val id: String, val name: String) {
    val key: String get() = "${provider.length}:$provider$id"
}

internal data class ComposerModelSelection(val model: ComposerCatalogModel, val effort: String)

internal object ComposerModelPolicy {
    /** Preview is presentation-only. Preserve the current effective/inherited
     * effort when reselecting it; switching restores a supported saved effort. */
    fun preview(options: ComposerTaskOptions, row: ComposerCatalogModel,
        selected: ComposerCatalogModel?, selectedEffort: String,
        catalog: List<JSONObject>): ComposerModelSelection =
        ComposerModelSelection(row, if (row.key == selected?.key && selectedEffort in sliderEfforts(catalog, row.id))
            selectedEffort else choose(options, row.provider, row.id, catalog).effort)

    /** Only live catalog records are selectable. Slugs are scoped to their provider. */
    fun catalogRows(catalogs: Map<String, List<JSONObject>>): List<ComposerCatalogModel> {
        val rows = catalogs.flatMap { (provider, models) ->
            models.filterNot { it.optBoolean("hidden") }.mapNotNull { item ->
                val id = item.optString("id").ifBlank { item.optString("model") }
                if (provider.isBlank() || id.isBlank()) null else
                    ComposerCatalogModel(provider, id, item.optString("displayName").ifBlank { id })
            }
        }.distinctBy { it.key }
        val duplicates = rows.groupingBy { it.name }.eachCount()
        // Count name/provider collisions once, even if every model has the same label.
        val providerDuplicates = rows.groupingBy { it.name to it.provider }.eachCount()
        return rows.map { row ->
            if ((duplicates[row.name] ?: 0) > 1) {
                val sameProvider = (providerDuplicates[row.name to row.provider] ?: 0) > 1
                row.copy(name = row.name + " · " + row.provider + if (sameProvider) " · " + row.id else "")
            } else row
        }
    }

    fun sliderLabel(effort: String): String = when (effort) {
        "" -> "默认"
        "minimal" -> "极低"
        "low" -> "低"
        "medium" -> "中"
        "high" -> "高"
        "xhigh" -> "极高"
        else -> PresentationPolicy.reasoningLabel(effort)
    }

    fun sliderEfforts(catalog: List<JSONObject>, id: String): List<String> {
        val order = listOf("none", "minimal", "low", "medium", "high", "xhigh")
        return listOf("") + efforts(catalog, id).sortedBy { order.indexOf(it).takeIf { n -> n >= 0 } ?: Int.MAX_VALUE }
    }

    fun model(catalog: List<JSONObject>, id: String): JSONObject? =
        if (id.isBlank()) null else catalog.firstOrNull { !it.optBoolean("hidden") &&
            (it.optString("id") == id || it.optString("model") == id) }
    fun efforts(catalog: List<JSONObject>, modelId: String): List<String> =
        if (modelId.isBlank()) emptyList() else
            model(catalog, modelId)?.optJSONArray("supportedReasoningEfforts")?.let { array ->
                (0 until array.length()).mapNotNull { array.optJSONObject(it)?.optString("reasoningEffort") }
            }.orEmpty().filter { it.isNotBlank() }.distinct()
    fun choose(options: ComposerTaskOptions, provider: String, id: String,
        catalog: List<JSONObject>): ComposerTaskOptions {
        val key = "$provider/$id"
        val history = if (options.model.isNotBlank() && options.effort.isNotBlank())
            options.modelEfforts + ("${options.modelProvider}/${options.model}" to options.effort) else options.modelEfforts
        val remembered = history[key].orEmpty()
        val previous = if (options.model == id && options.modelProvider == provider) options.effort else remembered
        val recent = if (id.isBlank() || provider.isBlank()) options.recentModels
            else (listOf(key) + options.recentModels.filter { it != key }).take(24)
        return options.copy(model = id, modelProvider = provider, modelEfforts = history, recentModels = recent,
            effort = previous.takeIf { it in efforts(catalog, id) }.orEmpty())
    }
    fun recentRank(options: ComposerTaskOptions, provider: String?, id: String): Int =
        options.recentModels.indexOf("$provider/$id").takeIf { it >= 0 } ?: Int.MAX_VALUE

    fun inputKinds(model: JSONObject): List<String> =
        model.optJSONArray("inputModalities")?.let { array ->
            (0 until array.length()).map { array.optString(it) }.filter { it.isNotBlank() }.distinct()
        }.orEmpty()

    fun requireMediaInput(catalog: List<JSONObject>, modelId: String, required: Set<String>) {
        if (required.isEmpty() || modelId.isBlank()) return
        val decision = MediaRoutePolicy.decide(catalog, modelId, required)
        require(decision.acceptsNative) { decision.reason }
    }

    fun requireImageInput(catalog: List<JSONObject>, modelId: String, hasImages: Boolean) =
        requireMediaInput(catalog, modelId, if (hasImages) setOf("image") else emptySet())

    fun withEffort(options: ComposerTaskOptions, effort: String): ComposerTaskOptions {
        val key = "${options.modelProvider}/${options.model}"
        return options.copy(effort = effort,
            modelEfforts = if (effort.isBlank()) options.modelEfforts - key else options.modelEfforts + (key to effort))
    }
    fun requireEffort(catalog: List<JSONObject>, modelId: String, effort: String) {
        require(effort.isBlank() || effort in efforts(catalog, modelId)) { "当前模型不支持所选思考强度，请重新选择" }
    }
}

/** One access policy for the composer, model picker and actual draft writes. */
internal object ComposerOptionAccess {
    fun canChange(hasThread: Boolean, running: Boolean, allowRunning: Boolean,
        starting: Boolean, switching: Boolean, restarting: Boolean, transferring: Boolean): Boolean =
        !starting && !switching && !restarting && !transferring &&
            (!running || (allowRunning && hasThread))
}

internal fun CodexViewModel.restoreComposerOptions(threadId: String?) {
    val options = composerDrafts.value[composerOwner(threadId)]?.options ?: ComposerTaskOptions()
    modelId.value = options.model
    selectedMode.value = options.mode
}
internal fun CodexViewModel.changeComposerOptions(allowRunning: Boolean = false, transform: (ComposerTaskOptions) -> ComposerTaskOptions) {
    val thread = activeThread.value
    if (!ComposerOptionAccess.canChange(thread != null, running.value, allowRunning,
            firstThreadStarting.value, threadSwitching.value, connectionRestarter.busy.value,
            AppDataTransfer.state.value.busy)) return
    composerDrafts.update { drafts ->
        val original = drafts[composerOwner(thread)]?.options ?: ComposerTaskOptions()
        ThreadComposerDrafts.options(drafts, composerOwner(thread), transform(original))
    }
    restoreComposerOptions(thread)
}
/** Select an exact provider/model pair in one draft write. Historical threads cannot change route here. */
internal fun CodexViewModel.chooseComposerModel(provider: String, id: String, effort: String? = null) {
    val thread = activeThread.value
    if (thread != null && provider != currentComposerProvider()) return
    val catalog = records(data.value[modelCatalogKey(provider)])
    if (ComposerModelPolicy.model(catalog, id) == null ||
        (effort != null && effort.isNotBlank() && effort !in ComposerModelPolicy.efforts(catalog, id))) {
        actionFeedback.tryEmit(ActionFeedbackReceipt("模型目录已变化，请重新选择", isError = true))
        return
    }
    changeComposerOptions(allowRunning = true) {
        val chosen = ComposerModelPolicy.choose(it, provider, id, catalog)
        if (effort == null) chosen else ComposerModelPolicy.withEffort(chosen, effort)
    }
}
internal fun CodexViewModel.chooseComposerMode(id: String) =
    changeComposerOptions { it.copy(mode = id) }
internal fun CodexViewModel.currentComposerProvider(): String? =
    if (activeThread.value != null) ComposerProviderScope.provider(activeModelProvider.value)
    else ComposerProviderScope.provider(composerDrafts.value[composerOwner(null)]?.options?.modelProvider)
        ?: ComposerProviderScope.provider(data.value["providers"]?.optString("defaultProviderId"))

internal fun CodexViewModel.modelCatalogKey(provider: String?): String =
    ComposerProviderScope.catalogKey(provider, ComposerProviderScope.provider(data.value["providers"]?.optString("defaultProviderId")))

internal fun CodexViewModel.composerCatalogKey(): String =
    modelCatalogKey(
        if (activeThread.value != null) currentComposerProvider()
        else ComposerProviderScope.provider(composerDrafts.value[composerOwner(null)]?.options?.modelProvider)
    )

internal fun CodexViewModel.refreshComposerCatalog(forceRefresh: Boolean = false) {
    val key = composerCatalogKey()
    if (!forceRefresh && key in loading.value) return
    val provider = currentComposerProvider().takeIf { key != "models" }
    refresh(key, "model/list", ComposerProviderScope.request(provider, forceRefresh))
}
