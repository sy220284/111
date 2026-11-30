package io.github.sy220284.codexandroid

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.cancel
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

data class ServerPrompt(val id: Any, val method: String, val params: JSONObject, internal val connectionSession: Long? = null)

internal class RpcWriteRevoked : CancellationException("待发送数据的许可已撤销")
internal const val CORE_SESSION_FIELD = "_androidCoreSession"
sealed interface EngineStatus {
    data object Starting : EngineStatus
    data object Connected : EngineStatus
    data class Unavailable(val reason: String, val recoverable: Boolean = true) : EngineStatus
}

private class CoreStartupRejected(message: String) : IllegalStateException(message)

/** Official Codex app-server uses newline-delimited JSON-RPC without the jsonrpc field. */
class CodexConnection internal constructor(private val appContext: Context,
    private val startChild: (ProcessBuilder) -> Process) {
    constructor(appContext: Context) : this(appContext, { it.start() })
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val writeScheduler = RpcWriteScheduler()
    private val requestPriorities = mutableMapOf<Long, RpcPriority>()
    private val userRequestIds = mutableSetOf<Long>()
    private var retirementCompletion: CompletableDeferred<Unit>? = null
    private val lifecycleMutex = Mutex()
    private val ownership = CoreSessionOwnership()
    private val sequence = AtomicLong(1)
    private val waiting = ConcurrentHashMap<Long, CompletableDeferred<JSONObject>>()
    private val terminalStreams = ConcurrentHashMap<Pair<Long, String>, Channel<JSONObject>>()
    /** Live wire requests, including direct calls from settings, session recovery and terminal. */
    internal val activeRpcRequests = MutableStateFlow<Set<Long>>(emptySet())
    private val userRequestState = MutableStateFlow(0)
    internal val userRpcRequests = userRequestState.asStateFlow()
    private val writingState = MutableStateFlow(false)
    internal val writing = writingState.asStateFlow()
    private val retirementState = MutableStateFlow(false)
    internal val retirementBusy = retirementState.asStateFlow()
    @Volatile private var process: Process? = null
    @Volatile private var wire: RpcProcessChannel? = null
    private val disposed = AtomicBoolean(false)
    private val shutdownHook = Thread({ close() }, "codex-native-process-cleanup")

    init {
        Runtime.getRuntime().addShutdownHook(shutdownHook)
    }

    val status = MutableStateFlow<EngineStatus>(EngineStatus.Starting)
    private val connectedSessionState = MutableStateFlow<Long?>(null)
    internal val connectedSession = connectedSessionState.asStateFlow()
    private val eventBuffer = RpcEventBuffer.create()
    val events = eventBuffer.filter(::isCurrentEvent)
    internal fun isCurrentEvent(message: JSONObject): Boolean =
        ownership.owns(message.optLong(CORE_SESSION_FIELD, -1L))

    internal fun reserveRestart(): Boolean = synchronized(ownership) {
        ownership.reserveRestart(activeRpcRequests.value.size + if (writingState.value) 1 else 0, prompts.value.size)
    }
    internal fun releaseRestart() = ownership.releaseRestart()
    val prompts = MutableStateFlow<List<ServerPrompt>>(emptyList())
    private val promptSubmissions = PromptSubmissionGate()
    val recentStderr = MutableStateFlow<List<String>>(emptyList())
    private val runtimeUserAgentState = MutableStateFlow<String?>(null)
    internal val runtimeUserAgent = runtimeUserAgentState.asStateFlow()
    internal val domesticCredentials = MutableStateFlow(DomesticCredentialStatus())

    suspend fun connect() = lifecycleMutex.withLock {
        withContext(Dispatchers.IO) {
        val previousRetirement = synchronized(ownership) { retirementCompletion }
        if (previousRetirement != null) withTimeout(RpcScheduling.RETIRE_TIMEOUT_MS) { previousRetirement.await() }
        val epoch = synchronized(ownership) {
            check(!disposed.get()) { "运行核心连接所有者已释放" }
            if (status.value == EngineStatus.Connected) return@withContext
            check(!AppDataTransfer.state.value.busy && !AppDataTransfer.workspaceWriting.value) { "本机数据正在备份、恢复或写入工作区" }
            val token = ownership.begin()
            status.value = EngineStatus.Starting
            prompts.value = emptyList()
            recentStderr.value = emptyList()
            runtimeUserAgentState.value = null
            token
        }
        try {
            val path = File(appContext.applicationInfo.nativeLibraryDir, "libcodex_server.so")
            val codeModeHost = File(appContext.applicationInfo.nativeLibraryDir, "libcodex_code_mode_host.so")
            val home = File(appContext.filesDir, "codex-home").apply { mkdirs() }
            val temp = File(appContext.cacheDir, "codex-tmp").apply { mkdirs() }
            val builder = ProcessBuilder(path.absolutePath, "--listen", "stdio://")
            builder.environment().apply {
                put("HOME", appContext.filesDir.absolutePath)
                put("CODEX_HOME", home.absolutePath)
                put("TMPDIR", temp.absolutePath)
                put("PATH", "/system/bin:/system/xbin")
                // Native CLI helpers may link against the NDK C++ runtime packaged
                // next to the executable in the APK's extracted native library dir.
                put("LD_LIBRARY_PATH", appContext.applicationInfo.nativeLibraryDir)
                put("TERM", "xterm-256color")
            }
            builder.directory(WorkspaceStorage.root(appContext))
            McpAgentSkillInstaller.install(appContext, home)
            if (!path.isFile) throw CoreStartupRejected("APK 中未找到当前设备 ABI 的 Codex 运行核心，请检查发布包。")
            if (!codeModeHost.isFile) throw CoreStartupRejected(
                "APK 缺少当前设备 ABI 的 Code Mode Host，请安装包含完整运行组件的版本。")
            val toolsDir = NativeToolInstaller.prepare(appContext)
            DeveloperRuntime.configure(appContext, toolsDir, builder.environment())
            val credentialBootstrap = DomesticProviderCredentials.bootstrap(appContext)
            val providerBootstrap = credentialBootstrap.bytes
            val (child, channel) = try {
                synchronized(ownership) {
                    check(ownership.owns(epoch)) { "内核启动已取消" }
                    domesticCredentials.value = credentialBootstrap.status.copy(loaded = emptySet())
                }
                if (providerBootstrap != null) builder.command().add("--android-provider-bootstrap")
                val child = startChild(builder)
                val channel = try { RpcProcessChannel(child) } catch (failure: Exception) {
                    // Keep the child attached for the same retirement path even if pipe setup fails.
                    synchronized(ownership) { if (ownership.owns(epoch)) process = child }
                    if (!ownership.owns(epoch)) {
                        child.destroyForcibly()
                        child.waitFor()
                    }
                    throw failure
                }
                val attached = synchronized(ownership) {
                    if (!ownership.owns(epoch)) false else {
                        process = child
                        wire = channel
                        true
                    }
                }
                if (!attached) {
                    // Lifecycle mutex prevents a replacement while an unpublished
                    // child is being retired, including the slow-exit case.
                    if (!terminate(child, channel)) {
                        child.waitFor()
                        closeWriter(channel)
                    }
                    error("内核启动已取消")
                }
                if (providerBootstrap != null) {
                    // The bootstrap frame precedes JSON-RPC and belongs to this same child.
                    // Retire a blocked pipe using the same watchdog as ordinary writes.
                    val finished = AtomicBoolean(false)
                    val watchdog = scope.launch {
                        delay(RpcScheduling.WRITE_TIMEOUT_MS)
                        if (!finished.get()) retireSession(epoch, "模型凭据启动通道写入超时")
                    }
                    try {
                        channel.sendBootstrap(providerBootstrap) { ownership.owns(epoch) }
                    } finally {
                        finished.set(true)
                        watchdog.cancel()
                    }
                }
                child to channel
            } finally { providerBootstrap?.fill(0) }
            scope.launch { listen(epoch, child, channel) }
            scope.launch {
                val exitCode = child.waitFor()
                retireSession(epoch, "Codex 运行核心已退出，退出码 $exitCode")
            }
            scope.launch {
                try {
                    child.errorStream.bufferedReader().use { stream ->
                        // Drain stderr to avoid a blocked child; keep diagnostics only in local memory.
                        while (true) {
                            val line = stream.readLine() ?: break
                            val accepted = synchronized(ownership) {
                                if (!ownership.owns(epoch)) false else {
                                    recentStderr.value = (recentStderr.value + StderrSanitizer.redact(line.take(350))).takeLast(16)
                                    true
                                }
                            }
                            if (!accepted) break
                        }
                    }
                } catch (failure: IOException) {
                    // Destroying a child closes its pipes from another thread; readLine then
                    // raises InterruptedIOException on Android. It is a completed shutdown.
                    // A failure while this child is still owned is a real connection fault.
                    retireSession(epoch, "Codex 错误输出通道读取失败：" +
                        (failure.message ?: failure.javaClass.simpleName))
                }
            }
            @Suppress("DEPRECATION")
            val clientVersion = requireNotNull(appContext.packageManager
                .getPackageInfo(appContext.packageName, 0).versionName)
            val info = JSONObject().put("name", "codex_android")
                .put("title", "Codex Android").put("version", clientVersion)
            val capabilities = JSONObject().put("experimentalApi", true).put("requiredHumanApproval", true)
            val initialization = requestForSession("initialize", JSONObject().put("clientInfo", info)
                .put("capabilities", capabilities), 45_000, epoch, null)
            write(epoch, JSONObject().put("method", "initialized").put("params", JSONObject()), priority = RpcPriority.Control)
            synchronized(ownership) {
                check(child.isAlive && ownership.markReady(epoch)) { "Codex 核心在初始化后已退出" }
                domesticCredentials.value = credentialBootstrap.status
                runtimeUserAgentState.value = initialization.optString("userAgent")
                    .takeIf { it.isNotBlank() }
                connectedSessionState.value = epoch
                status.value = EngineStatus.Connected
            }
        } catch (failure: Exception) {
            retireSession(epoch, failure.message ?: "Codex 内核启动失败", recoverable = failure !is CoreStartupRejected)
            throw failure
        }
        }
    }

    private suspend fun listen(epoch: Long, child: Process, channel: RpcProcessChannel) =
        withContext(Dispatchers.IO) {
            // Short notification bursts are buffered independently of replies and host
            // requests. At saturation, let the consumer drain without losing events.
            val notifications = Channel<JSONObject>(RpcScheduling.EVENT_CAPACITY)
            val delivery = scope.launch {
                for (message in notifications) publish(epoch, message)
            }
            suspend fun enqueue(message: JSONObject) = RpcEventBuffer.enqueue(notifications, message)
            var reportedStdoutDiagnostic = false
            try {
                channel.readFrames(onNonProtocolLine = {
                    if (!reportedStdoutDiagnostic) {
                        reportedStdoutDiagnostic = true
                        android.util.Log.w("CodexConnection", "已跳过内核标准输出中的非协议诊断行")
                    }
                }) { message ->
                    if (!ownership.owns(epoch)) return@readFrames
                    val id = message.opt("id")
                    val method = message.optString("method")
                    when (RpcEnvelopeRouter.classify(message)) {
                        RpcEnvelopeKind.Response -> synchronized(ownership) {
                            if (ownership.owns(epoch)) waiting.remove((id as Number).toLong())?.complete(message)
                        }
                        RpcEnvelopeKind.MalformedResponse -> {
                            throw IllegalStateException("内核响应缺少有效的数字请求编号")
                        }
                        RpcEnvelopeKind.HostRequest -> synchronized(ownership) {
                            if (ownership.owns(epoch)) prompts.value = prompts.value + ServerPrompt(
                                id, method, message.optJSONObject("params") ?: JSONObject(), epoch)
                        }
                        RpcEnvelopeKind.UnsupportedHostRequest -> {
                            write(epoch, JSONObject().put("id", id).put("error",
                                JSONObject().put("code", -32601)
                                    .put("message", RpcEnvelopeRouter.unsupportedReason(method))))
                            enqueue(JSONObject().put("method", "local/unsupportedServerRequest")
                                .put("params", JSONObject().put("method", method)
                                    .put("reason", RpcEnvelopeRouter.unsupportedReason(method))))
                        }
                        RpcEnvelopeKind.RequestResolved -> {
                            synchronized(ownership) {
                                if (ownership.owns(epoch)) {
                                    val resolved = message.optJSONObject("params")?.opt("requestId")
                                    prompts.value = prompts.value.filterNot { it.id.toString() == resolved.toString() }
                                }
                            }
                            enqueue(message)
                        }
                        RpcEnvelopeKind.Event -> {
                            val params = if (method == "command/exec/outputDelta") message.optJSONObject("params") else null
                            val stream = params?.let { terminalStreams[epoch to it.optString("processId")] }
                            if (params != null && stream != null) {
                                try {
                                    RpcEventBuffer.enqueue(stream, params)
                                } catch (_: ClosedSendChannelException) {
                                    // The command owner cancelled after the reader found its channel.
                                }
                            } else enqueue(message)
                        }
                    }
                }
                if (ownership.owns(epoch)) {
                    val code = child.takeIf { !it.isAlive }?.runCatching { exitValue() }?.getOrNull()
                    retireSession(epoch, "Codex 标准输出通道已关闭" + (if (code == null) "" else "，退出码 $code"))
                }
            } catch (error: Exception) {
                retireSession(epoch, "协议连接中断：" + (error.message ?: "未知错误"))
                if (error is CancellationException) throw error
            } finally {
                notifications.cancel()
                delivery.cancel()
            }
        }

    private suspend fun publish(epoch: Long, message: JSONObject) {
        if (ownership.owns(epoch)) eventBuffer.emit(message.put(CORE_SESSION_FIELD, epoch))
    }

    // Caller holds the ownership monitor. No new request can register in the retired session.
    private fun failWaiting(reason: String) {
        val pending = waiting.values.toList()
        waiting.clear()
        pending.forEach { it.completeExceptionally(IllegalStateException(reason)) }
    }

    suspend fun request(
        method: String,
        params: JSONObject? = JSONObject(),
        timeoutMillis: Long? = when (method) {
            "thread/read", "thread/resume", "app/list", "app/installed", "plugin/list", "plugin/installed", "modelProvider/model/verify" -> 120_000L
            else -> 45_000L
        },
        sendPermit: (() -> Boolean)? = null,
        expectedSession: Long? = null,
        onRequestId: ((Long) -> Unit)? = null
    ): JSONObject = requestForSession(method, params, timeoutMillis, null, sendPermit, expectedSession, onRequestId)

    /** The native command sends every output delta before its exit response.
     * Drain that command's buffered output before publishing its exit to the caller. */
    internal suspend fun requestTerminalCommand(
        params: JSONObject, expectedSession: Long, sendPermit: () -> Boolean,
        onOutput: suspend (JSONObject) -> Unit
    ): JSONObject = coroutineScope {
        val key = expectedSession to params.getString("processId")
        val stream = Channel<JSONObject>(RpcEventBuffer.CAPACITY)
        check(terminalStreams.putIfAbsent(key, stream) == null) { "终端命令输出已被接管" }
        val collector = launch { for (output in stream) onOutput(output) }
        try {
            request("command/exec", params, timeoutMillis = null,
                expectedSession = expectedSession, sendPermit = sendPermit)
        } finally {
            terminalStreams.remove(key, stream)
            stream.close()
            collector.join()
        }
    }

    private suspend fun requestForSession(
        method: String, params: JSONObject?, timeoutMillis: Long?, startupEpoch: Long?,
        sendPermit: (() -> Boolean)?, expectedSession: Long? = null,
        onRequestId: ((Long) -> Unit)? = null
    ): JSONObject {
        ProtocolDirectionPolicy.requireClientSend(method)
        val id = sequence.getAndIncrement()
        val deferred = CompletableDeferred<JSONObject>()
        val epoch = synchronized(ownership) {
            val token = ownership.current() ?: error("Codex 内核尚未连接")
            check(expectedSession == null || expectedSession == token) { "操作所属内核已切换，请刷新状态" }
            check(if (startupEpoch == null) ownership.acceptsUserRequest() else startupEpoch == token) {
                "运行核心正在连接或重启，请完成后重试"
            }
            check(startupEpoch != null || (!AppDataTransfer.state.value.busy && !AppDataTransfer.workspaceWriting.value)) { "本机数据正在备份、恢复或写入工作区" }
            val priority = RpcScheduling.priority(method)
            registerRequest(id, priority, userOwned = startupEpoch == null && priority != RpcPriority.Background)
            waiting[id] = deferred
            token
        }
        try {
            onRequestId?.invoke(id)
            suspend fun exchange(): JSONObject {
                write(epoch, RpcWireRequest.envelope(method, id, params), sendPermit,
                    priority = RpcScheduling.priority(method))
                val response = deferred.await()
                check(ownership.owns(epoch)) { "运行核心已切换，请刷新状态" }
                return RpcResponseContract.requireResult(method, response)
            }
            // The deadline covers queue, physical write and response. Explicit
            // long-running commands still have a separate bounded writer deadline.
            return if (timeoutMillis == null) exchange() else withTimeout(timeoutMillis) { exchange() }
        } finally {
            synchronized(ownership) {
                waiting.remove(id)
                unregisterRequest(id)
            }
        }
    }

    suspend fun notify(method: String, params: JSONObject = JSONObject()) {
        ProtocolDirectionPolicy.requireClientSend(method)
        writeOneWay(JSONObject().put("method", method).put("params", params))
    }

    suspend fun answer(prompt: ServerPrompt, result: JSONObject, sendPermit: (() -> Boolean)? = null) {
        writeOneWay(JSONObject().put("id", prompt.id).put("result", result), prompt, sendPermit)
    }

    /** Notifications and approvals occupy the same admission boundary as requests. */
    private suspend fun writeOneWay(message: JSONObject, prompt: ServerPrompt? = null,
        sendPermit: (() -> Boolean)? = null) {
        val id = sequence.getAndIncrement()
        val epoch = synchronized(ownership) {
            check(ownership.acceptsUserRequest()) { "运行核心正在连接或重启" }
            check(!AppDataTransfer.state.value.busy && !AppDataTransfer.workspaceWriting.value) { "本机数据正在备份、恢复或写入工作区" }
            val token = ownership.current() ?: error("Codex 内核尚未连接")
            if (prompt != null) {
                check(prompt.connectionSession == token && prompts.value.contains(prompt)) {
                    "审批已过期，请刷新当前状态"
                }
            }
            if (prompt != null) check(promptSubmissions.claim(token, prompt.id)) { "该审批正在提交，请等待结果" }
            try {
                registerRequest(id, RpcPriority.Control, userOwned = true)
            } catch (failure: Exception) {
                if (prompt != null) promptSubmissions.release(token, prompt.id)
                throw failure
            }
            token
        }
        try {
            write(epoch, message, permit = {
                (prompt == null || prompts.value.contains(prompt)) && (sendPermit?.invoke() != false)
            },
                requireReady = true, priority = RpcPriority.Control,
                onWritten = {
                    if (prompt != null) synchronized(ownership) {
                        if (ownership.owns(epoch)) prompts.value = prompts.value.filterNot { it.id == prompt.id }
                    }
                },
                onFinished = { if (prompt != null) promptSubmissions.release(epoch, prompt.id) })
        } finally {
            synchronized(ownership) { unregisterRequest(id) }
        }
    }

    // All callers hold ownership, including one-way approvals.
    private fun registerRequest(id: Long, priority: RpcPriority, userOwned: Boolean) {
        check(requestPriorities.values.count { it == priority } < RpcScheduling.limit(priority)) {
            "同类运行请求过多，请等待已有操作完成"
        }
        requestPriorities[id] = priority
        if (userOwned) userRequestIds.add(id)
        userRequestState.value = userRequestIds.size
        activeRpcRequests.update { it + id }
    }

    private fun unregisterRequest(id: Long) {
        requestPriorities.remove(id)
        userRequestIds.remove(id)
        userRequestState.value = userRequestIds.size
        activeRpcRequests.update { it - id }
    }

    private suspend fun write(epoch: Long, message: JSONObject, permit: (() -> Boolean)? = null,
        requireReady: Boolean = false, priority: RpcPriority = RpcPriority.Control,
        onWritten: () -> Unit = {}, onFinished: () -> Unit = {}) {
        // The independent IO job owns the physical writer until the blocking
        // flush returns. Caller cancellation cannot release a still-active pipe.
        val task = scope.async {
            writeScheduler.run(priority) {
                val channel = synchronized(ownership) {
                    check(ownership.owns(epoch) && (!requireReady || ownership.acceptsUserRequest())) {
                        "运行核心已切换或正在重启"
                    }
                    (wire ?: error("Codex 内核尚未连接")).also { writingState.value = true }
                }
                val finished = AtomicBoolean(false)
                val watchdog = scope.launch {
                    delay(RpcScheduling.WRITE_TIMEOUT_MS)
                    if (!finished.get()) retireSession(epoch, "内核输入管道写入超时，正在恢复连接")
                }
                try {
                    channel.send(message) {
                        check(ownership.owns(epoch) && (!requireReady || ownership.acceptsUserRequest())) {
                            "运行核心已切换或正在重启"
                        }
                        permit?.invoke() != false
                    }
                    onWritten()
                } catch (failure: IOException) {
                    retireSession(epoch, "内核输入管道中断：" + (failure.message ?: "写入失败"))
                    throw failure
                } finally {
                    finished.set(true)
                    watchdog.cancel()
                    synchronized(ownership) { writingState.value = false }
                }
            }
        }
        task.invokeOnCompletion { onFinished() }
        try {
            withTimeout(RpcScheduling.WRITE_TIMEOUT_MS) { task.await() }
        } finally {
            if (!task.isCompleted) task.cancel()
        }
    }

    private fun terminate(child: Process?, channel: RpcProcessChannel?): Boolean {
        child?.destroy()
        if (child != null && !child.waitFor(400, TimeUnit.MILLISECONDS)) {
            child.destroyForcibly()
            if (!child.waitFor(RpcScheduling.RETIRE_TIMEOUT_MS, TimeUnit.MILLISECONDS)) return false
        }
        closeWriter(channel)
        return true
    }

    private fun closeWriter(channel: RpcProcessChannel?) {
        try { channel?.closeWriter() }
        catch (failure: IOException) {
            android.util.Log.w("CodexConnection", "关闭内核输入流失败", failure)
        }
    }

    private fun retireSession(epoch: Long, reason: String, reservedRestart: Boolean = false,
        canClose: (() -> Boolean)? = null, recoverable: Boolean = true): Boolean {
        val retired = synchronized(ownership) {
            if (canClose?.invoke() == false) return false
            if (reservedRestart && !ownership.canRetireReserved(activeRpcRequests.value.size + if (writingState.value) 1 else 0, prompts.value.size)) return false
            val token = ownership.retire(epoch) ?: return false
            retirementState.value = true
            retirementCompletion = CompletableDeferred()
            val child = process
            val channel = wire
            process = null
            wire = null
            failWaiting(reason)
            prompts.value = emptyList()
            // Keep the bounded, sanitized output of the last attempt available for diagnosis
            // until the next actual startup clears it. Late events still fail the epoch gate.
            runtimeUserAgentState.value = null
            // Immediately show fault, but keep the old epoch until exit is proven.
            status.value = EngineStatus.Unavailable(reason, recoverable)
            Triple(token, child, channel)
        }
        fun complete() = synchronized(ownership) {
            if (ownership.completeRetirement(retired.first)) {
                domesticCredentials.value = domesticCredentials.value.copy(loaded = emptySet())
                connectedSessionState.value = null
                retirementState.value = false
                val completion = retirementCompletion
                retirementCompletion = null
                completion?.complete(Unit)
            }
        }
        val terminated = try {
            terminate(retired.second, retired.third)
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            android.util.Log.w("CodexConnection", "等待旧内核退出被中断，将继续回收", failure)
            false
        }
        if (terminated) complete()
        else {
            status.value = EngineStatus.Unavailable("旧内核尚未退出，请等待进程回收", recoverable)
            scope.launch {
                // This wait owns only the retired child. A replacement must wait
                // for the same completion signal and cannot overlap it.
                retired.second?.let { child ->
                    if (child.isAlive) child.destroyForcibly()
                    child.waitFor()
                }
                closeWriter(retired.third)
                complete()
            }
        }
        return true
    }

    internal suspend fun closeForRestart(canClose: () -> Boolean) {
        val epoch = synchronized(ownership) {
            check(ownership.canRetireReserved(activeRpcRequests.value.size + if (writingState.value) 1 else 0, prompts.value.size)) {
                "重启前出现了新请求或审批，已取消重启"
            }
            ownership.current()
        } ?: return
        check(retireSession(epoch, "连接已关闭", reservedRestart = true, canClose = canClose)) {
            "重启前出现了新请求或审批，已取消重启"
        }
        // Retirement may continue after the bounded terminate() attempt. The caller
        // must not change/delete credentials or start a successor before actual exit.
        val completion = synchronized(ownership) { retirementCompletion }
        if (completion != null) {
            check(withTimeoutOrNull(RpcScheduling.RETIRE_TIMEOUT_MS) {
                completion.await()
                true
            } == true) { "旧内核尚未退出，已取消本次重启或凭据变更，请等待进程回收" }
        }
    }

    /** Check and claim a local data operation before any new RPC can register. */
    internal fun runIfIdle(allowed: () -> Boolean, action: () -> Unit): Boolean = synchronized(ownership) {
        if (!ownership.canStartMaintenance() || activeRpcRequests.value.isNotEmpty() || writingState.value || !allowed()) false
        else { action(); true }
    }

    /** Background idle release uses the same admission boundary as an explicit restart. */
    internal fun closeIfIdle(canClose: () -> Boolean): Boolean {
        val epoch = synchronized(ownership) {
            if (!canClose()) return false
            val token = ownership.current() ?: return false
            if (!ownership.reserveRestart(activeRpcRequests.value.size + if (writingState.value) 1 else 0, prompts.value.size)) return false
            token
        }
        try {
            return retireSession(epoch, "后台空闲内核已释放", reservedRestart = true, canClose = canClose)
        } finally {
            ownership.releaseRestart()
        }
    }

    /** Permanently release the process-scoped owner; ordinary retirement can still reconnect. */
    internal fun dispose() {
        if (!disposed.compareAndSet(false, true)) return
        Runtime.getRuntime().removeShutdownHook(shutdownHook)
        scope.launch {
            try {
                close()
                // A child can still be getting attached while an earlier connect is unwinding.
                lifecycleMutex.withLock { }
                synchronized(ownership) { retirementCompletion }?.await()
            } finally {
                scope.cancel()
            }
        }
    }

    fun close() {
        val epoch = ownership.current() ?: return
        retireSession(epoch, "连接已关闭")
    }
}
