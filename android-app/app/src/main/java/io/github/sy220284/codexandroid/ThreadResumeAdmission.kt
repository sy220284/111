package io.github.sy220284.codexandroid

import org.json.JSONArray
import org.json.JSONObject

/** Native loaded-thread authority, not the visible UI's active execution map. */
internal object ThreadResumeAdmission {
    suspend fun isLoaded(id: String, page: suspend (String?) -> JSONObject): Boolean {
        require(id.isNotBlank())
        var cursor: String? = null
        val budget = CatalogPageBudget()
        do {
            budget.beforeRequest()
            val response = page(cursor)
            val ids = response.getJSONArray("data")
            cursor = response.opt("nextCursor").let { value ->
                if (value == null || value == JSONObject.NULL) null else (value as String).also {
                    check(it.isNotBlank()) { "内核返回空会话目录游标" }
                }
            }
            budget.accept(ids.length(), cursor)
            for (index in 0 until ids.length()) if (ids.getString(index) == id) return true
        } while (cursor != null)
        return false
    }

    fun params(id: String, cwd: String, isolated: Boolean, loaded: Boolean): JSONObject =
        JSONObject().put("threadId", id).put("excludeTurns", true).apply {
            if (!loaded) {
                put("cwd", cwd)
                if (isolated) put("runtimeWorkspaceRoots", JSONArray().put(cwd))
            }
        }
}
