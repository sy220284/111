package io.github.sy220284.codexandroid

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SessionDirectoryEngineTest {
    @Test fun preparedGroupsTrackCurrentAndBackgroundOwnership() {
        val raw = JSONObject().put("data", JSONArray().apply {
            for (id in listOf("pin", "current", "busy", "history"))
                put(JSONObject().put("id", id).put("name", id).put("updatedAt", 1))
        })
        val scope = SessionDirectoryScope(1L, 1L, null, false, false, "", false, "/p", null)
        val input = SessionDirectoryInput(scope, raw, null, AnswerVersionState(), null,
            setOf("pin"), "current", setOf("busy"))
        val cache = SessionDirectoryEngine.Cache()
        val first = cache.project(input) { null }
        assertEquals(listOf("置顶", "当前会话", "后台运行", "历史会话"), first.groups.map { it.first })
        assertEquals(listOf("pin", "current", "busy", "history"),
            first.groups.flatMap { it.second }.map(SessionListPolicy::id))
        assertTrue(first.matchesGroups("current", setOf("busy")))
        val next = cache.project(input.copy(activeId = "busy", runningIds = setOf("current"))) { null }
        assertFalse(first.matchesGroups("busy", setOf("current")))
        assertEquals("busy", SessionListPolicy.id(next.groups[1].second.single()))
        assertEquals("current", SessionListPolicy.id(next.groups[2].second.single()))
    }

    @Test fun titleQueriesReuseOrderedFamiliesButRecheckRemoteOwnership() {
        val raw = JSONObject().put("data", JSONArray()
            .put(JSONObject().put("id", "root").put("name", "甲").put("cwd", "/p").put("updatedAt", 1))
            .put(JSONObject().put("id", "child").put("name", "乙").put("cwd", "/p").put("updatedAt", 2))
            .put(JSONObject().put("id", "other").put("name", "甲").put("cwd", "/p").put("updatedAt", 3)))
        val scope = SessionDirectoryScope(1L, 1L, null, false, false, "", true, "/p", null)
        val versions = AnswerVersionState().add("root", "turn", "child").select("child")
        val input = SessionDirectoryInput(scope, raw, null, versions, null, setOf("root"))
        val engine = SessionDirectoryEngine.Cache()
        val all = engine.project(input) { null }
        val query = engine.project(input.copy(scope = scope.copy(query = "乙"))) { null }
        assertEquals(listOf("child"), query.rows.map(SessionListPolicy::id))
        assertSame(all.rows.first(), query.rows.single())
        val remote = RemoteExecutionBinding("workstation", "wss://example.com", "/p")
        assertTrue(engine.project(input.copy(scope = scope.copy(query = "乙"))) { remote }.rows.isEmpty())
    }
    @Test fun retainedCacheNeverReusesAnotherAccountOrSessionDirectory() {
        val raw = JSONObject().put("data", JSONArray().put(JSONObject().put("id", "first").put("name", "甲")))
        val scope = SessionDirectoryScope(1L, 1L, null, false, false, "", false, "/p", null)
        val input = SessionDirectoryInput(scope, raw, null, AnswerVersionState(), null, emptySet())
        val cache = SessionDirectoryEngine.Cache()
        assertEquals(listOf("first"), cache.project(input) { null }.rows.map(SessionListPolicy::id))
        val next = JSONObject().put("data", JSONArray().put(JSONObject().put("id", "second").put("name", "乙")))
        val switched = input.copy(scope = scope.copy(session = 2L, account = 2L), response = next)
        assertEquals(listOf("second"), cache.project(switched) { null }.rows.map(SessionListPolicy::id))
        assertEquals(listOf("first"), cache.project(input) { null }.rows.map(SessionListPolicy::id))
    }

    @Test fun directoryFiltersAndOrdersPinnedRowsWithoutMutatingOriginal() {
        val rows = JSONArray()
            .put(JSONObject().put("id", "a").put("name", "工作甲").put("cwd", "/p").put("updatedAt", 1))
            .put(JSONObject().put("id", "b").put("name", "工作乙").put("cwd", "/p").put("updatedAt", 2))
            .put(JSONObject().put("id", "c").put("name", "其他").put("cwd", "/other").put("updatedAt", 3))
        val raw = JSONObject().put("data", rows)
        val before = raw.toString()
        val scope = SessionDirectoryScope(1L, 1L, null, false, false, "工作", true, "/p", null)
        val result = SessionDirectoryEngine.project(SessionDirectoryInput(scope, raw, null,
            AnswerVersionState(), null, setOf("a"))) { null }
        assertEquals(listOf("a", "b"), result.rows.map(SessionListPolicy::id))
        assertEquals(setOf("a"), result.pinned)
        assertEquals(before, raw.toString())
    }
}
