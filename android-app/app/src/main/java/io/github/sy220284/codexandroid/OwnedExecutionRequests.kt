package io.github.sy220284.codexandroid

import org.json.JSONObject

internal suspend fun CodexViewModel.ensureRemoteThread(
    id: String, binding: RemoteExecutionBinding, running: Boolean = false,
    expectedSession: Long = requireNotNull(bridge.connectedSession.value) { "运行核心尚未连接" },
    sendPermit: (() -> Boolean)? = null
) {
    val request: suspend (String, JSONObject) -> JSONObject = { method, params ->
        bridge.request(method, params, expectedSession = expectedSession, sendPermit = sendPermit)
    }
    remoteBindings.targets.ready(expectedSession, binding, request)
    if (!running) {
        // Remote history may have been viewed without loading the execution thread.
        // Resume with sticky environments intact and never override cwd with a local path.
        request("thread/resume", JSONObject().put("threadId", id).put("excludeTurns", true))
    }
    remoteBindings.targets.confirm(id, binding, running, request)
}

internal suspend fun CodexViewModel.dispatchOwnedRequest(
    method: String, params: JSONObject?, epoch: Long, sendPermit: (() -> Boolean)? = null
): JSONObject {
    if (method == "environment/add" && params != null) {
        require(params.keys().asSequence().toSet() == setOf("environmentId", "execServerUrl")) { "当前客户端仅支持不含认证令牌的远端登记" }
        return remoteBindings.register(epoch, params.getString("environmentId"), params.getString("execServerUrl")) { name, payload ->
            bridge.request(name, payload, expectedSession = epoch, sendPermit = sendPermit)
        }
    }
    if (method != "thread/fork" || params == null)
        return bridge.request(method, params, expectedSession = epoch, sendPermit = sendPermit)
    val parent = params.getString("threadId")
    val request: suspend (String, JSONObject) -> JSONObject = { name, payload ->
        bridge.request(name, payload, expectedSession = epoch, sendPermit = sendPermit)
    }
    val source = request("thread/read", JSONObject().put("threadId", parent)).getJSONObject("thread")
    check(source.getString("id") == parent) { "会话编号回执不符" }
    val binding = remoteBindings.targets.resolve(source)
        ?: return modelPreviews.request(method, params, expectedSession = epoch, sendPermit = sendPermit)
    ensureRemoteThread(parent, binding, expectedSession = epoch, sendPermit = sendPermit)
    val reply = request(method, params)
    val confirmed = remoteBindings.targets.created(reply.getJSONObject("thread"), binding, request) {
        check(bridge.connectedSession.value == epoch && sendPermit?.invoke() != false) {
            "会话分叉所属账号或核心已变化，请核对会话目录"
        }
    }
    return reply.put("thread", confirmed)
}
