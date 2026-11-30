package io.github.sy220284.codexandroid

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidDynamicToolExecutorTest {
    private fun prompt(tool: String, arguments: JSONObject,
        threadId: String = "parent", namespace: String = "codex_android") = ServerPrompt(
        7L, "item/tool/call",
        JSONObject().put("namespace", namespace).put("tool", tool)
            .put("threadId", threadId).put("turnId", "turn-parent")
            .put("arguments", arguments),
        41L
    )

    private fun body(response: JSONObject): JSONObject =
        JSONObject(response.getJSONArray("contentItems").getJSONObject(0).getString("text"))

    @Test fun resolvedHostRequestCancelsInFlightDynamicToolWork() = runBlocking {
        val request = prompt("list_threads", JSONObject())
        val prompts = MutableStateFlow(listOf(request))
        val entered = CompletableDeferred<Unit>()
        var cancelled = false
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            runWhileDynamicToolPromptActive<Unit>(request, prompts) {
                entered.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    cancelled = true
                }
            }
        }
        entered.await()
        prompts.value = emptyList()
        assertNull(result.await())
        assertTrue(cancelled)
    }

    @Test fun listsActiveThreadsThroughOfficialAppServer() = runBlocking {
        val calls = mutableListOf<Pair<String, JSONObject>>()
        val executor = AndroidDynamicToolExecutor { method, params, epoch, _ ->
            assertEquals(41L, epoch)
            calls += method to JSONObject(params.toString())
            JSONObject().put("data", JSONArray().put(JSONObject()
                .put("id", "thread-1").put("preview", "task summary")
                .put("status", JSONObject().put("type", "idle"))))
                .put("nextCursor", JSONObject.NULL)
        }
        val result = executor.execute(prompt("list_threads", JSONObject().put("limit", 4).put("cursor", "page-2")))
        assertTrue(result.getBoolean("success"))
        assertEquals("thread-1", body(result).getJSONArray("threads")
            .getJSONObject(0).getString("id"))
        assertEquals("thread/list", calls.single().first)
        assertEquals(4, calls.single().second.getInt("limit"))
        assertEquals("page-2", calls.single().second.getString("cursor"))
        assertTrue(calls.single().second.getBoolean("currentAccountOnly"))
    }

    @Test fun readsThreadTurnsAndChronologicalMessageItems() = runBlocking {
        val calls = mutableListOf<String>()
        val executor = AndroidDynamicToolExecutor { method, _, _, _ ->
            calls += method
            when (method) {
                "thread/read" -> JSONObject().put("thread", JSONObject()
                    .put("id", "thread-1").put("name", "Review").put("preview", "summary")
                    .put("historyMode", "paginated").put("status", JSONObject().put("type", "idle")))
                "thread/turns/list" -> JSONObject().put("data", JSONArray().put(JSONObject()
                    .put("id", "turn-1").put("status", "completed")))
                "thread/items/list" -> JSONObject().put("data", JSONArray().put(JSONObject()
                    .put("item", JSONObject().put("id", "item-1").put("type", "agentMessage")
                        .put("content", JSONArray().put(JSONObject()
                            .put("type", "text").put("text", "Task completed"))))))
                else -> error("Unexpected RPC $method")
            }
        }
        val result = executor.execute(prompt("read_thread", JSONObject().put("threadId", "thread-1")))
        assertTrue(result.getBoolean("success"))
        val turns = body(result).getJSONArray("turns")
        assertEquals("turn-1", turns.getJSONObject(0).getString("id"))
        assertEquals("Task completed", turns.getJSONObject(0).getJSONArray("items")
            .getJSONObject(0).getString("text"))
        assertEquals(listOf("thread/read", "thread/turns/list", "thread/items/list"), calls)
    }

    @Test fun readsNonPaginatedTurnsWithoutExtraItemRequests() = runBlocking {
        val calls = mutableListOf<Pair<String, JSONObject>>()
        val executor = AndroidDynamicToolExecutor { method, params, _, _ ->
            calls += method to JSONObject(params.toString())
            when (method) {
                "thread/read" -> JSONObject().put("thread", JSONObject()
                    .put("id", "legacy").put("name", "Legacy history"))
                "thread/turns/list" -> JSONObject().put("data", JSONArray().put(JSONObject()
                    .put("id", "turn-legacy").put("status", "completed")
                    .put("items", JSONArray().put(JSONObject().put("id", "item-legacy")
                        .put("type", "agentMessage")
                        .put("content", JSONArray().put(JSONObject().put("text", "Embedded history")))))))
                else -> error("Unexpected RPC $method")
            }
        }
        val result = executor.execute(prompt("read_thread", JSONObject().put("threadId", "legacy")))
        assertTrue(result.getBoolean("success"))
        assertEquals("Embedded history", body(result).getJSONArray("turns")
            .getJSONObject(0).getJSONArray("items").getJSONObject(0).getString("text"))
        assertEquals(listOf("thread/read", "thread/turns/list"), calls.map { it.first })
        assertEquals("full", calls.last().second.getString("itemsView"))
    }

    @Test fun createsChildThreadWithInheritedWorkspacePermissionsAndRegisteredTools() = runBlocking {
        val calls = mutableListOf<Pair<String, JSONObject>>()
        val sandbox = JSONObject().put("type", "workspaceWrite")
            .put("writableRoots", JSONArray().put("/work"))
            .put("networkAccess", false).put("excludeTmpdirEnvVar", false)
            .put("excludeSlashTmp", false)
        val binding = RemoteExecutionBinding("remote-a", "wss://remote.example/exec", "/work")
        val environments = binding.environments()
        val saved = mutableMapOf("parent" to binding)
        val targets = ThreadExecutionTargets(saved::get, { id, value -> saved[id] = value },
            { _, value, _ -> assertEquals(binding, value) })
        val executor = AndroidDynamicToolExecutor(targets = targets) { method, params, _, _ ->
            calls += method to JSONObject(params.toString())
            when (method) {
                "thread/read" -> JSONObject().put("thread", JSONObject()
                    .put("id", params.getString("threadId")).put("ephemeral", false)
                    .put("historyMode", "paginated").put("projectId", "project-1")
                    .put("environments", environments))
                "thread/resume" -> JSONObject().put("thread", JSONObject().put("id", "parent")
                    .put("environments", environments))
                    .put("model", "gpt-6").put("modelProvider", "openai")
                    .put("serviceTier", JSONObject.NULL).put("cwd", "/work")
                    .put("approvalPolicy", JSONObject().put("type", "on-request"))
                    .put("approvalsReviewer", JSONObject().put("type", "default"))
                    .put("sandbox", sandbox).put("runtimeWorkspaceRoots", JSONArray().put("/work"))
                "thread/start" -> JSONObject().put("thread", JSONObject().put("id", "child-1")
                    .put("environments", environments))
                "thread/name/set" -> JSONObject()
                "turn/start" -> JSONObject().put("turn", JSONObject().put("id", "turn-child"))
                else -> error("Unexpected RPC $method")
            }
        }
        val result = executor.execute(prompt("create_thread",
            JSONObject().put("prompt", "Review the authentication flow")
                .put("title", "Authentication review")))
        assertTrue(result.getBoolean("success"))
        val value = body(result)
        assertEquals("child-1", value.getString("threadId"))
        assertEquals("turn-child", value.getString("turnId"))
        val start = calls.first { it.first == "thread/start" }.second
        assertEquals("workspace-write", start.getString("sandbox"))
        assertEquals("project-1", start.getString("projectId"))
        assertEquals("gpt-6", start.getString("model"))
        assertEquals("remote-a", start.getJSONArray("environments")
            .getJSONObject(0).getString("environmentId"))
        assertEquals("codex_android", start.getJSONArray("dynamicTools")
            .getJSONObject(0).getString("name"))
        assertTrue(calls.first { it.first == "thread/resume" }.second.getBoolean("excludeTurns"))
        val turn = calls.first { it.first == "turn/start" }.second
        assertEquals("workspaceWrite", turn.getJSONObject("sandboxPolicy").getString("type"))
        assertEquals("remote-a", turn.getJSONArray("environments").getJSONObject(0).getString("environmentId"))
        assertEquals(binding, saved["child-1"])
        assertTrue(calls.indexOfFirst { it.first == "thread/read" && it.second.optString("threadId") == "child-1" } <
            calls.indexOfFirst { it.first == "turn/start" })
        val delegated = turn.getJSONObject("toolOutput").getString("output")
        assertTrue(delegated.contains("<source_thread_id>parent</source_thread_id>"))
        assertTrue(delegated.contains("<input>Review the authentication flow</input>"))
    }

    @Test fun unknownRemoteBindingCannotFallBackToPhone() = runBlocking {
        val binding = RemoteExecutionBinding("remote-a", "wss://remote.example/exec", "/work")
        val calls = mutableListOf<String>()
        val executor = AndroidDynamicToolExecutor { method, _, _, _ ->
            calls += method
            check(method == "thread/read")
            JSONObject().put("thread", JSONObject().put("id", "target").put("environments", binding.environments()))
        }
        val failure = runCatching { executor.execute(prompt("send_message_to_thread",
            JSONObject().put("threadId", "target").put("prompt", "Continue"))) }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertEquals(listOf("thread/read"), calls)
    }

    @Test fun sendsTaskToAnotherThreadAndPreservesItsExecutionContext() = runBlocking {
        val calls = mutableListOf<String>()
        val executor = AndroidDynamicToolExecutor { method, _, _, _ ->
            calls += method
            when (method) {
                "thread/read" -> JSONObject().put("thread", JSONObject()
                    .put("id", "target").put("ephemeral", false).put("historyMode", "paginated"))
                "thread/resume" -> JSONObject().put("thread", JSONObject().put("id", "target"))
                "turn/start" -> JSONObject().put("turn", JSONObject().put("id", "turn-next"))
                else -> error("Unexpected RPC $method")
            }
        }
        val result = executor.execute(prompt("send_message_to_thread",
            JSONObject().put("threadId", "target").put("prompt", "Continue the test")))
        assertTrue(result.getBoolean("success"))
        assertEquals("turn-next", body(result).getString("turnId"))
        assertEquals(listOf("thread/read", "thread/resume", "turn/start"), calls)
    }

    @Test fun waitsForIdleBackgroundThreadAndReturnsResumeCursor() = runBlocking {
        val executor = AndroidDynamicToolExecutor { method, _, _, _ ->
            when (method) {
                "thread/list" -> JSONObject().put("data", JSONArray().put(JSONObject()
                    .put("id", "child").put("updatedAt", 123)
                    .put("status", JSONObject().put("type", "idle"))))
                "thread/turns/list" -> JSONObject().put("data", JSONArray().put(JSONObject()
                    .put("id", "turn-1").put("status", "completed")))
                else -> error("Unexpected RPC $method")
            }
        }
        val result = executor.execute(prompt("wait_threads",
            JSONObject().put("targets", JSONArray().put(JSONObject().put("threadId", "child")))
                .put("timeoutMs", 0)))
        assertTrue(result.getBoolean("success"))
        val value = body(result)
        assertFalse(value.getBoolean("timedOut"))
        assertEquals("child", value.getJSONObject("wake").getString("threadId"))
        assertTrue(value.getJSONArray("polls").getJSONObject(0).getString("cursor").contains("turn-1"))
    }

    @Test fun oversizedEscapedDelegationIsRejectedBeforeCreatingThread() = runBlocking {
        val executor = AndroidDynamicToolExecutor { _, _, _, _ -> error("RPC must not be reached") }
        try {
            executor.execute(prompt("create_thread", JSONObject().put("prompt", "&".repeat(900))))
            throw AssertionError("Oversized delegation was accepted")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().contains("上下文预算"))
        }
    }

    @Test fun waitWakesForApprovalWithoutReportingCompletion() = runBlocking {
        val executor = AndroidDynamicToolExecutor { method, _, _, _ ->
            check(method == "thread/list")
            JSONObject().put("data", JSONArray().put(JSONObject().put("id", "child")
                .put("status", JSONObject().put("type", "active")
                    .put("activeFlags", JSONArray().put("waitingOnApproval")))))
        }
        val result = body(executor.execute(prompt("wait_threads",
            JSONObject().put("targets", JSONArray().put(JSONObject().put("threadId", "child")))
                .put("timeoutMs", 0))))
        assertEquals("actionableStatus", result.getJSONObject("wake").getString("reason"))
        assertEquals("waitingOnApproval", result.getJSONArray("polls").getJSONObject(0)
            .getJSONArray("activeFlags").getString(0))
    }

    @Test fun matchingCompletionNotificationRefreshesWithoutWaitingForPollInterval() = runBlocking {
        val events = kotlinx.coroutines.flow.MutableSharedFlow<JSONObject>()
        var observations = 0
        val executor = AndroidDynamicToolExecutor(events) { method, _, _, _ ->
            when (method) {
                "thread/list" -> {
                    observations++
                    if (observations == 1) events.emit(JSONObject().put("method", "turn/completed")
                        .put("params", JSONObject().put("threadId", "child")))
                    JSONObject().put("data", JSONArray().put(JSONObject().put("id", "child")
                        .put("status", JSONObject().put("type", if (observations == 1) "active" else "idle"))))
                }
                "thread/turns/list" -> JSONObject().put("data", JSONArray().put(JSONObject()
                    .put("id", "finished").put("status", "completed")))
                else -> error("Unexpected RPC $method")
            }
        }
        val result = body(executor.execute(prompt("wait_threads",
            JSONObject().put("targets", JSONArray().put(JSONObject().put("threadId", "child")))
                .put("timeoutMs", 2_000))))
        assertFalse(result.getBoolean("timedOut"))
        assertEquals(2, observations)
        assertEquals("finished", result.getJSONObject("wake").getString("turnId"))
    }

    @Test fun idleThreadWithoutAnyTurnDoesNotReportCompletion() = runBlocking {
        val executor = AndroidDynamicToolExecutor { method, _, _, _ ->
            when (method) {
                "thread/list" -> JSONObject().put("data", JSONArray().put(JSONObject()
                    .put("id", "child").put("status", JSONObject().put("type", "idle"))))
                "thread/turns/list" -> JSONObject().put("data", JSONArray())
                else -> error("Unexpected RPC $method")
            }
        }
        val result = body(executor.execute(prompt("wait_threads",
            JSONObject().put("targets", JSONArray().put(JSONObject().put("threadId", "child")))
                .put("timeoutMs", 0))))
        assertTrue(result.getBoolean("timedOut"))
        assertFalse(result.has("wake"))
    }

    @Test fun waitDeadlineIncludesSlowRpcAndCancelsIt() = runBlocking {
        var cancelled = false
        val executor = AndroidDynamicToolExecutor { _, _, _, _ ->
            try {
                kotlinx.coroutines.awaitCancellation()
            } finally {
                cancelled = true
            }
        }
        val result = body(executor.execute(prompt("wait_threads",
            JSONObject().put("targets", JSONArray().put(JSONObject().put("threadId", "child")))
                .put("timeoutMs", 100))))
        assertTrue(result.getBoolean("timedOut"))
        assertTrue(cancelled)
        assertFalse(result.has("wake"))
    }

    @Test fun rejectsNonStringIdentifiersBeforeRpc() = runBlocking {
        val executor = AndroidDynamicToolExecutor { _, _, _, _ -> error("RPC must not be reached") }
        try {
            executor.execute(prompt("read_thread", JSONObject().put("threadId", 42)))
            throw AssertionError("Numeric thread ID was accepted")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().contains("必须是字符串"))
        }
    }

    @Test fun archivesAndForksOnlyThroughOfficialThreadMutations() = runBlocking {
        val calls = mutableListOf<String>()
        val executor = AndroidDynamicToolExecutor { method, _, _, _ ->
            calls += method
            when (method) {
                "thread/read" -> JSONObject().put("thread", JSONObject()
                    .put("id", "other").put("ephemeral", false))
                "thread/fork" -> JSONObject().put("thread", JSONObject().put("id", "fork-1"))
                "thread/archive" -> JSONObject()
                else -> error("Unexpected RPC $method")
            }
        }
        val fork = executor.execute(prompt("fork_thread", JSONObject().put("threadId", "other")))
        assertTrue(fork.getBoolean("success"))
        assertEquals("fork-1", body(fork).getString("threadId"))
        val archived = executor.execute(prompt("set_thread_archived",
            JSONObject().put("threadId", "other").put("archived", true)))
        assertTrue(archived.getBoolean("success"))
        assertEquals(listOf("thread/read", "thread/fork", "thread/archive"), calls)
    }

    @Test fun rejectsUnknownNamespaceAndUnregisteredArguments() = runBlocking {
        val executor = AndroidDynamicToolExecutor { _, _, _, _ -> error("RPC must not be reached") }
        try {
            executor.execute(prompt("list_threads", JSONObject(), namespace = "other"))
            throw AssertionError("Unknown namespace was accepted")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().contains("命名空间"))
        }
        try {
            executor.execute(prompt("list_threads", JSONObject().put("cwd", "/private")))
            throw AssertionError("Unknown argument was accepted")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().contains("未支持的参数"))
        }
    }
}
