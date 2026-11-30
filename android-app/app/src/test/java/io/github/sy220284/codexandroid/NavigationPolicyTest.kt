package io.github.sy220284.codexandroid

import org.junit.Assert.*
import org.junit.Test

class NavigationPolicyTest {
    @Test fun pendingDrawerNavigationHasOneTransactionAndLatestIntentWins() {
        val empty = NavigationPolicy.Pending()
        assertTrue(empty.empty)
        val page = empty.withPage("chat")
        val contextual = page.withSheet("goals")
        assertEquals("chat", contextual.page)
        assertEquals("goals", contextual.sheet)
        val newer = contextual.withPage("settings")
        assertEquals("settings", newer.page)
        assertNull(newer.sheet)
        assertEquals("status", empty.withSheet("status").sheet)
        assertTrue(NavigationPolicy.Pending().empty)
    }

    @Test fun onlyCommittedDestinationsExtendPageHistory() {
        val original = listOf("chat")
        val visited = NavigationPolicy.commitPageHistory(original, "settings")
        assertEquals(listOf("chat", "settings"), visited)
        assertSame(visited, NavigationPolicy.commitPageHistory(visited, "settings"))
        assertEquals(listOf("chat", "settings", "models"),
            NavigationPolicy.commitPageHistory(visited, "models"))
        val long = List(18) { "route-$it" }
        assertEquals(long.drop(1) + "next", NavigationPolicy.commitPageHistory(long, "next"))
    }

    @Test fun routeAndReturnHistoryHaveOneCanonicalOwner() {
        var stack = NavigationPolicy.restorePageHistory(listOf("home", "chat", "settings", "about"))
        assertEquals(listOf("chat", "settings"), stack)
        repeat(20) {
            assertEquals("settings", NavigationPolicy.currentPage(stack))
            stack = NavigationPolicy.backPageHistory(stack)
            assertEquals("chat", NavigationPolicy.currentPage(stack))
            stack = NavigationPolicy.commitPageHistory(stack, "settings")
        }
        assertEquals(listOf("chat"), NavigationPolicy.restorePageHistory(listOf("invalid", "search")))
        assertEquals(listOf("chat"), NavigationPolicy.backPageHistory(listOf("chat")))
    }

    @Test fun coldStartRouteIsSingleTaskHome() {
        assertEquals("chat", NavigationPolicy.startRoute)
        assertTrue(NavigationPolicy.isCommon(NavigationPolicy.startRoute))
        assertFalse(NavigationPolicy.isCommon("home"))
        assertEquals("chat", NavigationPolicy.canonicalRoute("home"))
        assertFalse("home" in UiFeatureCatalog.byRoute)
    }

    @Test fun newThreadAvailabilityMatchesAcrossTopBarAndSidebar() {
        // 其他会话正在运行也能继续新建；只有创建或切换的真实竞争状态需要阻断。
        assertNull(NavigationPolicy.newThreadBlockReason(false, false))
        assertEquals("正在创建会话，完成后可新建任务",
            NavigationPolicy.newThreadBlockReason(true, false))
        assertEquals("正在切换会话，完成后可新建任务",
            NavigationPolicy.newThreadBlockReason(false, true))
        assertEquals("正在创建会话，完成后可新建任务",
            NavigationPolicy.newThreadBlockReason(true, true))
    }

