package io.github.sy220284.codexandroid

import android.app.Application
import java.io.File
import java.util.UUID
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.material3.Surface
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Rule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 独立真实 Compose 屏幕测试：使用明确标记的协议形状样例验证填充态，
 * 从而无需伪装成本机引擎已经连接。不会发起危险审批或工具写入。
 */
class UiPopulatedSubpagesInstrumentedTest {
    @org.junit.Before fun prepareAuditTheme() = applyAuditTheme()

    @get:Rule val rule = createComposeRule()

    private fun viewModel(): CodexViewModel {
        val app = InstrumentationRegistry.getInstrumentation()
            .targetContext.applicationContext as Application
        return CodexViewModel(app)
    }

    private fun capture(name: String) {
        rule.waitForIdle()
        captureVerifiedDisplayScreenshot(name)
    }

    @Test fun sessionSortControlsAndModelFilePreviewAreInteractive() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val root = File(app.cacheDir, "model-preview-" + UUID.randomUUID()).apply { mkdirs() }
        val file = File(root, "demo.txt").apply { writeText("first line\nsecond line\nthird line") }
        val preview = ModelPreviewRequest("fixture", "thread", 1, 1, root.absolutePath, file.name, 2)
        try {
            rule.setContent {
                CodexTheme {
                    Column(Modifier.fillMaxSize()) {
                        var opened by remember { mutableStateOf(false) }
                        ModelPreviewTray(listOf(preview), onOpen = { opened = true }, onDismiss = {})
                        if (opened) ModelDocumentDialog(preview, root) { opened = false }
                    }
                }
            }
            rule.onNodeWithTag("model-document-pane").assertDoesNotExist()
            rule.onNodeWithTag("model-preview-tray").performClick()
            rule.onNodeWithText("打开预览").performClick()
            rule.waitUntil(10000) {
                rule.onAllNodesWithText("second line", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            rule.onNodeWithText("定位第 2 行 · 只读预览").assertExists()
            capture("audit-model-document-preview-android.png")
            rule.onNodeWithContentDescription("关闭文件预览").performClick()
            rule.onNodeWithTag("model-document-pane").assertDoesNotExist()
        } finally { root.deleteRecursively() }
    }

    @Test fun mcpAvailableCardShowsOnlyServiceAndAvailability() {
        val server = JSONObject()
            .put("name", "演示扩展服务")
            .put("runtimeStatus", "connected")
            .put("authStatus", "oAuth")
            .put("tools", JSONObject().put("internal_database_tool", JSONObject()
                .put("title", "查询资料").put("description", "检索已授权资料")))
            .put("resources", JSONArray().put(JSONObject().put("uri", "mcp://secret-resource")
                .put("title", "资料目录")))
        val receipt = McpStartupReceipt.parse(1, JSONObject("""{"name":"演示扩展服务","status":"ready","durationMs":240}"""))
        rule.setContent { CodexTheme { McpServiceStatusCard(server, receipt) } }
        rule.onNodeWithText("演示扩展服务").assertExists()
        rule.onNodeWithText("可用").assertExists()
        rule.onNodeWithText("授权登录").assertDoesNotExist()
        rule.onNodeWithText("查看账号").assertDoesNotExist()
        rule.onNodeWithText("查看配置").assertDoesNotExist()
        rule.onNodeWithText("internal_database_tool").assertDoesNotExist()
        rule.onNodeWithText("mcp://secret-resource").assertDoesNotExist()
        capture("audit-mcp-service-boundary-android.png")
        rule.onNodeWithText("演示扩展服务").performClick()
        rule.onNodeWithTag("codex-detail-sheet").assertExists()
        rule.onNodeWithText("工具 1 项 · 资源 1 项").assertExists()
        rule.onNodeWithText("已连接 · 启动耗时 240 毫秒").assertExists()
        rule.onNodeWithText("查询资料").assertExists()
        rule.onNodeWithText("资料目录").assertExists()
        rule.onNodeWithText("internal_database_tool").assertDoesNotExist()
        rule.onNodeWithText("mcp://secret-resource").assertDoesNotExist()
        capture("audit-mcp-detail-sheet-android.png")
        rule.onNodeWithTag("codex-detail-close").performClick()
        rule.onNodeWithTag("codex-detail-sheet").assertDoesNotExist()
    }

    @Test fun mcpFailedToolDiscoveryKeepsReadyResourceAndExcludesCachedTools() {
        val server = JSONObject().put("name", "资料服务").put("runtimeStatus", "connected")
            .put("authStatus", "oAuth").put("toolsError", "读取失败")
            .put("tools", JSONObject().put("cached", JSONObject().put("title", "过期工具")))
            .put("resources", JSONArray().put(JSONObject().put("title", "当前资料")))
        rule.setContent { CodexTheme { McpServiceStatusCard(server) } }
        rule.onNodeWithText("资料服务").performClick()
        rule.onNodeWithText("工具 0 项 · 资源 1 项").assertExists()
        rule.onNodeWithText("过期工具").assertDoesNotExist()
        rule.onNodeWithText("当前资料").assertExists()
        rule.onNodeWithText("工具目录暂未读取成功，其他已就绪能力仍可使用。").assertExists()
    }

    @Test fun hostedMcpAppsAreListedWithoutRegistrationOrAuthorizationControls() {
        val server = JSONObject().put("name", "codex_apps")
            .put("runtimeStatus", "connected")
            .put("authStatus", "bearerToken")
            .put("tools", JSONObject().put("chatgpt_tool", JSONObject()))
        rule.setContent { CodexTheme { McpServiceStatusCard(server) } }
        rule.onNodeWithText("ChatGPT 扩展服务").assertExists()
        rule.onNodeWithText("可用").assertExists()
        rule.onNodeWithText("认证：ChatGPT 账号").assertDoesNotExist()
        rule.onNodeWithText("授权登录").assertDoesNotExist()
        rule.onNodeWithText("查看账号").assertDoesNotExist()
        capture("audit-mcp-chatgpt-available-android.png")
    }

    @Test fun mcpListKeepsOnlyUsableServersAndPreservesAgentToolBoundary() {
        val candidates = listOf(
            JSONObject().put("name", "无效服务")
                .put("runtimeStatus", "failed"),
            JSONObject().put("name", "需要授权的服务")
                .put("runtimeStatus", "authenticationRequired")
                .put("authStatus", "notLoggedIn"),
            JSONObject().put("name", "可用服务")
                .put("runtimeStatus", "connected").put("authStatus", "oAuth")
                .put("tools", JSONObject().put("agent_tool", JSONObject()))
        )
        rule.setContent {
            CodexTheme {
                Column {
                    McpAvailableServices.visible(candidates).forEach { McpServiceStatusCard(it) }
                }
            }
        }
        rule.onNodeWithText("可用服务").assertExists()
        rule.onNodeWithText("无效服务").assertDoesNotExist()
        rule.onNodeWithText("需要授权的服务").assertDoesNotExist()
        rule.onNodeWithText("agent_tool").assertDoesNotExist()
        rule.onNodeWithText("授权登录").assertDoesNotExist()
    }

    @Test fun mcpFullPageShowsOnlyUsableServersAndNoRegistrationInterface() {
        val usable = JSONObject().put("name", "可调用的工具服务")
            .put("runtimeStatus", "connected")
            .put("authStatus", "oAuth")
            .put("tools", JSONObject().put("toolA", JSONObject()))
        val unavailable = JSONObject().put("name", "尚未授权的服务")
            .put("runtimeStatus", "authenticationRequired")
            .put("authStatus", "notLoggedIn")
        val noCapability = JSONObject().put("name", "无能力的连接")
            .put("runtimeStatus", "connected")
            .put("authStatus", "oAuth")
        val vm = viewModel()
        vm.data.value = mapOf("mcp" to JSONObject()
            .put("servers", JSONArray().put(usable).put(unavailable).put(noCapability)))
        rule.setContent { CodexTheme { McpServicesPage(vm) } }
        rule.onNodeWithText("可用服务 1 项").assertExists()
        rule.onNodeWithText("可调用的工具服务").assertExists()
        rule.onNodeWithText("尚未授权的服务").assertDoesNotExist()
        rule.onNodeWithText("无能力的连接").assertDoesNotExist()
        rule.onNodeWithText("授权登录").assertDoesNotExist()
        rule.onNodeWithText("查看配置").assertDoesNotExist()
        rule.onNodeWithText("toolA").assertDoesNotExist()
        capture("audit-mcp-usable-directory-android.png")
    }

    @Test fun androidMcpManagementSkillInstallsLocallyAndRemainsIdempotent() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(context.cacheDir, "mcp-skill-test-" + UUID.randomUUID())
        try {
            McpAgentSkillInstaller.install(context, root)
            val skill = File(root, "skills/111-mcp-service-manager/SKILL.md")
            assertTrue(skill.isFile)
            val instructions = skill.readText()
            assertTrue(instructions.contains("name: 111-mcp-service-manager"))
            assertTrue(instructions.contains("CODEX_HOME"))
            assertTrue(instructions.contains("MCP 服务"))
            McpAgentSkillInstaller.install(context, root)
            assertEquals(instructions, skill.readText())
        } finally {
            assertTrue(root.deleteRecursively() || !root.exists())
        }
    }

