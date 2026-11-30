package io.github.sy220284.codexandroid

import org.json.JSONObject

/** One execution-target authority for manual, model-host and recovery paths.
 * A native remote thread without a matching durable binding cannot execute
 * as a local thread. Never replace a different established remote binding. */
internal class ThreadExecutionTargets(
    private val lookup: (String) -> RemoteExecutionBinding?,
    private val remember: (String, RemoteExecutionBinding) -> Unit,
    private val prepare: suspend (Long, RemoteExecutionBinding, suspend (String, JSONObject) -> JSONObject) -> Unit
) {
    fun resolve(thread: JSONObject): RemoteExecutionBinding? {
        val id = thread.getString("id")
        require(id.isNotBlank()) { "核心未返回会话编号" }
        val binding = lookup(id)
        verify(thread, binding)
        return binding
    }

    fun verify(thread: JSONObject, binding: RemoteExecutionBinding?) {
        if (RemoteExecutionBinding.hasRemote(thread)) {
            check(binding != null && binding.matches(thread)) { "远端会话的本机登记或执行根不一致，请核对原设备" }
        }
    }

    suspend fun ready(epoch: Long, binding: RemoteExecutionBinding?, request: suspend (String, JSONObject) -> JSONObject) {
        if (binding != null) prepare(epoch, binding, request)
    }

    suspend fun confirm(id: String, binding: RemoteExecutionBinding?, running: Boolean,
        request: suspend (String, JSONObject) -> JSONObject): JSONObject? =
        binding?.let { RemoteEnvironmentProtocol.confirmThread(id, it, running, request) }

    suspend fun created(thread: JSONObject, binding: RemoteExecutionBinding?,
        request: suspend (String, JSONObject) -> JSONObject, permit: () -> Unit): JSONObject {
        val id = thread.getString("id")
        require(id.isNotBlank()) { "核心未返回新会话编号" }
        verify(thread, binding)
        if (binding == null) return thread
        val confirmed = requireNotNull(confirm(id, binding, false, request))
        permit()
        remember(id, binding)
        return confirmed
    }

    companion object {
        /** Local-only callers may not implicitly accept an unregistered remote thread. */
        fun localOnly() = ThreadExecutionTargets({ null }, { _, _ -> error("未装配远端执行归属") },
            { _, _, _ -> error("未装配远端执行归属") })
    }
}