    @Test fun preciseSettingsSearchOpensActualControlContext() {
        val samples = mapOf(
            "字号" to ("appearance" to "font"),
            "深色" to ("appearance" to "theme"),
            "插件市场" to ("plugins" to "discover"),
            "远程主机" to ("environments" to "remote"),
            "API Key" to ("providers" to "custom"),
            "启动日志" to ("diagnostics" to "logs")
        )
        for ((query, expected) in samples) {
            val spot = NavigationPolicy.matchedSettingSpot(expected.first, query)
            assertNotNull("找不到具体设置项：$query", spot)
            assertEquals(expected.second, spot!!.target)
            SettingsDeepLink.select(spot.route, spot.target)
            assertNull(SettingsDeepLink.take("other"))
            assertEquals(spot.target, SettingsDeepLink.take(spot.route))
            assertNull(SettingsDeepLink.take(spot.route))
        }
        assertTrue(NavigationPolicy.settingsSpots.all { it.route in NavigationPolicy.settingsRoutes })
        // 搜索一级功能名称时应进入管理总览，只有明确的操作词才展开表单。
        assertNull(NavigationPolicy.matchedSettingSpot("providers", "模型服务商"))
        assertNull(NavigationPolicy.matchedSettingSpot("plugins", "插件"))
        assertNull(NavigationPolicy.matchedSettingSpot("appearance", "外观与交互"))
        assertEquals("logs", NavigationPolicy.matchedSettingSpot("diagnostics", "日志")?.target)
        pages.filter { it.id in NavigationPolicy.settingsRoutes }.forEach { page ->
            assertNull("完整页面名称不应触发具体操作：${page.title}",
                NavigationPolicy.matchedSettingSpot(page.id, page.title))
        }
        assertNull(NavigationPolicy.matchedSettingSpot("update", "应用更新"))
        assertEquals("limits", NavigationPolicy.matchedSettingSpot("usage", "额度")?.target)
        assertEquals("advanced", NavigationPolicy.matchedSettingSpot("config", "高级配置")?.target)
        assertEquals("check", NavigationPolicy.matchedSettingSpot("update", "检查更新")?.target)
        assertNull(NavigationPolicy.matchedSettingSpot("security", "权限方案"))
        assertEquals("chat", NavigationPolicy.canonicalRoute("security"))
        assertEquals(FeatureSurface.Inline, UiFeatureCatalog.find("security").surface)
        assertFalse(NavigationPolicy.isSettingsChild("security"))
        assertEquals("motion", NavigationPolicy.matchedSettingSpot("appearance", "减少动效")?.target)
        assertEquals("custom", NavigationPolicy.matchedSettingSpot(
            "providers", "配置模型服务商")?.target)
    }

    @Test fun settingsOverviewAvoidsDuplicateEntriesWithoutHidingSearchResults() {
        assertFalse(NavigationPolicy.showInSettingsGroup("account", ""))
        assertFalse(NavigationPolicy.showInSettingsGroup("diagnostics", ""))
        assertTrue(NavigationPolicy.showInSettingsGroup("account", "登录"))
        assertTrue(NavigationPolicy.showInSettingsGroup("diagnostics", "日志"))
        assertTrue(NavigationPolicy.showInSettingsGroup("plugins", ""))
        assertTrue(NavigationPolicy.showInSettingsGroup("environments", ""))
    }

    @Test fun commonNavigationRemainsCompact() {
        assertEquals(listOf("files", "settings"),
            NavigationPolicy.sidebarRoutes)
        assertFalse(NavigationPolicy.isCommon("approvals"))
        assertFalse(NavigationPolicy.isCommon("threads"))
        assertEquals(FeatureSurface.Page, UiFeatureCatalog.find("approvals").surface)
        assertEquals(FeatureSurface.Sheet, UiFeatureCatalog.find("threads").surface)
        assertFalse(NavigationPolicy.isCommon("review"))
        assertTrue(NavigationPolicy.isSettingsChild("plugins"))
        assertFalse(NavigationPolicy.isSettingsChild("terminal"))
        assertFalse(NavigationPolicy.isSettingsChild("review"))
        assertFalse(NavigationPolicy.isSettingsChild("threads"))
        assertFalse(NavigationPolicy.isDetailPage("threads"))
        assertTrue(NavigationPolicy.isDetailPage("approvals"))
        assertTrue(NavigationPolicy.isDetailPage("queue"))
        assertFalse(NavigationPolicy.isDetailPage("search"))
        assertTrue(NavigationPolicy.isDetailPage("terminal"))
        assertTrue(NavigationPolicy.isDetailPage("diff"))
        assertTrue(NavigationPolicy.isDetailPage("limits"))
        assertTrue(NavigationPolicy.isDetailPage("plugins"))
        assertFalse(NavigationPolicy.isDetailPage("home"))
        assertFalse(NavigationPolicy.isDetailPage("settings"))
        assertEquals(listOf("chat", "queue", "limits"),
            NavigationPolicy.pageHistory(listOf("home", "threads", "chat", "queue", "limits")))
        assertEquals(listOf("chat", "files"), NavigationPolicy.pageHistory(listOf("home", "chat", "files")))
        assertEquals(listOf("approvals"),
            NavigationPolicy.pageHistory(listOf("search", "approvals", "about")))
    }

