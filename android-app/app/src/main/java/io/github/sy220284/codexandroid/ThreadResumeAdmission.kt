package io.github.sy220284.codexandroid

import org.json.JSONArray
import org.json.JSONObject

/** Native loaded-thread authority, not the visible UI's active execution map. */
internal object ThreadResumeAdmission {
    suspend fun isLoaded(id: String, page: suspend (String?) -> JSONObject): Boolean {
        require(id.isNotBlank())
        var cursor: String? = null
        val visited = hashSetOf<String>()
        do {
            val response = page(cursor)
            val ids = response.getJSONArray("data")
            for (index in 0 until ids.length()) if (ids.getString(index) == id) return true
            cursor = response.opt("nextCursor").let { value ->
                if (value == null || value == JSONObject.NULL) null else (value as String).also {
                    check(it.isNotBlank() && visited.add(it)) { "内核返回重复会话目录游标" }
                }
            }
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
