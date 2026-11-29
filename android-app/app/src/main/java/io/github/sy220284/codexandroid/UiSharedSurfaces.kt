package io.github.sy220284.codexandroid

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.json.JSONObject

/**
 * 短选择锚定触发按钮，复杂操作进入页面，风险操作居中确认。
 * 状态与附件使用适合内容的窗口；调用和结果复用真实 ViewModel。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EngineStatusSheet(
    vm: CodexViewModel, onDismiss: () -> Unit, navigate: (String) -> Unit
) {
    val status by vm.bridge.status.collectAsStateWithLifecycle()
    val terminalRunning by vm.terminalSession.collectProjection { it.running }
    val retirement by vm.bridge.retirementBusy.collectAsStateWithLifecycle()
    val retry by vm.recoveryDelayMs.collectAsStateWithLifecycle()
    val restarting by vm.connectionRestarter.busy.collectAsStateWithLifecycle()
    CodexDetailSheet(title = "运行状态", onDismiss = onDismiss) {
        val label = RuntimeStatusPresentation.label(status, retirement, restarting, retry)
        StatusPill(label, tone = if (status == EngineStatus.Connected) StatusTone.Success else StatusTone.Warning)
        if (retirement || restarting || status == EngineStatus.Starting || (status is EngineStatus.Unavailable && retry != null)) {
            AtlasOperationProgress(RuntimeStatusPresentation.detail(status, retirement, restarting, retry))
        } else if (status is EngineStatus.Unavailable) {
            AtlasFieldFeedback(PresentationPolicy.readableError((status as EngineStatus.Unavailable).reason), isError = true)
        }
        if (status != EngineStatus.Connected) {
            AtlasSettingsActionRow("重新连接本机内核", "保持当前会话和草稿", CodexGlyph.Retry,
                onClick = { onDismiss(); vm.connectionRestarter.reconnect() },
                enabled = RuntimeStatusPresentation.canReconnect(status, retirement, restarting), outlined = false)
        }
        if (terminalRunning) {
            AtlasSettingsActionRow("查看正在运行的终端", "返回命令执行现场", CodexGlyph.Terminal,
                onClick = { onDismiss(); navigate("terminal") }, outlined = false)
        }
        AtlasSettingsActionRow("查看诊断和日志", "检查内核及连接状态", CodexGlyph.Troubleshoot,
            onClick = { onDismiss(); navigate("diagnostics") }, outlined = false)
    }
}

@Composable
fun ModelChoiceSurface(vm: CodexViewModel, anchored: Boolean = false, onDismiss: () -> Unit) {
    val task by vm.conversationState.collectProjection { Triple(it.threadId, it.workspace, it.remote) }
    val (active, workspace, remote) = task
    val threadProvider by vm.activeModelProvider.collectAsStateWithLifecycle()
    val agentWorkspace by vm.agentDraftWorkspace.collectAsStateWithLifecycle()
    val owner = when {
        active == null && remote != null -> vm.composerOwner(active, workspace)
        active == null && agentWorkspace == workspace -> ThreadComposerDrafts.agentKey(workspace)
        else -> ThreadComposerDrafts.key(active, workspace)
    }
    val drafts by vm.composerDrafts.collectEntries(owner)
    val options = drafts[owner]?.options ?: ComposerTaskOptions()
    val providerData by vm.data.collectEntries("providers", "config", "composerThread:$active")
    val defaultProvider = ComposerProviderScope.provider(providerData["providers"]?.optString("defaultProviderId"))
    val currentProvider = if (active != null) ComposerProviderScope.provider(threadProvider)
        else ComposerProviderScope.provider(options.modelProvider) ?: defaultProvider
    val providers = remember(providerData["providers"], defaultProvider) {
        (records(providerData["providers"]).mapNotNull { ComposerProviderScope.provider(it.optString("id")) } +
            listOfNotNull(defaultProvider)).distinct()
    }
    val keys = remember(providers, defaultProvider) {
        providers.associateWith { ComposerProviderScope.catalogKey(it, defaultProvider) }
    }
    val catalogKeys = keys.values.toTypedArray()
    val data by vm.data.collectEntries(*catalogKeys)
    val loading by vm.loading.collectProjection { it.intersect(keys.values.toSet() + "providers") }
    val errors by vm.errors.collectEntries("providers", *catalogKeys)
    val running by vm.running.collectAsStateWithLifecycle()
    val creating by vm.firstThreadStarting.collectAsStateWithLifecycle()
    val switching by vm.threadSwitching.collectAsStateWithLifecycle()
    val restarting by vm.connectionRestarter.busy.collectAsStateWithLifecycle()
    val transfer by AppDataTransfer.state.collectProjection { it.busy }
    val status by vm.bridge.status.collectAsStateWithLifecycle()
    val account by vm.catalogWarmup.accountRevision.collectAsStateWithLifecycle()
    val session by vm.bridge.connectedSession.collectAsStateWithLifecycle()
    val connected = status == EngineStatus.Connected
    LaunchedEffect(status, owner, account, session, keys) {
        if (connected) {
            vm.ensureCatalog("providers", "modelProvider/list")
            keys.forEach { (provider, key) ->
                vm.ensureCatalog(key, "model/list", ComposerProviderScope.request(provider))
            }
        }
    }
    val catalogs = remember(data, keys) { keys.mapValues { (_, key) -> records(data[key]) } }
    // Keep native catalog order stable while the user is scrolling. Never group by provider/capability.
    val rows = remember(catalogs) { ComposerModelPolicy.catalogRows(catalogs) }
    val currentCatalog = catalogs[currentProvider].orEmpty()
    val thread = providerData["composerThread:$active"]?.optJSONObject("thread")
    val configured = providerData["config"]?.optJSONObject("config")
    val inherited = if (active != null) ComposerProviderScope.provider(thread?.optString("model"))
        else if (currentProvider == defaultProvider) ComposerProviderScope.provider(configured?.optString("model"))
        else null
    val selectedId = options.model.ifBlank {
        inherited ?: (if (active == null) currentCatalog.firstOrNull { !it.optBoolean("hidden") && it.optBoolean("isDefault") }
            ?.let { it.optString("id").ifBlank { it.optString("model") } } else null).orEmpty()
    }
    val selectedModel = ComposerModelPolicy.model(currentCatalog, selectedId)
    val selected = rows.firstOrNull { it.provider == currentProvider && it.id ==
        selectedModel?.let { item -> item.optString("id").ifBlank { item.optString("model") } } }
    val selectedEffort = if (options.model.isNotBlank()) options.effort else
        (if (active != null) ComposerProviderScope.provider(thread?.optString("reasoningEffort"))
        else if (currentProvider == defaultProvider) ComposerProviderScope.provider(configured?.optString("model_reasoning_effort"))
        else null).orEmpty()
    val enabled = connected && ComposerOptionAccess.canChange(active != null, running, true,
        creating, switching, restarting, transfer) && (active == null || currentProvider != null)
    var pending by remember(owner, account, session) { mutableStateOf<ComposerModelSelection?>(null) }
    var confirming by remember(owner, account, session) { mutableStateOf(false) }
    val target = pending?.let { candidate -> rows.firstOrNull { it.key == candidate.model.key } }
    val shown = target ?: selected
    val efforts = if (shown == null) listOf("") else
        ComposerModelPolicy.sliderEfforts(catalogs[shown.provider].orEmpty(), shown.id)
    val pendingEffort = pending?.effort.orEmpty()
    val effort = (if (target != null) pendingEffort else selectedEffort).takeIf { it in efforts }.orEmpty()
    fun canSelect(row: ComposerCatalogModel): Boolean =
        enabled && keys[row.provider] in data.keys &&
            (active == null || row.provider == currentProvider || !running)
    fun owns(): Boolean = vm.composerOwner(vm.activeThread.value) == owner &&
        vm.catalogWarmup.accountRevision.value == account && vm.bridge.connectedSession.value == session
    fun reload() {
        if (!connected) vm.connect()
        else {
            vm.refresh("providers", "modelProvider/list")
            keys.forEach { (provider, key) ->
                if (key !in loading) vm.refresh(key, "model/list", ComposerProviderScope.request(provider, true))
            }
        }
    }
    val pendingValid = target != null && canSelect(target) && pendingEffort in efforts
    fun finish() {
        if (pending == null) { onDismiss(); return }
        val choice = target ?: return
        if (!pendingValid || !owns()) return
        if (active != null && choice.provider != currentProvider) {
            confirming = true
        } else {
            if (choice.key == selected?.key && pendingEffort == selectedEffort) {
                onDismiss()
                return
            }
            vm.chooseComposerModel(choice.provider, choice.id, pendingEffort)
            val applied = vm.composerDrafts.value[owner]?.options
            if (applied != null && applied.model == choice.id && applied.modelProvider == choice.provider &&
                applied.effort == pendingEffort) onDismiss()
        }
    }
    val viewport = rememberCodexViewport()
    val density = LocalDensity.current
    val ime = WindowInsets.ime.getBottom(density) > 0
    val budget = CodexViewportPolicy.menu(viewport.width.value, viewport.height.value,
        if (ime) LocalCodexProtectedTop.current.value else 0f, CodexViewportPolicy.wideFloatingMenuWidth)
    val fits = CodexViewportPolicy.modelMenuFits(budget.height, codexEffectiveFontScale())
    var expanded by remember { mutableStateOf(anchored && !fits) }
    LaunchedEffect(fits) { if (anchored && !fits) expanded = true }
    val title = if (running) "下轮模型" else "切换模型"
    val failed = errors.isNotEmpty()
    val reading = loading.isNotEmpty() || (connected && providerData["providers"] == null && !failed)
    val problem = when {
        !connected -> "连接尚未恢复"
        pending != null && !pendingValid -> "所选模型或档位已不可用，请重新选择"
        failed -> "部分模型目录读取失败"
        !reading && rows.isEmpty() -> "暂无可用模型"
        else -> null
    }
    // Keep the list owner above the popup/full-screen/confirmation surfaces.
    val listState = key(owner, account, session) { rememberModelListState(rows, selected?.key) }
    val destination = target
    val confirmable = pendingValid && destination != null && destination.provider != currentProvider && !running
    LaunchedEffect(confirmable) { if (!confirmable) confirming = false }
    if (confirming && confirmable && destination != null && active != null) {
        val providerName = records(providerData["providers"]).firstOrNull { it.optString("id") == destination.provider }
            ?.optString("name")?.let(PresentationPolicy::providerName) ?: destination.provider
        CodexConfirmDialog(title = "使用 ${destination.name} 继续对话？",
            message = "将在 $providerName 下创建包含既有对话历史的新会话，后续请求可能将历史内容发送给该服务商。原会话和未发送草稿继续保留。",
            confirmLabel = "切换并继续", confirmEnabled = confirmable,
            onConfirm = {
                if (owns() && confirmable && !vm.running.value) {
                    val chosen = ComposerModelPolicy.choose(options.copy(mode = "default"), destination.provider,
                        destination.id, catalogs[destination.provider].orEmpty())
                    val next = ComposerModelPolicy.withEffort(chosen, pendingEffort)
                    vm.conversationActions.fork(active, modelProvider = destination.provider, model = destination.id,
                        composerOptions = next)
                    onDismiss()
                }
            }, onDismiss = { confirming = false })
        return
    }
     val content: @Composable ColumnScope.() -> Unit = {
        ComposerFlatModelPicker(rows, shown?.key, efforts, effort,
            canSelect = { canSelect(it) },
            effortEnabled = shown != null && canSelect(shown),
            reading = reading,
            problem = problem,
            listState = listState, expandedList = expanded,
            onReload = { reload() },
            onSelect = { row ->
                if (owns() && canSelect(row)) {
                    if (row.key != shown?.key || !pendingValid && pending != null) {
                        pending = ComposerModelPolicy.preview(options, row, selected, selectedEffort,
                            catalogs[row.provider].orEmpty())
                    }
                }
            },
            onEffort = { value ->
                if (owns() && shown != null && canSelect(shown)) {
                    pending = ComposerModelSelection(shown, value)
                }
            })
    }
    if (anchored && !expanded && fits) CodexFloatingMenu(title, onDismiss, wide = true, scrollContent = false,
        headerAction = {
            CodexTextAction(onClick = { finish() }, enabled = pending == null || pendingValid) {
                Text("完成", color = if (pending == null || pendingValid) Ink.coral else Ink.muted)
            }
        }, content = content)
    else CodexOverlayFrame(onDismissRequest = onDismiss, fullScreen = expanded,
        containerColor = Ink.elevated, contentColor = Ink.parchment) {
        Column(Modifier.fillMaxWidth().then(if (expanded) Modifier.fillMaxHeight() else Modifier.heightIn(max = atlasSheetHeight())).navigationBarsPadding()
            .padding(horizontal = 16.dp, vertical = 8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                CodexTextAction(onClick = { finish() }, enabled = pending == null || pendingValid) { Text("完成", color = if (pending == null || pendingValid) Ink.coral else Ink.muted) }
            }
            content()
        }
    }
}

@Composable
private fun rememberModelListState(rows: List<ComposerCatalogModel>, selectedKey: String?): LazyListState {
    val listState = rememberLazyListState()
    var located by remember { mutableStateOf(false) }
    val initialIndex = remember(rows, selectedKey) { rows.indexOfFirst { it.key == selectedKey } }
    LaunchedEffect(initialIndex) {
        if (!located && initialIndex >= 0) {
            if (!listState.isScrollInProgress && listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0)
                listState.scrollToItem(initialIndex)
            located = true
        }
    }
    return listState
}

/** The list alone scrolls; header and effort controls keep their own measured space. */
@Composable
internal fun ColumnScope.ComposerFlatModelPicker(
    rows: List<ComposerCatalogModel>, selectedKey: String?, efforts: List<String>, effort: String,
    canSelect: (ComposerCatalogModel) -> Boolean, effortEnabled: Boolean,
    reading: Boolean, problem: String?, onReload: () -> Unit,
    onSelect: (ComposerCatalogModel) -> Unit, onEffort: (String) -> Unit,
    listState: LazyListState = rememberModelListState(rows, selectedKey),
    expandedList: Boolean = false
) {
    if (problem != null) {
        CodexNotice(problem, NoticeTone.Warning, actionLabel = "重试", onAction = onReload)
    } else if (reading) {
        AtlasOperationProgress("正在读取模型")
    }
    LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = expandedList)
        .then(if (expandedList) Modifier else Modifier.heightIn(max = 264.dp))
        .selectableGroup().testTag("composer-model-list"), state = listState) {
        items(rows, key = { it.key }, contentType = { "model" }) { row ->
            CodexFloatingMenuRow(row.name, onClick = { onSelect(row) },
                selected = row.key == selectedKey, enabled = canSelect(row), selectedColor = Ink.coral,
                modifier = Modifier.testTag("composer-model-" + row.key))
        }
    }
    HorizontalDivider(color = Ink.border)
    val currentIndex = efforts.indexOf(effort).coerceAtLeast(0)
    var preview by remember(selectedKey, efforts, currentIndex, effortEnabled) { mutableIntStateOf(currentIndex) }
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp).testTag("composer-effort")) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("思考强度", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            Text(when {
                selectedKey == null -> "未选择模型"
                efforts.size < 2 -> "默认 · 固定"
                else -> ComposerModelPolicy.sliderLabel(efforts[preview])
            }, color = if (effortEnabled && efforts.size >= 2) Ink.coral else Ink.muted,
                style = MaterialTheme.typography.titleSmall, modifier = Modifier.testTag("composer-effort-value"))
        }
        if (efforts.size >= 2) {
            CodexDiscreteSlider(preview, efforts.size, effortEnabled,
                onPreview = { preview = it },
                onFinished = { if (effortEnabled && preview != currentIndex) onEffort(efforts[preview]); preview = currentIndex },
                modifier = Modifier.testTag("composer-effort-slider"), accent = Ink.coral)
            // Long custom effort names stay readable in the current-value label.
            val marks = if (efforts.size <= 5 && codexEffectiveFontScale() <= 1.3f) efforts else listOf(efforts.first(), efforts.last())
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                marks.forEach { mark ->
                    Text(ComposerModelPolicy.sliderLabel(mark), color = if (mark == efforts[preview]) Ink.coral else Ink.muted,
                        style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}

@Composable
fun ModeChoiceSurface(vm: CodexViewModel, anchored: Boolean = false, onDismiss: () -> Unit) {
    val selected by vm.selectedMode.collectAsStateWithLifecycle()
    val data by vm.data.collectEntries("modes")
    val running by vm.running.collectAsStateWithLifecycle()
    val creating by vm.firstThreadStarting.collectAsStateWithLifecycle()
    val switching by vm.threadSwitching.collectAsStateWithLifecycle()
    val busy = running || creating || switching
    val loading by vm.loading.collectProjection { it.intersect(setOf("modes")) }
    val errors by vm.errors.collectEntries("modes")
    val status by vm.bridge.status.collectAsStateWithLifecycle()
    LaunchedEffect(status) {
        if (status == EngineStatus.Connected)
            vm.refresh("modes", "collaborationMode/list")
    }
    val planSupported = records(data["modes"]).any { it.optString("mode") == "plan" }
    val connected = status == EngineStatus.Connected
    val refreshing = "modes" in loading
    val choices = buildList {
        add(CodexChoice("default", "直接执行", "按照要求完成任务，过程中展示进度"))
        if (planSupported) add(CodexChoice("plan", "先制定计划", "先形成方案，确认后再执行"))
    }
    val description = when {
        busy -> "当前任务正在执行，结束或停止后才能切换。"
        !connected -> "运行核心尚未连接，当前仅显示默认方式。"
        refreshing -> "正在检查内核支持的协作方式。"
        errors["modes"] != null -> "读取模式失败，请重新查询。"
        else -> "仅显示当前内核支持的选项，更改从下一轮生效。"
    }
    val content: @Composable ColumnScope.() -> Unit = {
        choices.forEach { choice ->
            AtlasChoiceRow(choice.title, choice.description, selected == choice.id,
                onClick = {
                    if (ModeSelectionPolicy.maySelect(choice.id, planSupported, busy, refreshing)) {
                        vm.chooseComposerMode(choice.id)
                        onDismiss()
                    }
                }, enabled = connected && !busy && !refreshing,
                modifier = Modifier.testTag("composer-mode-" + choice.id))
        }
        if (refreshing) AtlasOperationProgress("正在读取协作方式")
        if (!connected || errors["modes"] != null || !planSupported) {
            CodexTextAction(onClick = {
                if (connected) vm.refresh("modes", "collaborationMode/list") else vm.connect()
            }) { Text(if (connected) "重新检查" else "重新连接") }
        }
    }
    if (anchored) CodexFloatingMenu("选择协作方式", onDismiss, description, wide = true, content = content)
    else CodexDetailSheet("选择协作方式", onDismiss, subtitle = description, content = content)
}

@Composable
fun RequiresThreadPanel(
    title: String, onOpenThreads: () -> Unit
) {
    CodexEmptyState(
        title = "先选择任务会话",
        description = "“$title”需要关联具体会话。选择历史会话后即可继续操作。",
        actionLabel = "选择会话", onAction = onOpenThreads
    )
}

/** 原有页面可继续通过旧路由打开；新入口统一弹出此详情。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AboutInfoSheet(vm: CodexViewModel, onDismiss: () -> Unit) {
    val status by vm.bridge.status.collectAsStateWithLifecycle()
    val clipboard = LocalClipboardManager.current
    var copied by remember { mutableStateOf(false) }
    val context = androidx.compose.ui.platform.LocalContext.current
    val version = remember(context) {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
    }
    CodexDetailSheet(title = "关于应用", onDismiss = onDismiss) {
        WorkSection(Modifier.fillMaxWidth(), WorkSectionKind.Status) {
            Text("Codex Android", style = MaterialTheme.typography.titleLarge)
            Text("版本 v$version · Android 29+", style = MaterialTheme.typography.bodyMedium)
            StatusPill(if (status == EngineStatus.Connected) "本机内核已连接" else "内核需要检查",
                good = status == EngineStatus.Connected)
        }
        DividerLine()
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("项目来源：sy220284/111", color = Ink.muted, modifier = Modifier.weight(1f))
            CodexTextAction(onClick = {
                clipboard.setText(AnnotatedString("111 Android v$version · sy220284/111 · Codex app-server"))
                copied = true
            }, modifier = Modifier.testTag("about-copy-version")) {
                Text(if (copied) "已复制" else "复制版本信息")
            }
        }
        Text("运行核心：Codex app-server（本地进程）", color = Ink.muted)
        Text("工程文件和配置保存在 Android 应用私有目录；登录信息由运行核心管理。",
            color = Ink.muted, style = MaterialTheme.typography.bodyMedium)
        Text("上游 Codex：Apache-2.0；增量更新组件：HDiffPatch（MIT）。",
            color = Ink.muted, style = MaterialTheme.typography.labelMedium)
    }
}