    @Test fun userRoutesRemainRegisteredAndSettingsExcludeWorkActions() {
        assertEquals(30, UiFeatureCatalog.legacyRoutes.size)
        assertEquals(30, UiFeatureCatalog.legacyRoutes.distinct().size)
        assertEquals(5, NavigationPolicy.featureGroups.size)
        val settings = NavigationPolicy.settingsRoutes
        assertEquals(18, settings.size)
        assertEquals(settings.size, settings.distinct().size)
        assertTrue(settings.containsAll(listOf("models","usage","appearance","about","update")))
        assertFalse(settings.contains("limits")) // 兼容旧路由，但设置里只有一个用量与额度入口
        assertTrue(NavigationPolicy.matches("额度", "", "", "usage"))
        assertTrue(NavigationPolicy.matches("用量", "", "", "usage"))
        assertEquals(FeatureSurface.Page, UiFeatureCatalog.find("limits").surface)
        assertTrue(settings.none { it in listOf("goals","queue","review","search","diff","terminal", "hooks") })
        assertEquals(30, UiFeatureCatalog.legacyRoutes.count { it !in listOf("settings","update") })
    }

    @Test fun projectAndThreadToolsUseTheirOwnContext() {
        assertEquals(FeatureOwner.Workspace, UiFeatureCatalog.find("files").owner)
        assertEquals(FeatureOwner.Workspace, UiFeatureCatalog.find("terminal").owner)
        assertFalse(UiFeatureCatalog.requiresThread("files"))
        assertFalse(UiFeatureCatalog.requiresThread("terminal"))
        assertTrue(UiFeatureCatalog.requiresThread("review"))
        assertTrue(UiFeatureCatalog.requiresThread("queue"))
        assertTrue(UiFeatureCatalog.requiresThread("goals"))
        assertEquals(FeatureSurface.Reader, UiFeatureCatalog.find("diff").surface)
        assertEquals(FeatureSurface.Page, UiFeatureCatalog.find("queue").surface)
        assertEquals(FeatureOwner.Global, UiFeatureCatalog.find("search").owner)
    }

    @Test fun enginePreferencesSearchOnlyTheirOwningPage() {
        for (setting in EngineSettings.all) {
            assertEquals(setting.key, NavigationPolicy.matchedSettingSpot(setting.owner, setting.title)?.target)
            assertNull(NavigationPolicy.matchedSettingSpot("config", setting.title))
        }
        assertEquals(FeatureSurface.Page, UiFeatureCatalog.find("models").surface)
        assertEquals(FeatureSurface.Page, UiFeatureCatalog.find("appearance").surface)
        assertEquals("developer_instructions", NavigationPolicy.matchedSettingSpot("personalization", "自定义指令")?.target)
    }

    @Test fun settingsSearchResolvesCommonNamesToRegisteredDestinations() {
        val samples = mapOf(
            "API Key" to "providers", "字号" to "appearance",
            "日志" to "diagnostics", "升级" to "update", "远程主机" to "environments",
            "插件市场" to "plugins", "MCP服务器" to "mcp"
        )
        for ((query, destination) in samples) {
            assertTrue("设置搜索没有命中：$query",
                NavigationPolicy.matches(query, "", "", destination))
            assertNotNull(NavigationPolicy.matchedSettingTopic(destination, query))
        }
        assertTrue(NavigationPolicy.settingsTopics.all {
            it.route in NavigationPolicy.settingsRoutes
        })
        assertEquals("用量与额度",
            NavigationPolicy.matchedSettingTopic("usage", "额度"))
        assertFalse(NavigationPolicy.settingsRoutes.contains("limits"))
        assertFalse(NavigationPolicy.matches("免审批", "项目管理", "任务工具", "queue"))
        assertNull(NavigationPolicy.matchedSettingTopic("queue", "免审批"))
    }

    @Test fun contextSearchMatchesExactNamesAndDescriptions() {
        assertTrue(NavigationPolicy.matches("审批", "待审批操作", "审批详情", "approvals"))
        assertTrue(NavigationPolicy.matches("  权限 ", "权限与安全", "执行范围", "security"))
        assertFalse(NavigationPolicy.matches("文件", "账号登录", "会话", "account"))
    }
}
