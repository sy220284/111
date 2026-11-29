package io.github.sy220284.codexandroid

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject

/** Immutable login projection. A pending external authorization is still active work. */
internal data class AccountLoginState(
    val busy: Boolean = false,
    val id: String = "",
    val browserUrl: String = "",
    val deviceUrl: String = "",
    val deviceCode: String = ""
) {
    val protected: Boolean get() = busy || id.isNotBlank()
}

/** Narrow request port; the composition root captures the actual connection/account lease. */
internal class AccountLoginRequest(
    val current: () -> Boolean,
    val start: suspend (JSONObject) -> JSONObject,
    val cancel: suspend (JSONObject, () -> Boolean) -> JSONObject
)

/** Main-confined owner of login admission, receipt, completion and invalidation.
 * Credentials and the actual OAuth lifecycle remain owned by the native core.
 */
internal class AccountLoginController(
    private val scope: CoroutineScope,
    private val blocked: () -> Boolean,
    private val acquire: () -> AccountLoginRequest?,
    private val report: (String?) -> Unit,
    private val refreshAccount: () -> Unit
) {
    private val mutableState = MutableStateFlow(AccountLoginState())
    val state = mutableState.asStateFlow()
    private var generation = 0L
    private var starting = false
    private var activeRequest: AccountLoginRequest? = null
    // Controller state is Main-confined; the physical RPC writer is on IO.
    // Only this per-attempt atomic permit crosses that boundary.
    private var cancellationPermit: AtomicBoolean? = null
    // The response and notification travel through different native reader paths.
    // Keep completions received before the start receipt only until that receipt
    // reveals its actual login ID; never apply an unmatched completion.
    private val earlyCompletions = mutableMapOf<String, AccountLoginContract.Completion>()

    fun start(type: String) {
        require(type == "chatgpt" || type == "chatgptDeviceCode")
        if (state.value.protected || blocked()) {
            report("已有账号、配置、数据维护或核心切换操作，请完成当前操作后重试")
            return
        }
        val owner = acquire() ?: run {
            report("运行核心尚未连接")
            return
        }
        val token = ++generation
        starting = true
        activeRequest = owner
        earlyCompletions.clear()
        mutableState.value = AccountLoginState(busy = true)
        scope.launch {
            try {
                val response = owner.start(JSONObject().put("type", type))
                if (token != generation || !owner.current()) return@launch
                val next = if (type == "chatgptDeviceCode") {
                    val login = AccountLoginContract.device(response)
                    AccountLoginState(busy = true, id = login.id, deviceUrl = login.url, deviceCode = login.code)
                } else {
                    val login = AccountLoginContract.browser(response)
                    AccountLoginState(busy = true, id = login.id, browserUrl = login.url)
                }
                val completion = earlyCompletions[next.id]
                if (completion != null) applyCompletion(completion)
                else {
                    mutableState.value = next
                    report(null)
                }
            } catch (failure: Exception) {
                if (failure is CancellationException && failure !is TimeoutCancellationException) throw failure
                if (token == generation && owner.current()) report(failure.message ?: "无法发起本次登录")
            } finally {
                if (token == generation) {
                    starting = false
                    earlyCompletions.clear()
                    if (state.value.id.isBlank()) activeRequest = null
                    mutableState.value = state.value.copy(busy = false)
                }
            }
        }
    }

    fun cancel() {
        val snapshot = state.value
        if (snapshot.id.isBlank() || snapshot.busy) return
        // Cancel the admitted native login, never reacquire a different connection.
        val owner = activeRequest ?: error("授权状态缺少原始请求归属")
        if (!owner.current()) {
            connectionLost()
            report("运行核心已切换，请重新开始授权")
            return
        }
        val token = ++generation
        val permit = AtomicBoolean(true)
        cancellationPermit = permit
        mutableState.value = snapshot.copy(busy = true)
        scope.launch {
            try {
                fun owns() = token == generation && activeRequest === owner &&
                    owner.current() && state.value.id == snapshot.id
                val response = owner.cancel(JSONObject().put("loginId", snapshot.id)) { permit.get() && owner.current() }
                if (owns()) {
                    val status = AccountLoginContract.cancel(response)
                    activeRequest = null
                    mutableState.value = AccountLoginState(busy = true)
                    report(null)
                    // NotFound means the native attempt is absent, not that it
                    // was canceled. Re-read account authority after a possible completion.
                    if (status == AccountLoginContract.CancelStatus.NotFound) refreshAccount()
                }
            } catch (failure: Exception) {
                if (failure is CancellationException && failure !is TimeoutCancellationException) throw failure
                if (token == generation && owner.current() && state.value.id == snapshot.id)
                    report(failure.message ?: "无法取消这次登录")
            } finally {
                permit.set(false)
                if (cancellationPermit === permit) cancellationPermit = null
                if (token == generation) mutableState.value = state.value.copy(busy = false)
            }
        }
    }

    fun completed(params: JSONObject) {
        if (activeRequest?.current() != true) return
        val id = params.optString("loginId").takeIf { !params.isNull("loginId") && it.isNotBlank() } ?: return
        val completion = AccountLoginContract.completion(params, id) ?: return
        if (id == state.value.id) applyCompletion(completion)
        else if (starting) earlyCompletions[id] = completion
    }

    private fun applyCompletion(completion: AccountLoginContract.Completion) {
        // Keep an in-flight start/cancel protected until its RPC actually finishes.
        revokeCancellation()
        activeRequest = null
        mutableState.value = AccountLoginState(busy = state.value.busy)
        if (completion.success) report(null)
        else {
            report(completion.error.ifBlank { "登录未成功，请重新开始授权" })
            refreshAccount()
        }
    }

    private fun revokeCancellation() {
        cancellationPermit?.set(false)
        cancellationPermit = null
    }

    fun connectionLost() {
        revokeCancellation()
        generation++
        starting = false
        activeRequest = null
        earlyCompletions.clear()
        mutableState.value = AccountLoginState()
    }
}
