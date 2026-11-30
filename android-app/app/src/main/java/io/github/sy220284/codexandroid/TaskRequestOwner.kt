package io.github.sy220284.codexandroid

import org.json.JSONObject
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Immutable ownership of an admitted task; never silently move it to a new account or core. */
internal data class TaskRequestOwner(val epoch: Long, val account: Long) {
    fun matches(currentEpoch: Long?, currentAccount: Long): Boolean =
        currentEpoch == epoch && currentAccount == account

    fun current(vm: CodexViewModel): Boolean =
        matches(vm.bridge.connectedSession.value, vm.catalogWarmup.accountRevision.value)

    fun requireCurrent(vm: CodexViewModel) {
        check(current(vm)) { "操作所属连接或账号已变化，请核对原任务后重试" }
    }

    suspend fun request(vm: CodexViewModel, method: String, params: JSONObject? = null): JSONObject {
        return guarded({ current(vm) }) {
            vm.bridge.request(method, params, expectedSession = epoch, sendPermit = { current(vm) })
        }
    }

    suspend fun request(vm: CodexViewModel, method: String, params: JSONObject?, timeoutMillis: Long?,
        additionalPermit: () -> Boolean = { true }): JSONObject =
        guarded({ current(vm) && additionalPermit() }) {
            vm.bridge.request(method, params, timeoutMillis = timeoutMillis,
                expectedSession = epoch, sendPermit = { current(vm) && additionalPermit() })
        }

    internal suspend fun <T> guarded(isCurrent: () -> Boolean, execute: suspend () -> T): T {
        currentCoroutineContext().ensureActive()
        check(isCurrent()) { "操作所属连接或账号已变化，请核对原任务后重试" }
        val response = try { execute() } catch (revoked: RpcWriteRevoked) {
            check(isCurrent()) { "操作所属连接或账号已变化，请核对原任务后重试" }
            throw revoked
        }
        currentCoroutineContext().ensureActive()
        check(isCurrent()) { "操作所属连接或账号已变化，请核对原任务后重试" }
        return response
    }
}

/** Immutable destination of one admitted business operation.
 * Account and core ownership come from [owner]; the remaining fields prevent
 * a delayed operation from moving to another workspace, project, thread or
 * remote execution environment while it is suspended. */
internal data class TaskOperationIdentity(
    val owner: TaskRequestOwner,
    val workspace: String,
    val projectId: String?,
    val threadId: String?,
    val environment: String?,
    val conversationEpoch: Long
) {
    fun matches(currentEpoch: Long?, currentAccount: Long, currentConversationEpoch: Long,
        currentWorkspace: String,
        currentProjectId: String?, currentThreadId: String?, currentEnvironment: String?): Boolean =
        owner.matches(currentEpoch, currentAccount) && conversationEpoch == currentConversationEpoch &&
            workspace == currentWorkspace &&
            projectId == currentProjectId && threadId == currentThreadId &&
            environment == currentEnvironment

    fun current(vm: CodexViewModel): Boolean = matches(
        vm.bridge.connectedSession.value,
        vm.catalogWarmup.accountRevision.value,
        vm.timelineEpoch,
        vm.activeWorkspace.value,
        vm.activeProjectId.value,
        vm.activeThread.value,
        taskEnvironmentKey(vm.remoteBindings.forThread(threadId))
    )

    fun requireCurrent(vm: CodexViewModel) {
        check(current(vm)) { "操作所属账号、连接、工作区、会话或执行环境已变化，请重新确认" }
    }

    suspend fun request(vm: CodexViewModel, method: String, params: JSONObject? = null): JSONObject {
        requireCurrent(vm)
        return owner.request(vm, method, params, timeoutMillis = null,
            additionalPermit = { current(vm) })
            .also { requireCurrent(vm) }
    }
}

internal fun taskEnvironmentKey(binding: RemoteExecutionBinding?): String? = binding?.let {
    listOf(it.id, it.endpoint, it.cwd).joinToString("|")
}

internal fun CodexViewModel.captureTaskOperation(): TaskOperationIdentity? {
    val owner = captureTaskOwner() ?: return null
    val thread = activeThread.value
    return TaskOperationIdentity(owner, activeWorkspace.value, activeProjectId.value, thread,
        taskEnvironmentKey(remoteBindings.forThread(thread)), timelineEpoch)
}

internal fun CodexViewModel.captureTaskOwner(): TaskRequestOwner? =
    bridge.connectedSession.value?.let { TaskRequestOwner(it, catalogWarmup.accountRevision.value) }

/** Captured once for a multi-request capability operation, inherited by nested suspend calls. */
internal class CapabilityRequestOwner(val owner: TaskRequestOwner) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<CapabilityRequestOwner>
}
