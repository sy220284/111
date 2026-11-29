package io.github.sy220284.codexandroid

import org.json.JSONObject

/** Protocol-envelope classification shared by runtime transport and pure unit tests. */
internal enum class RpcEnvelopeKind {
    Response, MalformedResponse, HostRequest, UnsupportedHostRequest, RequestResolved, Event
}

/**
 * All 8 official app-server Host requests are explicitly accounted for.
 *
 * Dynamic tools are handled by the registered Android task-management host.
 * External token refresh and device attestation remain gated until their real
 * providers are configured; never return fabricated success for either path.
 */
internal object RpcEnvelopeRouter {
    internal val supportedHostRequests = setOf(
        "item/commandExecution/requestApproval",
        "item/fileChange/requestApproval",
        "item/permissions/requestApproval",
        "item/tool/requestUserInput",
        "mcpServer/elicitation/request",
        "item/tool/call"
    )
    internal val gatedHostRequests = setOf(
        "account/chatgptAuthTokens/refresh",
        "attestation/generate"
    )
    internal val officialHostRequests = supportedHostRequests + gatedHostRequests

    init {
        require(supportedHostRequests.intersect(gatedHostRequests).isEmpty())
        require(officialHostRequests.size == 8)
    }

    fun unsupportedReason(method: String): String = when (method) {
        "account/chatgptAuthTokens/refresh" -> "此内核请求外部令牌刷新，当前账号使用内核管理的登录方式"
        "attestation/generate" -> "此内核请求设备证明，当前连接未配置设备证明服务"
        else -> "Android 客户端尚未实现服务端请求：$method"
    }

    fun classify(message: JSONObject): RpcEnvelopeKind {
        val id = message.opt("id")
        val method = message.optString("method")
        return when {
            method.isEmpty() && (message.has("result") || message.has("error") ||
                (id != null && id != JSONObject.NULL)) ->
                if (id is Number) RpcEnvelopeKind.Response else RpcEnvelopeKind.MalformedResponse
            method.isNotEmpty() && id != null && id != JSONObject.NULL ->
                if (method in supportedHostRequests) RpcEnvelopeKind.HostRequest
                else RpcEnvelopeKind.UnsupportedHostRequest
            method == "serverRequest/resolved" -> RpcEnvelopeKind.RequestResolved
            else -> RpcEnvelopeKind.Event
        }
    }
}
