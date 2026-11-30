package io.github.sy220284.codexandroid

import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/** Select a bounded set of ordinary workspace files before any destination is created. */
internal object RemoteBatchPlan {
    const val MAX_FILES = RemoteTransferPool.MAX_FILES
    fun paths(binding: RemoteExecutionBinding, targets: List<String>): List<RemoteFileDelivery.Selection> {
        require(targets.size in 1..MAX_FILES) { "一次最多选择 $MAX_FILES 个文件" }
        val paths = targets.map { RemoteFileDelivery.selection(binding, it) }
        val windows = binding.cwd.startsWith("\\\\") || binding.cwd.getOrNull(1) == ':'
        require(paths.map { if (windows) it.relative.lowercase(Locale.ROOT) else it.relative }.distinct().size == paths.size) {
            "同一文件不能重复选择"
        }
        require(paths.map { it.filename.lowercase(Locale.ROOT) }.distinct().size == paths.size) {
            "所选文件存在同名项，请分开下载"
        }
        return paths
    }
}

/** A batch shares one user-selected SAF directory, never overwrites an existing
 * document, and publishes success for each independently read-back verified file.
 * Stage and save one at a time so even a file using the full shared quota works. */
@Composable
internal fun NativeRemoteBatchDeliveryDialog(vm: CodexViewModel, requests: List<RemoteDeliveryRequest>,
    onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val resolver = context.contentResolver
    var operation by remember(requests) { mutableStateOf<Job?>(null) }
    var busy by remember(requests) { mutableStateOf(false) }
    var picking by remember(requests) { mutableStateOf(false) }
    var status by remember(requests) { mutableStateOf(emptyMap<String, String>()) }
    var verified by remember(requests) { mutableStateOf(emptySet<String>()) }
    var error by remember(requests) { mutableStateOf<String?>(null) }
    val session by vm.bridge.connectedSession.collectAsStateWithLifecycle()
    val revision by vm.catalogWarmup.accountRevision.collectAsStateWithLifecycle()
    val thread by vm.activeThread.collectAsStateWithLifecycle()
    val switching by vm.threadSwitching.collectAsStateWithLifecycle()
    fun owns() = requests.isNotEmpty() && requests.all { it.owns(vm) }
    DisposableEffect(requests) { onDispose { operation?.cancel() } }
    LaunchedEffect(session, revision, thread, switching) {
        if (!owns()) operation?.cancel()
    }
    val choose = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { directory ->
        picking = false
        if (directory == null) return@rememberLauncherForActivityResult
        if (!owns()) { error = "交付授权已变化，请重新选择文件"; return@rememberLauncherForActivityResult }
        busy = true
        error = null
        operation = scope.launch {
            try {
                val parent = DocumentsContract.buildDocumentUriUsingTree(directory, DocumentsContract.getTreeDocumentId(directory))
                for (request in requests.filterNot { it.target in verified }) {
                    check(owns()) { "交付授权已变化" }
                    status = status + (request.target to "正在读取")
                    var destination: Uri? = null
                    var complete = false
                    var handedOff = false
                    try {
                        RemoteFileDelivery.load(vm, request.thread, request.binding, request.target,
                            request.epoch, request.revision, context.cacheDir) { received, total ->
                            status = status + (request.target to "读取 $received / $total 字节")
                        }.use { payload ->
                            check(owns()) { "交付授权已变化" }
                            // createDocument creates a new child (the provider may rename to avoid
                            // collisions); never open a pre-existing document for replacement.
                            withContext(Dispatchers.IO) {
                                check(owns()) { "交付授权已变化" }
                                destination = requireNotNull(DocumentsContract.createDocument(resolver, parent,
                                    "application/octet-stream", payload.name)) { "无法创建目标文件" }
                            }
                            val uri = requireNotNull(destination)
                            status = status + (request.target to "正在保存与回读校验")
                            handedOff = true
                            RemoteFileDelivery.save(vm, resolver, uri, payload,
                                onVerified = { count -> status = status + (request.target to "校验 $count / ${payload.size} 字节") },
                                onCommitted = {
                                    complete = true
                                    verified = verified + request.target
                                    status = status + (request.target to "已保存 · 回读校验通过")
                                })
                        }
                    } catch (cancel: CancellationException) {
                        if (!complete) status = status + (request.target to "已取消")
                        throw cancel
                    } catch (failure: Exception) {
                        if (!complete) status = status + (request.target to ("失败：" + (failure.message ?: "文件交付失败")))
                        if (!owns()) throw failure
                    } finally {
                        // Before save takes ownership of the newly created child, this caller
                        // owns cleanup, including cancellation on return from the IO dispatcher.
                        val incomplete = destination
                        if (!complete && !handedOff && incomplete != null) {
                            val removed = withContext(NonCancellable + Dispatchers.IO) {
                                VerifiedDocumentDelivery.discardNewDocument(resolver, incomplete)
                            }
                            if (!removed) status = status + (request.target to "未完成文件无法清除，请检查目标目录")
                        }
                    }
                }
            } catch (cancel: CancellationException) {
                error = "批量交付已停止，已验证的文件保留"
                throw cancel
            } catch (failure: Exception) {
                error = failure.message ?: "批量交付失败"
            } finally { busy = false }
        }
    }
    CodexDialogFrame(onDismissRequest = { if (!busy && !picking) onDismiss() },
        title = { Text("批量文件交付") },
        text = {
            Column(Modifier.fillMaxWidth().testTag("remote-batch-delivery"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("选择保存目录，逐项核对源文件、断点及保存后的字节。已验证文件不会重复下载。")
                Text("已验证 ${verified.size} / ${requests.size} 项")
                requests.forEach { request ->
                    Text(request.target)
                    Text(status[request.target] ?: "等待交付", color = Ink.muted)
                }
                if (!owns()) Text("会话已变化，不能继续交付", color = Ink.muted)
                error?.let { ErrorText(it) }
            }
        },
        confirmButton = {
            CodexTextAction(onClick = { picking = true; choose.launch(null) },
                enabled = !busy && !picking && owns() && verified.size < requests.size) {
                Text(if (status.isEmpty()) "选择保存目录" else "重试未完成文件")
            }
        },
        dismissButton = {
            CodexTextAction(onClick = { if (busy) operation?.cancel() else if (!picking) onDismiss() }) {
                Text(if (busy) "停止交付" else "关闭")
            }
        })
}
