package io.github.sy220284.codexandroid

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidDynamicToolContractTest {
    @Test fun registersNineStrictlyTypedAndroidTaskTools() {
        val namespace = AndroidDynamicToolContract.specs().getJSONObject(0)
        assertEquals("namespace", namespace.getString("type"))
        assertEquals("codex_android", namespace.getString("name"))
        val tools = namespace.getJSONArray("tools")
        assertEquals(9, tools.length())
        val names = (0 until tools.length()).map { tools.getJSONObject(it).getString("name") }
        assertEquals(
            listOf(
                "list_threads", "list_archived_threads", "read_thread", "create_thread",
                "fork_thread", "send_message_to_thread", "set_thread_title",
                "set_thread_archived", "wait_threads"
            ),
            names
        )
        for (index in 0 until tools.length()) {
            val tool = tools.getJSONObject(index)
            assertEquals("function", tool.getString("type"))
            assertTrue(tool.getBoolean("deferLoading"))
            assertFalse(tool.getJSONObject("inputSchema").getBoolean("additionalProperties"))
        }
    }

    @Test fun dynamicToolRequestsAreNotPresentedAsHumanApprovals() {
        val thread = "thread-1"
        val dynamic = ServerPrompt(1L, "item/tool/call",
            JSONObject().put("threadId", thread), 1L)
        val approval = ServerPrompt(2L, "item/commandExecution/requestApproval",
            JSONObject().put("threadId", thread), 1L)
        assertEquals(listOf(approval), listOf(dynamic, approval).forThread(thread))
    }

    @Test fun successPayloadRemainsWithinTheWireSizeBudget() {
        val response = AndroidDynamicToolContract.success(
            JSONObject().put("text", "长".repeat(20_000))
        )
        assertTrue(response.toString().toByteArray(Charsets.UTF_8).size <=
            AndroidDynamicToolContract.MAX_OUTPUT_BYTES)
        assertTrue(response.getJSONArray("contentItems").getJSONObject(0)
            .getString("text").contains("truncated"))
    }

    @Test fun toolResultsUseOfficialContentItemsAndSuccessFlag() {
        val success = AndroidDynamicToolContract.success(JSONObject().put("threadId", "thread-1"))
        assertTrue(success.getBoolean("success"))
        assertEquals("inputText", success.getJSONArray("contentItems")
            .getJSONObject(0).getString("type"))
        assertTrue(success.getJSONArray("contentItems").getJSONObject(0)
            .getString("text").contains("thread-1"))

        val failure = AndroidDynamicToolContract.failure("权限继承失败")
        assertFalse(failure.getBoolean("success"))
        assertTrue(failure.getJSONArray("contentItems").getJSONObject(0)
            .getString("text").contains("权限继承失败"))
    }
}