    @Test fun imageDraftSurvivesActualAndroidPreferenceRestoreAndPruning() {
        // Device-protected private storage isolates this test from active user drafts.
        val app = InstrumentationRegistry.getInstrumentation().targetContext
            .createDeviceProtectedStorageContext()
        val testStore = "draft-image-test-" + UUID.randomUUID()
        val context = object : android.content.ContextWrapper(app) {
            override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences =
                app.getSharedPreferences(testStore, mode)
        }
        val folder = LocalImageAttachments.directory(context).apply {
            assertTrue(isDirectory || mkdirs())
        }
        val photo = File(folder, "${UUID.randomUUID()}.png").apply {
            writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47))
        }
        try {
            val key = "integration-unsent-image"
            DraftPersistence.save(context, mapOf(
                key to ComposerDraft("跨重启未发送文字", listOf(photo.canonicalPath))
            ))
            val restored = DraftPersistence.restore(context)
            assertEquals(0, restored.missingImages)
            assertEquals("跨重启未发送文字", restored.drafts[key]?.text)
            assertEquals(listOf(photo.canonicalPath), restored.drafts[key]?.images)
            val future = System.currentTimeMillis() +
                3L * AttachmentRetentionPolicy.ORPHAN_TTL_MILLIS
            assertEquals(0, AttachmentRetentionPolicy.prune(
                folder, restored.drafts.values.flatMap { it.images }.toSet(), future))
            assertTrue("Referenced unsent photo survives expiry cleanup", photo.isFile)
            assertEquals(1, AttachmentRetentionPolicy.prune(folder, emptySet(), future))
            assertTrue("Unreferenced file should be reclaimed", !photo.exists())
        } finally {
            app.deleteSharedPreferences(testStore)
            if (photo.exists()) assertTrue(photo.delete())
        }
    }

    @Test fun rtlAndDoubleFontScaleKeepBulkActionsReadableAndReachable() {
        rule.setContent {
            CompositionLocalProvider(
                LocalLayoutDirection provides LayoutDirection.Rtl,
                LocalDensity provides Density(1f, fontScale = 2f)
            ) {
                CodexTheme {
                    Box(Modifier.fillMaxSize()) {
                        Column(Modifier.width(360.dp).fillMaxHeight()
                            .testTag("bulk-test-container")
                            .verticalScroll(rememberScrollState())) {
                            ThreadBulkToolbar(
                                selectedCount = 3, archived = false, enabled = true,
                                onSelectAll = {}, onClear = {}, onAction = {}
                            )
                        }
                    }
                }
            }
        }
        rule.onNodeWithTag("thread-bulk-archive").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("thread-bulk-delete").performScrollTo().assertIsDisplayed()
        val archive = rule.onNodeWithTag("thread-bulk-archive").fetchSemanticsNode().boundsInRoot
        val delete = rule.onNodeWithTag("thread-bulk-delete").fetchSemanticsNode().boundsInRoot
        assertTrue("Large-font actions must stack vertically", delete.top > archive.top)
        assertTrue("Touch targets remain at least 48dp tall", archive.height >= 48f && delete.height >= 48f)
        val selectAll = rule.onNodeWithTag("thread-bulk-select-all")
            .fetchSemanticsNode().boundsInRoot
        val done = rule.onNodeWithTag("thread-bulk-finish")
            .fetchSemanticsNode().boundsInRoot
        val container = rule.onNodeWithTag("bulk-test-container").fetchSemanticsNode().boundsInRoot
        assertTrue("Select-all and finish must fit the actual 360dp RTL container",
            selectAll.left >= container.left && done.left >= container.left &&
                selectAll.right <= container.right && done.right <= container.right)
        assertTrue("Large-font actions must not overlap",
            selectAll.right <= done.left || done.right <= selectAll.left)
        capture("audit-rtl-200font-bulk-android.png")
    }

    @Test fun themeChoiceUsesRadioSemanticsAndSystemUpdatesActualInk() {
        val original = UiPreferences.themeMode.value
        val system = android.content.res.Configuration(
            InstrumentationRegistry.getInstrumentation().targetContext.resources.configuration)
        val night = android.content.res.Configuration(system).apply {
            uiMode = (uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK.inv()) or
                android.content.res.Configuration.UI_MODE_NIGHT_YES
        }
        val day = android.content.res.Configuration(system).apply {
            uiMode = (uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK.inv()) or
                android.content.res.Configuration.UI_MODE_NIGHT_NO
        }
        try {
            rule.runOnIdle {
                UiPreferences.updateSystemTheme(day)
                UiPreferences.setThemeMode(UiThemeMode.Light)
            }
            rule.setContent {
                CodexTheme {
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                        AppearanceInlineControls()
                        androidx.compose.material3.Text(Ink.canvas.toString(), Modifier.testTag("actual-theme-ink"))
                    }
                }
            }
            rule.onNodeWithTag("appearance-theme-light").assertIsSelected()
            rule.onNodeWithTag("appearance-theme-system").performScrollTo().performClick().assertIsSelected()
            rule.runOnIdle { UiPreferences.updateSystemTheme(night) }
            rule.onNodeWithTag("actual-theme-ink").assertTextEquals(themePreviewPalette(true).background.toString())
            rule.onNodeWithTag("appearance-theme-light").performScrollTo().performClick().assertIsSelected()
            rule.onNodeWithTag("actual-theme-ink").assertTextEquals(themePreviewPalette(false).background.toString())
            rule.runOnIdle { UiPreferences.updateSystemTheme(day) }
            rule.onNodeWithTag("appearance-theme-dark").performScrollTo().performClick().assertIsSelected()
            rule.onNodeWithTag("actual-theme-ink").assertTextEquals(themePreviewPalette(true).background.toString())
        } finally {
            rule.runOnIdle {
                UiPreferences.updateSystemTheme(system)
                UiPreferences.setThemeMode(original)
            }
        }
    }

    @Test fun darkAppearanceWithSystemDoubleFontRemainsReachable() {
        val originalDark = UiPreferences.themeMode.value
        try {
            rule.runOnIdle { UiPreferences.setThemeMode(UiThemeMode.Dark) }
            rule.setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f, fontScale = 2f)) {
                    CodexTheme {
                        Surface(Modifier.fillMaxSize(), color = Ink.canvas) {
                            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                                AppearanceInlineControls()
                            }
                        }
                    }
                }
            }
            rule.onNodeWithTag("appearance-font-controls").performScrollTo().assertIsDisplayed()
            rule.onNodeWithText("最大", substring = false).assertIsDisplayed()
            rule.onNodeWithText("减少动效").performScrollTo().assertIsDisplayed()
            rule.onNodeWithText("深色工作台").performScrollTo().assertIsDisplayed()
            rule.onNodeWithText("界面配色").performScrollTo().assertIsDisplayed()
            capture("audit-dark-200font-appearance-android.png")
        } finally {
            rule.runOnIdle { UiPreferences.setThemeMode(originalDark) }
        }
    }

    @Test fun disabledBatchActionsExplainTheirStateToScreenReaders() {
        rule.setContent {
            CodexTheme {
                ThreadBulkToolbar(
                    selectedCount = 0, archived = false, enabled = true,
                    onSelectAll = {}, onClear = {}, onAction = {}
                )
            }
        }
        rule.onNodeWithTag("thread-bulk-delete")
            .assert(SemanticsMatcher.expectValue(
                SemanticsProperties.StateDescription, "请先选择需要删除的会话"))
        rule.onNodeWithTag("thread-bulk-archive")
            .assert(SemanticsMatcher.expectValue(
                SemanticsProperties.StateDescription, "请先选择会话"))
    }

    @Test fun sidebarUsesRealThreadListAndFiltersWithoutLosingCurrentSelection() {
        val now = java.time.Instant.now().epochSecond
        val response = JSONObject().put("threads", JSONArray()
            .put(JSONObject().put("id", "ci-selected")
                .put("name", "修复工作区登录").put("cwd", "/projects/a")
                .put("updatedAt", now))
            .put(JSONObject().put("id", "ci-build")
                .put("name", "检查构建流水线").put("cwd", "/projects/b")
                .put("updatedAt", now - 3 * 86400)))
        // 绘制数据与内核连接拆开；真实内核启动也不会覆盖本测试的固定数据。
        val sessions = records(response)
        rule.setContent {
            CodexTheme {
                Column {
                    SidebarSessionsContent(
                        ordered = SessionListPolicy.ordered(sessions, emptySet()), connected = true, activeId = "ci-selected",
                        running = false, switching = false, onOpenThread = {}
                    )
                }
            }
        }
        rule.onNodeWithText("修复工作区登录").assertExists()
        rule.onNodeWithText("检查构建流水线").assertExists()
        rule.onNodeWithTag("sidebar-project-/projects/a").assertDoesNotExist()
        rule.onNodeWithTag("sidebar-project-/projects/b").assertDoesNotExist()
        rule.onNodeWithTag("sidebar-thread-ci-selected").assertIsSelected()
        rule.onNodeWithTag("sidebar-search-toggle").assertDoesNotExist()
        rule.onNodeWithText("最近会话").assertDoesNotExist()
        rule.onNodeWithText("查看全部会话").assertDoesNotExist()
        capture("audit-sidebar-filtered-android.png")
    }

    @Test fun flatSidebarHasPinnedUnreadAndLongPressWithoutHeadings() {
        val records = (1..130).map { index -> JSONObject().put("id", "session-$index")
            .put("name", "会话 $index").put("recencyAt", index) }
        var managed = ""
        rule.setContent {
            CodexTheme {
                SidebarSessionsContent(ordered = SessionListPolicy.ordered(records, setOf("session-1")), connected = true, activeId = "session-130",
                    running = false, switching = false, onOpenThread = {},
                    pinned = setOf("session-1"), readStates = mapOf("session-1" to
                        JSONObject().put("firstUnread", JSONObject().put("type", "threadStart"))),
                    onLongPress = { managed = SessionListPolicy.id(it) })
            }
        }
        rule.onNodeWithTag("sidebar-thread-session-1").assertIsDisplayed()
        rule.onNodeWithContentDescription("已置顶").assertExists()
        rule.onNodeWithContentDescription("未读").assertExists()
        rule.onNodeWithTag("sidebar-thread-session-1").performTouchInput { longClick() }
        rule.runOnIdle { assertEquals("session-1", managed) }
        rule.onNodeWithTag("sidebar-thread-list").performScrollToNode(hasTestTag("sidebar-thread-session-2"))
        rule.onNodeWithTag("sidebar-thread-session-2").assertExists()
        rule.onNodeWithText("下一页").assertDoesNotExist()
        rule.onNodeWithText("今天").assertDoesNotExist()
    }

    @Test fun batchToolbarSupportsAllSelectAndActionWithRealComposeClicks() {
        var selected by mutableIntStateOf(0)
        var requested = ""
        rule.setContent {
            CodexTheme {
                ThreadBulkToolbar(
                    selectedCount = selected,
                    archived = false,
                    enabled = true,
                    onSelectAll = { selected = 2 },
                    onClear = { selected = 0 },
                    onAction = { requested = it }
                )
            }
        }
        rule.onNodeWithTag("thread-bulk-delete").assertIsNotEnabled()
        rule.onNodeWithTag("thread-bulk-organize").assertIsNotEnabled()
        rule.onNodeWithContentDescription("全选当前结果").performClick()
        rule.onNodeWithTag("thread-bulk-count").assertIsDisplayed().assertTextEquals("已选 2 条")
        rule.onNodeWithTag("thread-bulk-archive").assertIsEnabled()
        for ((label, action) in listOf(
            "移动到分组" to "move", "批量置顶" to "pin", "批量取消置顶" to "unpin"
        )) {
            rule.onNodeWithTag("thread-bulk-organize").performClick()
            rule.onNodeWithText(label).assertIsDisplayed().performClick()
            rule.runOnIdle { assertEquals(action, requested) }
            rule.onNodeWithText(label).assertDoesNotExist()
        }
        rule.onNodeWithTag("thread-bulk-organize").performClick()
        rule.onNodeWithText("清空选择").performClick()
        rule.onNodeWithTag("thread-bulk-organize").assertIsNotEnabled()
        rule.onNodeWithTag("thread-bulk-delete").assertIsNotEnabled()
        rule.onNodeWithContentDescription("全选当前结果").performClick()
        rule.onNodeWithTag("thread-bulk-delete").performClick()
        rule.runOnIdle { assertEquals("delete", requested) }
        capture("audit-thread-bulk-selection-android.png")
    }

    @Test fun approvalLogShowsPrivateHistoryAndConfirmsDeletion() {
        var cleared = false
        rule.setContent {
            CodexTheme {
                ApprovalAuditSection(
                    listOf(ApprovalAuditRecord(1730000000000, "执行命令", "允许本次", "git status")),
                    null, onClear = { cleared = true }
                )
            }
        }
        rule.onNodeWithTag("approval-audit-toggle").performClick()
        rule.onNodeWithText("git status").assertIsDisplayed()
        capture("audit-approval-history-android.png")
        rule.onNodeWithTag("approval-audit-clear").performClick()
        rule.onNodeWithText("确认清除").performClick()
        rule.runOnIdle { assertEquals(true, cleared) }
    }

    @Test fun composerTextEditingUpdatesSendAvailability() {
        var text by mutableStateOf("")
        var submitted = ""
        rule.setContent {
            CodexTheme {
                ConversationComposer(
                    draft = text, onDraftChange = { text = it },
                    attachedCount = 0, connected = true, running = false,
                    stopping = false, canStop = false,
                    canSend = text.isNotBlank(), sending = false,
                    onStop = {}, onSend = { submitted = text }
                )
            }
        }
        rule.onNodeWithTag("composer-send").assertIsNotEnabled()
        rule.onNodeWithTag("composer-input").performTextInput("检查交互链路")
        rule.onNodeWithTag("composer-send").assertIsEnabled()
        capture("audit-composer-edit-android.png")
        rule.onNodeWithTag("composer-send").performClick()
        rule.runOnIdle { assertEquals("检查交互链路", submitted) }
    }

    @Test fun sidebarShowsOtherThreadApprovalAndQuestionWithoutChangingActiveThread() {
        val entries = listOf(
            JSONObject().put("id", "local").put("name", "当前会话")
                .put("cwd", "/projects/local"),
            JSONObject().put("id", "remote-approval").put("name", "远程审批")
                .put("cwd", "/projects/remote"),
            JSONObject().put("id", "remote-input").put("name", "远程问题")
                .put("cwd", "/projects/remote")
        )
        rule.setContent {
            CodexTheme {
                Column {
                    SidebarSessionsContent(
                        ordered = SessionListPolicy.ordered(entries, emptySet()), connected = true, activeId = "local",
                        running = false, switching = false, onOpenThread = {},
                        liveActivities = mapOf(
                            "remote-approval" to ThreadActivity.WaitingApproval,
                            "remote-input" to ThreadActivity.WaitingAnswer
                        )
                    )
                }
            }
        }
        rule.onNodeWithTag("sidebar-task-status").assertDoesNotExist()
        rule.onNodeWithText("等待审批").assertExists()
        rule.onNodeWithText("等待回答").assertExists()
        rule.onNodeWithTag("sidebar-thread-local").assertIsSelected()
        capture("audit-sidebar-background-status-android.png")
    }

    @Test fun sidebarTaskCenterSwitchesAndStopsOnlyTheSelectedThread() {
        val entries = listOf(
            JSONObject().put("id", "first").put("name", "任务甲"),
            JSONObject().put("id", "second").put("name", "任务乙")
        )
        var opened = ""
        var stopped = ""
        rule.setContent {
            CodexTheme {
                SidebarSessionsContent(
                    ordered = SessionListPolicy.ordered(entries, emptySet()), connected = true, activeId = "first",
                    running = true, switching = false,
                    onOpenThread = { opened = it }, onStopThread = { stopped = it },
                    liveExecutions = mapOf(
                        "first" to ThreadExecution(turnId = "turn-one"),
                        "second" to ThreadExecution(turnId = "turn-two")
                    )
                )
            }
        }
        rule.onNodeWithTag("sidebar-task-status").assertDoesNotExist()
        rule.onNodeWithTag("sidebar-thread-second").performClick()
        rule.runOnIdle { assertEquals("second", opened) }
        rule.onNodeWithTag("sidebar-task-stop-first").performClick()
        rule.runOnIdle { assertEquals("first", stopped) }
        rule.onNodeWithTag("sidebar-thread-second").assertExists()
        capture("audit-multi-thread-tasks-android.png")
    }

    @Test fun sidebarStopsOtherTurnWhileSessionSwitchIsBusy() {
        val row = JSONObject().put("id", "running-other").put("name", "后台任务")
        var stopped = ""
        rule.setContent {
            CodexTheme {
                SidebarSessionsContent(ordered = listOf(row), connected = true, activeId = "current",
                    running = false, switching = true, onOpenThread = {},
                    onStopThread = { stopped = it },
                    liveExecutions = mapOf("running-other" to ThreadExecution(turnId = "turn-other")))
            }
        }
        rule.onNodeWithTag("sidebar-task-stop-running-other").assertIsEnabled().performClick()
        rule.runOnIdle { assertEquals("running-other", stopped) }
    }

    @Test fun questionApprovalRequiresAnswersAndHasNoInvalidDeclineButton() {
        val vm = viewModel()
        val request = ServerPrompt("ci-user-input", "item/tool/requestUserInput",
            JSONObject().put("questions", JSONArray()
                .put(JSONObject().put("id", "scope").put("header", "执行范围")
                    .put("question", "请确定要操作的工作区"))))
        rule.setContent { CodexTheme { ApprovalRequestCard(vm, request) } }
        rule.onNodeWithText("拒绝").assertDoesNotExist()
        rule.onNodeWithText("提交全部回答").assertIsNotEnabled()
        rule.onNodeWithText("等待回答时可返回对话查看任务；停止任务可取消本次提问。")
            .assertExists()
    }

    @Test fun sidebarSessionRendersRealThreadAndOpensSelectedId() {
        val item = JSONObject().put("id", "ci-thread-001")
            .put("name", "检查工作区代码")
            .put("cwd", "/data/user/0/ci/projects")
        var opened = ""
        rule.setContent {
            CodexTheme {
                SidebarSessionRow(
                    item = item, active = true, running = false, enabled = true,
                    onClick = { opened = item.optString("id") }
                )
            }
        }
        rule.onNodeWithTag("sidebar-thread-ci-thread-001").assertIsDisplayed()
        rule.onNodeWithText("检查工作区代码").assertExists()
        rule.onNodeWithTag("sidebar-thread-ci-thread-001").assertIsSelected()
        capture("audit-sidebar-thread-android.png")
        rule.onNodeWithTag("sidebar-thread-ci-thread-001").performClick()
        rule.runOnIdle { assertEquals("ci-thread-001", opened) }
    }

    @Test fun composerKeepsStopAndSteerReachableDuringActiveTurn() {
        val actions = mutableListOf<Pair<String, String>>()
        var runningDraft by mutableStateOf("")
        rule.setContent {
            CodexTheme {
                androidx.compose.foundation.layout.Column {
                    ComposerQueueAction(visible = runningDraft.isNotBlank(), enabled = true,
                        onQueue = { actions += "queue" to runningDraft; runningDraft = "" })
                    ConversationComposer(
                        draft = runningDraft, onDraftChange = { runningDraft = it },
                        attachedCount = 0, connected = true,
                        running = true, stopping = false,
                        canStop = true, canSend = runningDraft.isNotBlank(), sending = false,
                        onStop = { actions += "stop" to runningDraft },
                        onSend = { actions += "steer" to runningDraft; runningDraft = "" }
                    )
                }
            }
        }
        rule.onNodeWithTag("composer-primary-action").assertIsDisplayed()
        rule.onNodeWithTag("composer-stop").assertIsDisplayed()
        rule.onNodeWithTag("composer-send").assertDoesNotExist()
        rule.onNodeWithTag("composer-stop-with-draft").assertDoesNotExist()
        rule.onNodeWithTag("composer-send-queue").assertDoesNotExist()
        rule.onNodeWithTag("composer-input").performTextInput("检查这一轮修改")
        rule.onNodeWithTag("composer-send-queue").assertIsDisplayed()
        rule.onNode(hasTestTag("composer-send-queue") and hasAnyAncestor(hasTestTag("conversation-composer"))).assertDoesNotExist()
        rule.onNodeWithContentDescription("引导当前任务").assertExists()
        rule.onNodeWithTag("composer-stop").assertIsDisplayed()
        rule.onNodeWithTag("composer-send").assertIsDisplayed()
        rule.onNode(hasTestTag("composer-stop") and hasAnyAncestor(hasTestTag("conversation-composer"))).assertIsDisplayed()
        rule.onNodeWithTag("composer-stop").performClick()
        rule.runOnIdle { assertEquals(listOf("stop" to "检查这一轮修改"), actions) }
        rule.onNodeWithTag("composer-input").assertTextContains("检查这一轮修改")
        capture("audit-composer-running-android.png")
        rule.onNodeWithTag("composer-send-queue").performClick()
        rule.runOnIdle { assertEquals(listOf("stop" to "检查这一轮修改", "queue" to "检查这一轮修改"), actions) }
        rule.onNodeWithTag("composer-send-queue").assertDoesNotExist()
        rule.onNodeWithTag("composer-stop").assertIsDisplayed()
        rule.onNodeWithTag("composer-send").assertDoesNotExist()
        rule.onNodeWithTag("composer-input").performTextInput("补充当前任务")
        rule.onNodeWithTag("composer-send").performClick()
        rule.onNodeWithTag("composer-send-queue").assertDoesNotExist()
        rule.onNodeWithTag("composer-stop").performClick()
        rule.runOnIdle {
            assertEquals(listOf("stop" to "检查这一轮修改", "queue" to "检查这一轮修改",
                "steer" to "补充当前任务", "stop" to ""), actions)
            assertEquals("", runningDraft)
        }
    }

    @Test fun narrowRunningComposerPreservesEditorAndAllFiveActions() {
        var draft by mutableStateOf("需要检查")
        rule.setContent {
            CodexTheme {
                Box(Modifier.width(320.dp)) {
                    ConversationComposer(draft, { draft = it }, 0, true, true, false,
                        true, true, false, {}, {}, onVoice = {})
                }
            }
        }
        rule.onNodeWithTag("composer-expand").assertDoesNotExist()
        rule.onNodeWithTag("composer-voice").assertDoesNotExist()
        rule.onNodeWithText("引导").assertIsDisplayed()
        val tags = listOf("composer-input", "composer-plus", "composer-send", "composer-stop")
        val bounds = tags.map { rule.onNodeWithTag(it).assertIsDisplayed().fetchSemanticsNode().boundsInRoot }
        assertTrue(bounds.first().width + 2 >= with(rule.density) { 120.dp.toPx() })
        for (i in bounds.indices) for (j in i + 1 until bounds.size) {
            val a = bounds[i]; val b = bounds[j]
            assertTrue("Overlapping composer controls", minOf(a.right, b.right) - maxOf(a.left, b.left) <= 2f ||
                minOf(a.bottom, b.bottom) - maxOf(a.top, b.top) <= 2f)
        }
        val longDraft = (1..6).joinToString("\n") { "需要检查 $it" }
        rule.runOnIdle { draft = longDraft }
        rule.onNodeWithTag("composer-expand").assertIsDisplayed().performClick()
        rule.onNodeWithTag("composer-expanded-input").assertTextContains(longDraft)
    }

    @Test fun conversationApprovalSheetRendersActualCommandAndDecision() {
        val vm = viewModel()
        val request = ServerPrompt("ci-approval", "item/commandExecution/requestApproval",
            JSONObject().put("command", "git status")
                .put("reason", "确认本机工作区当前改动")
                .put("cwd", "/data/user/0/ci/projects"))
        rule.setContent {
            CodexTheme {
                ApprovalQuickSheetContent(vm, listOf(request), onDismiss = {})
            }
        }
        rule.onNodeWithText("待处理审批").assertExists()
        rule.onNodeWithText("命令执行确认").assertExists()
        rule.onNodeWithText("git status").assertExists()
        rule.onNodeWithText("仅本次允许").assertExists()
        capture("audit-conversation-approval-android.png")
    }

    @Test fun elicitationRendersOnlyRequiredUserForm() {
        val vm = viewModel()
        val props = JSONObject().put("title", JSONObject().put("type", "string")
            .put("title", "文档标题"))
        val params = JSONObject().put("serverName", "CI 工具服务")
            .put("type", "form").put("message", "请填写文档标题")
            .put("requestedSchema", JSONObject().put("type", "object")
                .put("properties", props)
                .put("required", JSONArray().put("title")))
        val prompt = ServerPrompt("ci-form", "mcpServer/elicitation/request", params)
        rule.setContent {
            CodexTheme {
                Column { McpElicitationRequestCard(vm, prompt) }
            }
        }
        rule.onNodeWithText("MCP 服务请求用户操作").assertExists()
        rule.onNodeWithTag("elicitation-submit").assertExists().assertIsNotEnabled()
        rule.onNodeWithTag("elicitation-field-title").performClick()
        rule.onNodeWithTag("action-reply-input").performTextInput("验收标题")
        rule.onNodeWithTag("action-reply-send").performClick()
        rule.onNodeWithTag("elicitation-submit").assertIsEnabled()
        rule.onNodeWithTag("elicitation-field-title").performClick()
        rule.onNodeWithTag("action-reply-input").performTextClearance()
        rule.onNodeWithTag("action-reply-send").performClick()
        rule.onNodeWithTag("elicitation-submit").assertIsNotEnabled()
        rule.onNodeWithTag("elicitation-field-title").performClick()
        rule.onNodeWithTag("action-reply-input").performTextInput("验收标题")
        rule.onNodeWithTag("action-reply-send").performClick()
        rule.onNodeWithTag("elicitation-submit").assertIsEnabled().performClick()
        rule.onNodeWithText("向 MCP 服务提交确认").assertExists()
        rule.onNodeWithTag("confirm-dialog-cancel").assertExists().performClick()
        rule.onNodeWithText("向 MCP 服务提交确认").assertDoesNotExist()
        capture("audit-mcp-elicitation-android.png")
    }

    @Test fun approvalActionsStayReachableAtLargeFontAndLongContent() {
        val vm = viewModel()
        val request = ServerPrompt("ci-large-approval", "item/commandExecution/requestApproval",
            JSONObject().put("command", "git status").put("reason", "检查当前工作区"))
        rule.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, 2f)) {
                CodexTheme {
                    Column(Modifier.width(320.dp).verticalScroll(rememberScrollState())) {
                        ApprovalRequestCard(vm, request)
                    }
                }
            }
        }
        rule.onNodeWithTag("approval-decline").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("approval-allow-once").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("approval-more").performScrollTo().assertIsDisplayed().performClick()
        rule.onNodeWithText("在本会话持续允许").assertExists().performClick()
        rule.onNodeWithText("确认本会话授权").assertExists()
        rule.onNodeWithTag("confirm-dialog-cancel").performClick()
        rule.onNodeWithText("确认本会话授权").assertDoesNotExist()
        rule.onNodeWithTag("approval-allow-once").performScrollTo().assertIsEnabled()
    }

    @Test fun requiredBooleanMcpChoiceMustBeExplicitAndCanBeDeclined() {
        val vm = viewModel()
        val props = JSONObject().put("permission", JSONObject()
            .put("type", "boolean").put("title", "允许读取公开数据"))
        val params = JSONObject().put("serverName", "CI 工具服务")
            .put("type", "form").put("message", "请选择授权")
            .put("requestedSchema", JSONObject().put("type", "object")
                .put("properties", props).put("required", JSONArray().put("permission")))
        val prompt = ServerPrompt("ci-boolean", "mcpServer/elicitation/request", params)
        rule.setContent {
            CodexTheme { Column { McpElicitationRequestCard(vm, prompt) } }
        }
        rule.onNodeWithTag("elicitation-submit").assertIsNotEnabled()
        rule.onNodeWithTag("elicitation-deny-permission").performClick()
        rule.onNodeWithTag("elicitation-deny-permission").assertIsSelected()
        rule.onNodeWithTag("elicitation-allow-permission").assertIsNotSelected()
        rule.onNodeWithTag("elicitation-submit").assertIsEnabled()
        rule.onNodeWithText("取消请求").assertExists()
        rule.onNodeWithText("稍后处理").assertDoesNotExist()
    }

    @Test fun extensionStringListUsesReadableMultiLineForm() {
        val vm = viewModel()
        val entries = JSONObject().put("type", "array")
            .put("title", "需要处理的文件")
            .put("items", JSONObject().put("type", "string"))
        val params = JSONObject().put("serverName", "文件整理服务")
            .put("type", "form").put("message", "填写文件名称")
            .put("requestedSchema", JSONObject().put("type", "object")
                .put("properties", JSONObject().put("files", entries))
                .put("required", JSONArray().put("files")))
        val prompt = ServerPrompt("ci-list-form", "mcpServer/elicitation/request", params)
        rule.setContent {
            CodexTheme {
                Column { McpElicitationRequestCard(vm, prompt) }
            }
        }
        rule.onNodeWithText("每行填写一项").assertExists()
        rule.onNodeWithText("JSON 数组").assertDoesNotExist()
        rule.onNodeWithText("每行填写一项").performClick()
        rule.onNodeWithTag("action-reply-input").performTextInput("第一项\n第二项")
        rule.onNodeWithTag("action-reply-send").performClick()
        rule.onNodeWithText("第一项", substring = true).assertExists()
    }

    @Test fun pageIntroKeepsExplanationInSecondLevel() {
        rule.setContent { CodexTheme {
            SectionIntro("技能", "技能可在任务中调用，按需启用。")
        } }
        rule.onNodeWithText("技能可在任务中调用，按需启用。").assertDoesNotExist()
        rule.onNodeWithContentDescription("查看技能说明").performClick()
        rule.onNodeWithText("技能可在任务中调用，按需启用。").assertIsDisplayed()
    }

    @Test fun taskContextCombinesGoalAndActualChangesWithWorkingActions() {
        var destination = ""
        var busy by mutableStateOf(false)
        val goal = JSONObject().put("objective", "整理项目结构").put("status", "active")
        rule.setContent {
            CodexTheme {
                TaskContextSummary(goal, "2 个文件", busy) { destination = it }
            }
        }
        rule.onNodeWithTag("chat-goal-banner").assertIsDisplayed().performClick()
        rule.runOnIdle { assertEquals("goals", destination) }
        rule.onNodeWithTag("chat-changes-summary").assertIsDisplayed()
        rule.onNodeWithText("2 个文件").assertIsDisplayed()
        rule.onNodeWithText("查看", substring = false).performClick()
        rule.runOnIdle { assertEquals("diff", destination) }
        rule.onNodeWithText("审查", substring = false).performClick()
        rule.runOnIdle { assertEquals("review", destination); busy = true }
        rule.onNodeWithText("审查", substring = false).assertIsNotEnabled()
        rule.waitForIdle()
        captureVerifiedDisplayScreenshot("audit-task-context-combined-android.png") {
            rule.onNodeWithTag("chat-goal-banner").assertIsDisplayed()
            rule.onNodeWithTag("chat-changes-summary").assertIsDisplayed()
        }
    }

    @Test fun skillClipboardFilterKeepsRealCatalogAndRestoresAll() {
        val vm = viewModel()
        fun entry(name: String, display: String) = JSONObject()
            .put("name", name).put("path", "/skills/$name").put("enabled", true)
            .put("description", "工作区技能").put("interface", JSONObject().put("displayName", display))
        vm.data.value = mapOf("skills" to JSONObject().put("data", JSONArray()
            .put(JSONObject().put("skills", JSONArray()
                .put(entry("image-fixture", "图像整理"))
                .put(entry("text-fixture", "文字校对"))))))
        rule.setContent { CodexTheme { SkillsPage(vm) } }
        rule.onNode(hasText("图像整理") and hasAnyAncestor(hasTestTag("skills-result-row"))).assertExists()
        rule.onNode(hasText("文字校对") and hasAnyAncestor(hasTestTag("skills-result-row"))).assertExists()
        rule.runOnIdle {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            clipboard.setPrimaryClip(android.content.ClipData.newPlainText("验收检索", "文字校对"))
        }
        rule.onNodeWithTag("skills-search").performScrollTo().performClick()
        rule.onNode(hasText("文字校对") and hasAnyAncestor(hasTestTag("skills-result-row"))).assertExists()
        rule.onNode(hasText("图像整理") and hasAnyAncestor(hasTestTag("skills-result-row"))).assertDoesNotExist()
        rule.onAllNodesWithTag("skills-result-row").assertCountEquals(1)
        rule.onNodeWithTag("skills-search-clear").performScrollTo().performClick()
        rule.onNode(hasText("图像整理") and hasAnyAncestor(hasTestTag("skills-result-row"))).assertExists()
        rule.onAllNodesWithTag("skills-result-row").assertCountEquals(2)
        rule.runOnIdle {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            clipboard.setPrimaryClip(android.content.ClipData.newPlainText("验收检索", "图像整理"))
        }
        rule.onNodeWithTag("skills-search").performScrollTo().performClick()
        rule.onNodeWithTag("skills-search-value").assertTextEquals("图像整理")
        rule.onNode(hasText("图像整理") and hasAnyAncestor(hasTestTag("skills-result-row"))).assertExists()
        rule.onAllNodesWithTag("skills-result-row").assertCountEquals(1)
        rule.runOnIdle {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            clipboard.setPrimaryClip(android.content.ClipData.newPlainText("验收检索", "没有此技能"))
        }
        rule.onNodeWithTag("skills-search").performScrollTo().performClick()
        rule.onAllNodesWithTag("skills-result-row").assertCountEquals(0)
        rule.onNodeWithText("没有匹配的技能").assertExists()
        rule.onNodeWithTag("skills-match-count").assertTextEquals("0 项匹配")
        rule.onNodeWithTag("skills-search-clear").performScrollTo().performClick()
        rule.onAllNodesWithTag("skills-result-row").assertCountEquals(2)
    }

    @Test fun skillDescriptionAppearsOnlyAfterOpeningDetail() {
        val vm = viewModel()
        val skill = JSONObject().put("name", "demo-skill").put("path", "/skills/demo-skill")
            .put("enabled", true)
            .put("description", "示例技能的详细使用方式，只有打开详情后才出现。")
            .put("interface", JSONObject().put("displayName", "示例技能"))
        vm.data.value = mapOf("skills" to JSONObject().put("data", JSONArray()
            .put(JSONObject().put("skills", JSONArray().put(skill)))))
        rule.setContent { CodexTheme { SkillsPage(vm) } }
        rule.onNodeWithText("示例技能").assertExists()
        rule.onNodeWithText("示例技能的详细使用方式，只有打开详情后才出现。")
            .assertDoesNotExist()
        rule.onNodeWithTag("skill-open-detail").performClick()
        rule.onNodeWithText("示例技能的详细使用方式，只有打开详情后才出现。")
            .assertIsDisplayed()
        rule.waitForIdle()
        captureVerifiedDisplayScreenshot("audit-skill-detail-android.png") {
            rule.onNodeWithTag("codex-detail-sheet").assertIsDisplayed()
            rule.onNodeWithText("示例技能的详细使用方式，只有打开详情后才出现。").assertIsDisplayed()
        }
    }

    @Test fun connectedAppDescriptionAppearsOnlyAfterOpeningDetail() {
        val vm = viewModel()
        val app = JSONObject().put("id", "demo_app").put("name", "示例应用")
            .put("isEnabled", true)
            .put("description", "应用连接的完整功能说明，进入详情后可查看。")
        rule.setContent { CodexTheme { ConnectedAppsPage(vm) {} } }
        rule.waitForIdle()
        vm.data.value = vm.data.value + ("apps" to JSONObject()
            .put("apps", JSONArray().put(app)))
        rule.onNodeWithText("示例应用").assertExists()
        rule.onNodeWithText("应用连接的完整功能说明，进入详情后可查看。")
            .assertDoesNotExist()
        rule.onNodeWithText("示例应用").performClick()
        rule.onNodeWithText("应用连接的完整功能说明，进入详情后可查看。")
            .assertIsDisplayed()
        rule.waitForIdle()
        captureVerifiedDisplayScreenshot("audit-app-detail-android.png") {
            rule.onNodeWithText("应用连接的完整功能说明，进入详情后可查看。").assertIsDisplayed()
        }
    }

    @Test fun modelDescriptionOpensSecondLevelWithoutChangingSelection() {
        val vm = viewModel()
        val entry = JSONObject().put("id", "audit-model")
            .put("displayName", "测试模型")
            .put("description", "模型说明从列表进入详情后展示。")
        rule.setContent { CodexTheme { ModelsPage(vm) } }
        rule.waitForIdle()
        vm.data.value = vm.data.value + ("models" to JSONObject()
            .put("data", JSONArray().put(entry)))
        rule.onNodeWithText("模型说明从列表进入详情后展示。").assertDoesNotExist()
        rule.onNodeWithTag("model-catalog-info").performScrollTo().performClick()
        rule.onNodeWithText("测试模型").assertExists()
        rule.onNodeWithText("模型说明从列表进入详情后展示。").assertIsDisplayed()
        assertEquals("", vm.modelId.value)
    }

    @Test fun installedAppSnapshotAppearsBeforeFullDirectory() {
        val vm = viewModel()
        rule.setContent { CodexTheme { ConnectedAppsPage(vm) {} } }
        rule.waitForIdle()
        rule.runOnIdle {
            vm.data.value = vm.data.value - "apps" + ("appInstalled" to JSONObject().put("apps",
                JSONArray().put(JSONObject().put("id", "test_app").put("runtimeName", "样例应用")
                    .put("enabled", true).put("callable", true))))
        }
        rule.onNodeWithText("样例应用").assertIsDisplayed()
        rule.onNodeWithText("搜索应用").assertDoesNotExist()
        capture("audit-apps-installed-snapshot-android.png")
        rule.onNodeWithText("样例应用").performClick()
        rule.onNodeWithText("应用说明").assertIsDisplayed()
    }

    @Test fun installedPluginRowsOpenDetailsWithoutInlineUninstall() {
        val vm = viewModel()
        val plugin = JSONObject().put("id", "test-plugin").put("name", "test")
            .put("installed", true).put("enabled", true)
            .put("interface", JSONObject().put("displayName", "样例插件"))
        val market = JSONObject().put("name", "样例来源").put("plugins", JSONArray().put(plugin))
        rule.setContent { CodexTheme { PluginsPage(vm) } }
        rule.waitForIdle()
        rule.runOnIdle {
            vm.data.value = vm.data.value + ("installedPlugins" to JSONObject()
                .put("marketplaces", JSONArray().put(market)))
        }
        rule.onNodeWithText("样例插件").assertIsDisplayed()
        rule.onNodeWithText("卸载", substring = false).assertDoesNotExist()
        rule.onNodeWithText("搜索已安装插件").assertDoesNotExist()
        capture("audit-plugins-compact-installed-android.png")
        rule.onNodeWithText("样例插件").performClick()
        rule.onNodeWithTag("codex-detail-sheet").assertExists()
    }

    @Test fun discoveryRowSeparatesInstallFromDetail() {
        val item = JSONObject().put("id", "sample").put("name", "样例插件")
            .put("installPolicy", "AVAILABLE")
        var opened = false
        var installed = false
        rule.setContent {
            CodexTheme {
                ExtensionPluginRow(item, false, true,
                    onDetails = { opened = true }, onInstall = { installed = true })
            }
        }
        rule.onNodeWithText("样例插件").performClick()
        rule.runOnIdle { assertTrue(opened); assertTrue(!installed) }
        rule.onNodeWithTag("plugin-install-sample").performClick()
        rule.runOnIdle { assertTrue(installed) }
        capture("audit-plugins-compact-discovery-android.png")
    }

    @Test fun pluginOriginalEnglishDescriptionIsAvailableOnlyOnDemand() {
        val vm = viewModel()
        val market = JSONObject().put("name", "样例插件源").put("path", "/plugins")
        val entry = JSONObject().put("id", "english").put("name", "english")
        val detail = JSONObject().put("description", "This plugin checks project results.")
        rule.setContent { CodexTheme { PluginDetailSheet(market, entry, vm, {}) } }
        rule.waitForIdle()
        vm.data.value = vm.data.value + ("pluginDetail:样例插件源:english" to
            JSONObject().put("plugin", detail))
        rule.onNodeWithText("插件功能可在下方能力清单查看。").assertExists()
        rule.onNodeWithText("This plugin checks project results.").assertDoesNotExist()
        rule.onNodeWithText("查看插件原始说明").performClick()
        rule.onNodeWithText("This plugin checks project results.").assertIsDisplayed()
    }

    @Test fun pluginDetailShowsCapabilitiesRatherThanRawMetadata() {
        val vm = viewModel()
        val market = JSONObject().put("name", "样例插件源").put("path", "/plugins")
        val entry = JSONObject().put("name", "fixture").put("id", "fixture")
            .put("installed", true)
            .put("interface", JSONObject().put("displayName", "项目检查")
                .put("shortDescription", "检查任务结果"))
        rule.setContent {
            CodexTheme {
                PluginDetailSheet(market, entry, vm, {})
            }
        }
        rule.waitForIdle()
        val summary = JSONObject().put("installed", true).put("version", "1.0.0")
        val plugin = JSONObject().put("summary", summary)
            .put("description", "检查任务结果")
            .put("skills", JSONArray().put(JSONObject().put("name", "project-check")))
        vm.data.value = vm.data.value + ("pluginDetail:样例插件源:fixture" to
            JSONObject().put("plugin", plugin))
        rule.onNodeWithText("提供的技能").assertExists()
        capture("audit-plugin-detail-android.png")
    }
}

