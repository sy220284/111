package io.github.sy220284.codexandroid

import android.os.Build
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit
import java.util.UUID
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Runs in an actual Android emulator: starts the packaged executable and
 * negotiates a real JSON-RPC session, without requiring the user's login.
 */
@RunWith(AndroidJUnit4::class)
class CoreStartupInstrumentedTest {
    @Test fun damagedDraftIsPreservedWhenNewDraftIsCommitted() = runBlocking<Unit> {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val testStore = "draft-recovery-test-" + UUID.randomUUID()
        val context = object : android.content.ContextWrapper(app) {
            override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences =
                app.getSharedPreferences(testStore, mode)
        }
        try {
            val prefs = context.getSharedPreferences("drafts", android.content.Context.MODE_PRIVATE)
            val damaged = "{损坏的草稿索引"
            check(prefs.edit().putString("drafts", damaged).commit())
            val storage = DraftStorageController(context, this)
            assertEquals(mapOf("drafts" to damaged), prefs.all)
            storage.drafts.value = mapOf("current" to ComposerDraft(text = "新草稿"))
            storage.persistCurrent()
            val recovered = prefs.all.entries.single { it.key.startsWith("drafts-recovery-") }
            assertEquals(damaged, recovered.value)
            storage.drafts.value = mapOf("current" to ComposerDraft(text = "继续编辑"))
            storage.persistCurrent()
            assertEquals("继续编辑", DraftPersistence.restore(context).drafts.getValue("current").text)
            assertEquals(damaged, prefs.all[recovered.key])
        } finally { app.deleteSharedPreferences(testStore) }
    }

    @Test fun draftRecordsMigrateIndependentlyAndPreserveDamagedEntry() = runBlocking<Unit> {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val testStore = "draft-record-test-" + UUID.randomUUID()
        val context = object : android.content.ContextWrapper(app) {
            override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences =
                app.getSharedPreferences(testStore, mode)
        }
        try {
            val prefs = context.getSharedPreferences("drafts", 0)
            val old = mapOf("a" to ComposerDraft("old a"), "b" to ComposerDraft("old b"))
            check(prefs.edit().putString("drafts", DraftPersistence.encode(old)).commit())
            val storage = DraftStorageController(context, this)
            assertEquals(old, storage.drafts.value)
            storage.persistCurrent()
            assertTrue(!prefs.contains("drafts"))
            val b = DraftPersistence.ENTRY_PREFIX + "b"
            val originalB = prefs.getString(b, null)
            storage.drafts.value = old + ("a" to ComposerDraft("new a"))
            storage.persistCurrent()
            assertEquals(originalB, prefs.getString(b, null))
            check(prefs.edit().putString(b, "{broken").commit())
            val reopened = DraftStorageController(context, this)
            assertEquals(mapOf("a" to ComposerDraft("new a")), reopened.drafts.value)
            reopened.persistCurrent()
            assertTrue(!prefs.contains(b))
            assertTrue(prefs.all.any { (key, value) ->
                key.startsWith("drafts-recovery-") && value.toString().contains("{broken")
            })
            assertEquals(reopened.drafts.value, DraftPersistence.restore(context).drafts)
        } finally { app.deleteSharedPreferences(testStore) }
    }

    @Test fun nativeFeatureDirectoryAndPersistentSwitchRoundTrip() = runBlocking<Unit> {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val config = File(app.filesDir, "codex-home/config.toml")
        val original = config.takeIf { it.isFile }?.readBytes()
        val initial = CodexConnection(app)
        var reopened: CodexConnection? = null
        suspend fun read(bridge: CodexConnection): List<CoreFeatureSwitch> {
            val rows = mutableListOf<CoreFeatureSwitch>()
            val seen = mutableSetOf<String>()
            var cursor: String? = null
            do {
                val response = bridge.request("experimentalFeature/list", capabilityPageParams(cursor))
                val data = response.getJSONArray("data")
                for (i in 0 until data.length()) rows.add(FeatureSwitchPolicy.parse(data.getJSONObject(i)))
                cursor = response.value("nextCursor").takeIf { it.isNotBlank() }
                check(cursor == null || seen.add(cursor))
            } while (cursor != null)
            assertEquals(rows.size, rows.map { it.name }.toSet().size)
            return rows
        }
        try {
            withTimeout(90_000L) {
                initial.connect()
                val rows = read(initial)
                assertEquals(231, rows.size)
                org.junit.Assert.assertTrue(rows.any { it.name == "guardianv2.thread_context" })
                FeatureSwitchPolicy.preferred.forEach { key ->
                    org.junit.Assert.assertTrue("Android default missing: $key", rows.single { it.name == key }.defaultEnabled)
                }
                val name = "suppress_model_change_announcements"
                val target = !rows.single { it.name == name }.enabled
                val response = initial.request("config/read", JSONObject().put("includeLayers", true))
                val version = response.objects("layers").firstOrNull {
                    it.optJSONObject("name")?.let { layer ->
                        layer.optString("type") == "user" && layer.value("profile").isBlank()
                    } == true
                }?.value("version")?.takeIf { it.isNotBlank() }
                assertEquals("ok", initial.request("config/batchWrite",
                    FeatureSwitchPolicy.writeParams(name, target, version)).optString("status"))
                assertEquals(target, read(initial).single { it.name == name }.enabled)
                initial.close()
                val next = CodexConnection(app)
                reopened = next
                next.connect()
                assertEquals(target, read(next).single { it.name == name }.enabled)
            }
        } finally {
            reopened?.close()
            initial.close()
            if (original != null) config.writeBytes(original) else if (config.exists()) {
                check(config.delete()) { "test configuration cleanup failed" }
            }
        }
    }

    @Test fun nativeCoreDiscoversAndCallsAndroidPreviewMcp() = runBlocking<Unit> {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val bridge = CodexConnection(app)
        val host = ModelPreviewMcpServer { args, meta ->
            val (path, line) = ModelPreviewPolicy.target(args)
            check(path == "demo.txt" && line == 2)
            JSONObject().put("status", "queued").put("threadId", ModelPreviewPolicy.thread(meta))
        }
        try {
            host.launch()
            withTimeout(90000) {
                bridge.connect()
                val workspace = WorkspaceStorage.root(app)
                val params = JSONObject().put("cwd", workspace.absolutePath)
                    .put("config", JSONObject().put("mcp_servers." + ModelPreviewMcpServer.NAME, host.config()))
                val id = bridge.request("thread/start", params).getJSONObject("thread").getString("id")
                // A real loaded, idle session must rejoin without overwriting
                // its runtime config; the preview registration must survive.
                assertTrue(ThreadResumeAdmission.isLoaded(id) { cursor ->
                    bridge.request("thread/loaded/list", JSONObject().apply { cursor?.let { put("cursor", it) } })
                })
                val resumed = bridge.request("thread/resume",
                    ThreadResumeAdmission.params(id, workspace.absolutePath, false, true))
                    .getJSONObject("thread")
                assertEquals(id, resumed.getString("id"))
                assertEquals(workspace.canonicalPath, File(resumed.getString("cwd")).canonicalPath)
                val statusParams = CatalogRequestContract.mcpStatus(id).put("serverName", ModelPreviewMcpServer.NAME)
                var ready = false
                repeat(12) {
                    if (!ready) {
                        val status = bridge.request("mcpServerStatus/list", statusParams)
                        ready = records(status).any { row -> row.optString("name") == ModelPreviewMcpServer.NAME &&
                            row.optJSONObject("tools")?.has(ModelPreviewMcpServer.TOOL) == true &&
                            row.optJSONObject("serverCapabilities")?.has("resources") == true &&
                            row.optJSONArray("resources")?.length() == 0 &&
                            row.optJSONArray("resourceTemplates")?.length() == 0 }
                        if (!ready) kotlinx.coroutines.delay(500)
                    }
                }
                org.junit.Assert.assertTrue("native MCP tool discovery did not find Android preview", ready)
                val result = bridge.request("mcpServer/tool/call", JSONObject().put("threadId", id)
                    .put("server", ModelPreviewMcpServer.NAME).put("tool", ModelPreviewMcpServer.TOOL)
                    .put("arguments", JSONObject("""{"target":{"type":"file","path":"demo.txt","line":2}}"""))
                    .put("_meta", JSONObject().put("threadId", id)))
                org.junit.Assert.assertFalse(result.optBoolean("isError"))
                assertEquals("queued", result.getJSONObject("structuredContent").getString("status"))
                assertEquals(id, result.getJSONObject("structuredContent").getString("threadId"))
            }
        } finally {
            bridge.close()
            host.stop()
        }
    }

    @Test fun androidRemoteDeliveryReadsActualExecutorFile() = runBlocking<Unit> {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val root = File(app.cacheDir, "remote-delivery-" + UUID.randomUUID()).apply { check(mkdirs()) }
        val workspace = File(root, "workspace").apply { check(mkdir()) }
        val home = File(root, "home").apply { check(mkdir()) }
        val expected = ByteArray(4096) { (it % 251).toByte() }
        File(workspace, "receipt.bin").writeBytes(expected)
        val large = ByteArray(9 * 1024 * 1024 + 7) { (it % 239).toByte() }
        val largeFile = File(workspace, "large.bin").apply { writeBytes(large) }
        File(workspace, "empty.bin").createNewFile()
        val secret = File(root, "outside.bin").apply { writeText("outside workspace") }
        android.system.Os.symlink(secret.absolutePath, File(workspace, "escape.bin").absolutePath)
        File(workspace, "nested").apply { mkdir(); File(this, "readme.txt").writeText("nested") }
        val outsideDirectory = File(root, "outside-directory").apply {
            check(mkdir())
            File(this, "nested").apply { check(mkdir()); File(this, "secret.txt").writeText("outside") }
        }
        android.system.Os.symlink(outsideDirectory.absolutePath, File(workspace, "escape-dir").absolutePath)
        val port = ServerSocket(0).use { it.localPort }
        // The upstream App Server accepts its own options, not the full Codex CLI subcommands.
        val executable = File(app.applicationInfo.nativeLibraryDir, "libcodex_test_executor.so")
        check(executable.isFile && executable.canExecute()) { "缺少独立调试执行器：${executable.absolutePath}" }
        val log = File(root, "executor.log")
        val executor = ProcessBuilder(executable.absolutePath, "--listen", "ws://127.0.0.1:$port")
            .directory(workspace).redirectErrorStream(true).redirectOutput(log).apply {
                environment()["CODEX_HOME"] = home.absolutePath
                environment()["HOME"] = home.absolutePath
                environment()["TMPDIR"] = root.absolutePath
                environment()["LD_LIBRARY_PATH"] = app.applicationInfo.nativeLibraryDir
                environment()["SHELL"] = "/system/bin/sh"
            }.start()
        val bridge = CodexConnection(app)
        try {
            withTimeout(90000) {
                var listening = false
                repeat(100) {
                    if (!listening) {
                        check(executor.isAlive) { "真实远端执行器启动失败：" + log.readText().takeLast(2000) }
                        listening = runCatching { Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 200) } }.isSuccess
                        if (!listening) kotlinx.coroutines.delay(100)
                    }
                }
                check(listening) { "真实执行器未监听" }
                bridge.connect()
                val id = "delivery-executor"
                bridge.request("environment/add", JSONObject().put("environmentId", id)
                    .put("execServerUrl", "ws://127.0.0.1:$port"))
                val info = bridge.request("environment/info", JSONObject().put("environmentId", id))
                val cwd = info.getString("cwd")
                assertEquals(workspace.canonicalPath, File(java.net.URI(cwd)).canonicalPath)
                suspend fun read(path: String) = bridge.request("android/remoteFile/read", JSONObject()
                    .put("environmentId", id).put("workspaceUri", cwd).put("relativePath", path))
                val reply = read("receipt.bin")
                assertEquals(id, reply.getString("environmentId"))
                org.junit.Assert.assertArrayEquals(expected, android.util.Base64.decode(reply.getString("dataBase64"), android.util.Base64.NO_WRAP))
                for (path in listOf("../outside.bin", "escape.bin", "/outside.bin")) {
                    org.junit.Assert.assertTrue("真实核心接受了不允许的路径：$path", runCatching { read(path) }.isFailure)
                }
                suspend fun directory(path: String) = bridge.request("android/remoteFile/listDirectory", JSONObject()
                    .put("environmentId", id).put("workspaceUri", cwd).put("relativePath", path))
                val listing = directory("")
                assertEquals(id, listing.getString("environmentId"))
                assertEquals(cwd, listing.getString("pathUri"))
                val entries = listing.getJSONArray("entries")
                val kinds = (0 until entries.length()).associate {
                    val item = entries.getJSONObject(it)
                    item.getString("name") to item.getString("kind")
                }
                assertEquals("directory", kinds["nested"])
                assertEquals("file", kinds["receipt.bin"])
                assertEquals("other", kinds["escape-dir"])
                assertEquals("other", kinds["escape.bin"])
                assertEquals("readme.txt", directory("nested").getJSONArray("entries").getJSONObject(0).getString("name"))
                for (path in listOf("..", "escape-dir", "escape-dir/nested", "receipt.bin", "/")) {
                    org.junit.Assert.assertTrue("目录读取接受了不安全路径：$path", runCatching { directory(path) }.isFailure)
                }
                suspend fun chunk(path: String, offset: Long = 0, version: String? = null) =
                    bridge.request("android/remoteFile/readChunk", JSONObject().put("environmentId", id)
                        .put("workspaceUri", cwd).put("relativePath", path).put("offset", offset)
                        .put("version", version ?: JSONObject.NULL))
                val first = chunk("large.bin")
                val version = first.getString("version")
                val digest = java.security.MessageDigest.getInstance("SHA-256")
                val expectedSha = RemoteTransferCheckpoint.hex(digest.digest(large))
                assertEquals(expectedSha, first.getString("sha256"))
                assertEquals(large.size.toLong(), first.getLong("size"))
                assertEquals(0L, first.getLong("offset"))
                val store = RemoteTransferCheckpoint(File(root, "staging"))
                val source = RemoteTransferCheckpoint.Source("test-thread", large.size.toLong(), expectedSha)
                val partial = store.begin(source)
                fun bytes(receipt: JSONObject) = android.util.Base64.decode(receipt.getString("dataBase64"), android.util.Base64.NO_WRAP)
                store.append(partial, 0, bytes(first))
                val restarted = chunk("large.bin")
                assertEquals(expectedSha, restarted.getString("sha256"))
                val resumed = store.begin(source)
                assertEquals(1024 * 1024L, resumed.offset)
                while (resumed.offset < source.size) {
                    val offset = resumed.offset
                    val receipt = chunk("large.bin", offset, restarted.getString("version"))
                    assertEquals(offset, receipt.getLong("offset"))
                    assertEquals(source.size, receipt.getLong("size"))
                    assertEquals(version, receipt.getString("version"))
                    org.junit.Assert.assertTrue(receipt.isNull("sha256"))
                    store.append(resumed, offset, bytes(receipt))
                }
                store.verify(resumed)
                org.junit.Assert.assertArrayEquals(large, resumed.file.readBytes())
                val empty = chunk("empty.bin")
                assertEquals(0L, empty.getLong("size"))
                assertEquals(RemoteTransferCheckpoint.hex(digest.digest(byteArrayOf())), empty.getString("sha256"))
                assertEquals("", empty.getString("dataBase64"))
                for (bad in listOf("../outside.bin", "escape.bin", "/outside.bin")) {
                    org.junit.Assert.assertTrue("分块读取接受了不允许的路径：$bad", runCatching { chunk(bad) }.isFailure)
                }
                org.junit.Assert.assertTrue(runCatching { chunk("large.bin", 1) }.isFailure)
                largeFile.appendBytes(byteArrayOf(1))
                org.junit.Assert.assertTrue("源文件变化后仍接受旧断点", runCatching { chunk("large.bin", 1024 * 1024L, version) }.isFailure)

            }
        } finally {
            bridge.close()
            executor.destroy()
            if (!executor.waitFor(5, TimeUnit.SECONDS)) executor.destroyForcibly()
            java.nio.file.Files.deleteIfExists(File(workspace, "escape-dir").toPath())
            java.nio.file.Files.deleteIfExists(File(workspace, "escape.bin").toPath())
            root.deleteRecursively()
        }
    }

    @Test fun androidRemoteDeliveryRejectsLocalAndUnknownEnvironment() = runBlocking<Unit> {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val bridge = CodexConnection(app)
        try {
            withTimeout(90000) {
                bridge.connect()
                for ((id, expected) in listOf("local" to "remote environment required", "missing-delivery-test" to "unknown remote environment")) {
                    val failure = runCatching {
                        bridge.request("android/remoteFile/read", JSONObject().put("environmentId", id)
                            .put("workspaceUri", "file:///tmp").put("relativePath", "file.txt"))
                    }.exceptionOrNull()
                    org.junit.Assert.assertTrue("真实核心没有返回预期拒绝：$failure", failure?.message?.contains(expected) == true)
                }
            }
        } finally { bridge.close() }
    }

    @Test fun nativeDeltaPatcherLoadsAndRejectsCorruptPatch() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val library = File(app.applicationInfo.nativeLibraryDir, "libhpatchz.so")
        org.junit.Assert.assertTrue("HDiffPatch JNI missing: ${library.path}", library.isFile)
        val root = File(app.cacheDir, "update-patcher-test").apply { mkdirs() }
        val original = File(root, "original")
        val invalid = File(root, "invalid.hpatch")
        val output = File(root, "output")
        try {
            original.writeText("old-111-release")
            invalid.writeText("invalid patch payload")
            val result = com.github.sisong.HPatch.patch(
                original.absolutePath, invalid.absolutePath, output.absolutePath,
                1024 * 1024L, 1, true
            )
            org.junit.Assert.assertTrue("Corrupt delta was accepted", result != 0)
        } finally {
            original.delete()
            invalid.delete()
            output.delete()
        }
    }

    @Test fun nativeDeltaPatcherRestoresRealWindowZstdFixture() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext
        val assets = instrumentation.context.assets
        val root = File(app.cacheDir, "update-real-delta-test").apply { mkdirs() }
        val source = File(root, "old.apk")
        val patch = File(root, "delta.hpatch")
        val target = File(root, "new.apk")
        try {
            assets.open("update-old.bin").use { source.writeBytes(it.readBytes()) }
            assets.open("update-delta.hpatch").use { patch.writeBytes(it.readBytes()) }
            val expected = assets.open("update-new.bin").use { it.readBytes() }
            val code = com.github.sisong.HPatch.patch(
                source.absolutePath, patch.absolutePath, target.absolutePath,
                8L * 1024 * 1024, 2, true
            )
            assertEquals("HDiffPatch -WD zstd xxh128 restore returned $code", 0, code)
            org.junit.Assert.assertArrayEquals("Reconstructed content must match the release target",
                expected, target.readBytes())
        } finally {
            source.delete()
            patch.delete()
            target.delete()
        }
    }

    @Test fun bundledNativeGitCanTrackLocalProject() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val bin = NativeToolInstaller.prepare(app)
        val workspace = WorkspaceStorage.root(app)
        val folder = File(workspace, "git-android-verification").apply { mkdirs() }
        val file = File(folder, "CODEX-VERIFIED.txt")
        file.writeText("codex git android test")
        val shell = "git init -q && git add CODEX-VERIFIED.txt && " +
            "git -c user.name=Codex -c user.email=codex@example.invalid " +
            "commit -qm verified && git status --porcelain && git log -1 --format=%s"
        val process = ProcessBuilder("/system/bin/sh", "-c", shell)
            .directory(folder)
            .redirectErrorStream(true)
            .apply { DeveloperRuntime.configure(app, bin, environment()) }
            .start()
        try {
            val ended = process.waitFor(30, TimeUnit.SECONDS)
            org.junit.Assert.assertTrue("Native Git did not finish", ended)
            val output = process.inputStream.bufferedReader().readText()
            assertEquals("Native Git failed: $output", 0, process.exitValue())
            org.junit.Assert.assertTrue("No persisted commit: $output",
                output.lines().any { it.trim() == "verified" })
        } finally {
            process.destroyForcibly()
            WorkspaceFileActions.delete(workspace, folder)
        }
    }

    @Test fun bundledRipgrepSearchesAndroidProjectWorkspace() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val bin = NativeToolInstaller.prepare(app)
        val workspace = WorkspaceStorage.root(app)
        val fixture = File(workspace, "rg-native-integration.txt")
        fixture.writeText("codex-rg-native-confirmation\n")
        val process = ProcessBuilder("/system/bin/sh", "-c",
            "rg --no-config --line-number codex-rg-native-confirmation rg-native-integration.txt")
            .directory(workspace)
            .redirectErrorStream(true)
            .apply { DeveloperRuntime.configure(app, bin, environment()) }
            .start()
        try {
            val finished = process.waitFor(30, TimeUnit.SECONDS)
            org.junit.Assert.assertTrue("ripgrep execution timed out", finished)
            val result = process.inputStream.bufferedReader().readText()
            assertEquals("ripgrep failed on Android: $result", 0, process.exitValue())
            org.junit.Assert.assertTrue("ripgrep did not find the test file: $result",
                result.contains("1:codex-rg-native-confirmation"))
        } finally {
            process.destroyForcibly()
            fixture.delete()
        }
    }

    @Test fun bundledCodeModeHostCanInitializeV8OnAndroid() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val host = File(app.applicationInfo.nativeLibraryDir, "libcodex_code_mode_host.so")
        org.junit.Assert.assertTrue("Missing Code Mode Host: ${host.path}", host.isFile)
        val process = ProcessBuilder(host.absolutePath, "--android-v8-self-test")
            .redirectErrorStream(true).start()
        try {
            val finished = process.waitFor(25, TimeUnit.SECONDS)
            org.junit.Assert.assertTrue("Host V8 initialization timed out", finished)
            val output = process.inputStream.bufferedReader().readText()
            assertEquals("Host failed to initialize Android V8: $output", 0, process.exitValue())
            org.junit.Assert.assertTrue("No positive V8 initialization marker: $output",
                output.contains("codex-android-v8-initialized"))
            org.junit.Assert.assertTrue("Sandbox V8 was not enabled: $output",
                output.contains("codex-android-v8-sandbox-enabled"))
        } finally {
            process.destroyForcibly()
        }
    }

    @Test fun bundledCodeModeHostStartsAndServesHealthcheck() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val host = File(app.applicationInfo.nativeLibraryDir, "libcodex_code_mode_host.so")
        org.junit.Assert.assertTrue("Missing Code Mode Host: ${host.path}", host.isFile)
        val port = ServerSocket(0).use { it.localPort }
        val process = ProcessBuilder(host.absolutePath, "--listen", "grpc://127.0.0.1:$port")
            .start()
        try {
            var healthy = false
            var observation = "Host did not answer"
            for (attempt in 0 until 40) {
                if (!process.isAlive) {
                    observation = "Host exited with code ${process.exitValue()}"
                    break
                }
                try {
                    Socket().use { socket ->
                        socket.connect(InetSocketAddress("127.0.0.1", port), 300)
                        socket.soTimeout = 1000
                        socket.getOutputStream().write(
                            "GET /healthz HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n"
                                .toByteArray(Charsets.US_ASCII)
                        )
                        val response = socket.getInputStream().bufferedReader().readLine()
                        observation = response ?: "Empty HTTP health response"
                        healthy = response?.contains(" 200 ") == true
                    }
                    if (healthy) break
                } catch (error: IOException) {
                    observation = error.message ?: error.javaClass.simpleName
                }
                Thread.sleep(200)
            }
            org.junit.Assert.assertTrue("Code Mode Host failed to start on Android: $observation", healthy)
        } finally {
            process.destroyForcibly()
            process.waitFor(5, TimeUnit.SECONDS)
        }
    }

    @Test fun bundledCoreCanPrintVersionOnAndroid() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val binary = File(app.applicationInfo.nativeLibraryDir, "libcodex_server.so")
        org.junit.Assert.assertTrue("Missing native core: " + binary.path, binary.isFile)
        val process = ProcessBuilder(binary.absolutePath, "--version")
            .redirectErrorStream(true).start()
        try {
            val finished = process.waitFor(15, TimeUnit.SECONDS)
            org.junit.Assert.assertTrue("Codex binary --version hung on Android", finished)
            val output = process.inputStream.bufferedReader().readText()
            org.junit.Assert.assertEquals("Codex --version exit code; output=" + output, 0, process.exitValue())
            org.junit.Assert.assertTrue("No version text: " + output, output.isNotBlank())
        } finally {
            process.destroyForcibly()
        }
    }

    @Test fun localProjectRegistryAndThreadBindingWorkOnRealCore() = runBlocking<Unit> {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val bridge = CodexConnection(app)
        val workspace = WorkspaceStorage.root(app)
        val name = "Android 验证 " + UUID.randomUUID()
        try {
            withTimeout(90_000L) {
                bridge.connect()
                val created = bridge.request("project/create",
                    ProjectRequestContract.create(workspace, workspace, name))
                val project = created.getJSONObject("project")
                val projectId = project.getString("id")
                assertEquals(name, project.getString("name"))
                val read = bridge.request("project/read",
                    ProjectRequestContract.read(projectId))
                assertEquals(projectId, read.getJSONObject("project").getString("id"))
                val started = bridge.request("thread/start",
                    ProjectRequestContract.threadStart(workspace, projectId, ""))
                assertEquals(projectId, started.getJSONObject("thread").getString("projectId"))
                val updated = bridge.request("project/update",
                    ProjectRequestContract.rename(projectId, "Android 修改验证"))
                assertEquals("Android 修改验证",
                    updated.getJSONObject("project").getString("name"))
                val listed = bridge.request("project/list",
                    JSONObject().put("limit", 100))
                org.junit.Assert.assertTrue("Created project missing from registry",
                    records(listed).any { it.optString("id") == projectId })
                bridge.request("project/delete", ProjectRequestContract.read(projectId))
            }
        } finally {
            bridge.close()
        }
    }

    @Test fun androidPtySupportsInteractiveInputAndResize() = runBlocking<Unit> {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val bridge = CodexConnection(app)
        try {
            withTimeout(90_000L) {
                bridge.connect()
                val root = WorkspaceStorage.root(app)
                val id = UUID.randomUUID().toString()
                val ready = CompletableDeferred<Unit>()
                val resultText = CompletableDeferred<Unit>()
                val allowFinalOutput = CompletableDeferred<Unit>()
                val epoch = requireNotNull(bridge.connectedSession.value)
                var state = TerminalSessionState.start(id, "PTY integration", tty = true)
                val job = async {
                    bridge.requestTerminalCommand(TerminalSessionContract.execute(
                        "if [ -t 0 ]; then printf pty-ready; read value; " +
                            "printf pty-done; else exit 7; fi",
                        root.absolutePath, id, tty = true
                    ), epoch, { true }) { params ->
                        val updated = state.append(params)
                        if (updated.stdoutText.contains("pty-done")) {
                            resultText.complete(Unit)
                            allowFinalOutput.await()
                        }
                        state = updated
                        if (state.stdoutText.contains("pty-ready")) ready.complete(Unit)
                    }
                }
                try {
                    withTimeout(20_000L) { ready.await() }
                    bridge.request("command/exec/resize", TerminalSessionContract.resize(id, 36, 105))
                    bridge.request("command/exec/write", TerminalSessionContract.write(id, "confirmed"))
                    withTimeout(20_000L) {
                        resultText.await()
                        bridge.activeRpcRequests.first { it.isEmpty() }
                    }
                    org.junit.Assert.assertFalse("退出回执不能越过尚未提交的最后一段输出", job.isCompleted)
                } finally {
                    allowFinalOutput.complete(Unit)
                }
                val result = withTimeout(20_000L) { job.await() }
                org.junit.Assert.assertTrue("PTY 输出不完整：" + state.stdoutText, state.stdoutText.contains("pty-done"))
                assertEquals("PTY command failed: " + state.stdoutText, 0, result.getInt("exitCode"))
            }
        } finally {
            bridge.close()
        }
    }

    @Test fun localThreadCanStartAndBeReadWithoutCloudLogin() = runBlocking<Unit> {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val bridge = CodexConnection(app)
        try {
            withTimeout(90_000L) {
                bridge.connect()
                val workspace = WorkspaceStorage.root(app)
                val created = bridge.request("thread/start",
                    JSONObject().put("cwd", workspace.absolutePath))
                val id = created.getJSONObject("thread").getString("id")
                org.junit.Assert.assertTrue("Thread id empty", id.isNotBlank())
                val read = bridge.request("thread/read",
                    JSONObject().put("threadId", id).put("includeTurns", false))
                assertEquals(id, read.getJSONObject("thread").getString("id"))
            }
        } catch (failure: Exception) {
            throw AssertionError("Offline thread lifecycle failed; status=" +
                bridge.status.value + "; stderr=" + bridge.recentStderr.value.joinToString(" / "), failure)
        } finally {
            bridge.close()
        }
    }

    @Test fun realCoreCrashRecoversWithoutReplayingAndRejectsRetiredSession() = runBlocking<Unit> {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        var child: Process? = null
        val bridge = CodexConnection(app) { builder -> builder.start().also { child = it } }
        try {
            withTimeout(120_000L) {
                bridge.connect()
                val old = checkNotNull(bridge.connectedSession.value)
                val userAgent = checkNotNull(bridge.runtimeUserAgent.value)
                val version = Regex("""/([0-9]+\.[0-9]+\.[0-9]+)(?:[-+ /]|$)""").find(userAgent)?.groupValues?.get(1)
                org.junit.Assert.assertNotNull("真实核心 User-Agent 应报告编译版本", version)
                org.junit.Assert.assertNotEquals("0.0.0", version)
                val first = checkNotNull(child)
                assertNotNull(bridge.request("account/read"))
                first.destroyForcibly()
                bridge.connectedSession.first { it == null }
                org.junit.Assert.assertFalse(first.isAlive)
                bridge.connect()
                val current = checkNotNull(bridge.connectedSession.value)
                org.junit.Assert.assertTrue(current > old)
                org.junit.Assert.assertNotSame(first, child)
                try {
                    bridge.request("account/read", expectedSession = old)
                    org.junit.Assert.fail("Retired request was redirected to the replacement core")
                } catch (failure: IllegalStateException) {
                    org.junit.Assert.assertTrue(failure.message.orEmpty().contains("切换"))
                }
                assertNotNull(bridge.request("account/read", expectedSession = current))
            }
        } finally {
            bridge.close()
        }
    }

    @Test fun reservedRestartWaitsForConfirmedProcessExitBeforeCredentialChange() = runBlocking<Unit> {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val allowExitReceipt = java.util.concurrent.CountDownLatch(1)
        val boundedWait = CompletableDeferred<Unit>()
        var realChild: Process? = null
        // Keep a real native child and its real pipes. Delay only the observed exit
        // receipt to exercise the slow-retirement path deterministically.
        val bridge = CodexConnection(app) { builder ->
            val actual = builder.start().also { realChild = it }
            object : Process() {
                override fun getOutputStream() = actual.outputStream
                override fun getInputStream() = actual.inputStream
                override fun getErrorStream() = actual.errorStream
                override fun exitValue() = actual.exitValue()
                override fun isAlive() = actual.isAlive
                override fun destroy() = actual.destroy()
                override fun destroyForcibly(): Process {
                    actual.destroyForcibly()
                    return this
                }
                override fun waitFor(): Int {
                    val exit = actual.waitFor()
                    allowExitReceipt.await()
                    return exit
                }
                override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
                    boundedWait.complete(Unit)
                    return false
                }
            }
        }
        try {
            withTimeout(90_000L) {
                bridge.connect()
                org.junit.Assert.assertTrue(bridge.reserveRestart())
                try {
                    val close = async(Dispatchers.IO) { bridge.closeForRestart { true } }
                    boundedWait.await()
                    org.junit.Assert.assertNull("凭据变更不能先于旧内核退出确认",
                        kotlinx.coroutines.withTimeoutOrNull(500L) { close.await(); true })
                    org.junit.Assert.assertTrue(bridge.retirementBusy.value)
                    allowExitReceipt.countDown()
                    close.await()
                    org.junit.Assert.assertFalse(checkNotNull(realChild).isAlive)
                    org.junit.Assert.assertNull(bridge.connectedSession.value)
                    org.junit.Assert.assertFalse(bridge.retirementBusy.value)
                } finally {
                    allowExitReceipt.countDown()
                    bridge.releaseRestart()
                }
            }
        } finally {
            allowExitReceipt.countDown()
            bridge.close()
        }
    }

    @Test fun bundledDeveloperToolsActuallyExecute() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val tools = NativeToolInstaller.prepare(app)
        val ripgrepVersion = "16.0.0"
        val command = """set -e
            case ":${'$'}PATH:" in *":${'$'}PYTHONUSERBASE/bin:"*) ;; *) exit 91 ;; esac
            case ":${'$'}PATH:" in *":${'$'}npm_config_prefix/bin:"*) ;; *) exit 92 ;; esac
            test -d "${'$'}PYTHONUSERBASE/bin"
            test -d "${'$'}npm_config_prefix/bin"
            git --version | grep -F 2.56.1
            curl --version | grep -F 8.23.0
            jq -n '1+1' | grep -x 2
            jq --version | grep -F 1.8.2
            rg --version | grep -F "$ripgrepVersion"
            python3 --version | grep -F 3.14.10
            python3 -c 'import ssl, sqlite3, json; assert json.loads("42") == 42'
            python3 -m pip --version | grep -F 26.3
            pip --version | grep -F 26.3
            node --version | grep -F 26.13.1
            node -e 'if (require("node:crypto").createHash("sha256").update("111").digest("hex").length !== 64) process.exit(1)'
            npm --version | grep -x 12.2.3
            printf developer-runtime-ok
        """.trimIndent()
        val process = ProcessBuilder("/system/bin/sh", "-c", command)
            .directory(WorkspaceStorage.root(app)).redirectErrorStream(true)
            .apply { DeveloperRuntime.configure(app, tools, environment()) }.start()
        try {
            org.junit.Assert.assertTrue("Developer tools timed out", process.waitFor(90, java.util.concurrent.TimeUnit.SECONDS))
            val output = process.inputStream.bufferedReader().readText()
            assertEquals(output, 0, process.exitValue())
            org.junit.Assert.assertTrue(output, output.contains("developer-runtime-ok"))
        } finally { process.destroyForcibly() }
    }

    /** Real Codex command RPC, not only a ProcessBuilder version probe. The dedicated
     * test device uses a disposable workspace and digest-locked, pure-language packages. */
    @Test fun bundledDeveloperPackagesAndHttpsUseRealCore() = runBlocking<Unit> {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val bridge = CodexConnection(app)
        val work = File(WorkspaceStorage.root(app), "runtime-probe-" + UUID.randomUUID())
        check(work.mkdir())
        try {
            File(work, "python-requirements.txt").writeText(
                "packaging==26.3 --hash=sha256:d7193f7c8e4e93f444fde0262bf90af30e16fa0ad0ad44cb553c87339b23cd1c\n")
            val node = File(work, "node").apply { check(mkdir()) }
            File(node, "package.json").writeText(JSONObject().put("name", "codex-runtime-probe")
                .put("version", "1.0.0").put("private", true)
                .put("dependencies", JSONObject().put("is-number", "7.0.0")).toString())
            val dependency = JSONObject().put("version", "7.0.0")
                .put("resolved", "https://registry.npmjs.org/is-number/-/is-number-7.0.0.tgz")
                .put("integrity", "sha512-41Cifkg6e8TylSpdtTpeLVMqvSBEVzTttHvERD741+pnZ8ANv0004MRL43QKPDlK9cGvNp6NZWZUBlbGXYxxng==")
            File(node, "package-lock.json").writeText(JSONObject()
                .put("name", "codex-runtime-probe").put("version", "1.0.0").put("lockfileVersion", 3)
                .put("requires", true).put("packages", JSONObject()
                    .put("", JSONObject().put("name", "codex-runtime-probe").put("version", "1.0.0")
                        .put("dependencies", JSONObject().put("is-number", "7.0.0")))
                    .put("node_modules/is-number", dependency)).toString())
            val script = """set -e
                git init -q local
                printf probe > local/probe.txt
                git -C local add probe.txt
                git -C local -c user.name=Probe -c user.email=probe@example.invalid commit -q --no-gpg-sign -m probe
                git -C local rev-parse --verify HEAD
                curl --fail --silent --show-error --location --proto '=https' --max-time 30 https://pypi.org/simple/packaging/ -o index.html
                test -s index.html
                python3 -m pip --isolated install --index-url https://pypi.org/simple --disable-pip-version-check --no-deps --only-binary=:all: --require-hashes --target python -r python-requirements.txt
                PYTHONPATH="${'$'}PWD/python" python3 -c 'import packaging; from packaging.version import Version; assert packaging.__version__ == "26.3" and Version("2.0") > Version("1.0")'
                (cd node && npm ci --ignore-scripts --no-audit --no-fund --registry=https://registry.npmjs.org/ --cache="${'$'}PWD/.npm-cache")
                node -e 'if (!require("./node/node_modules/is-number")(42) || require("./node/node_modules/is-number")("abc")) process.exit(1)'
                GIT_TERMINAL_PROMPT=0 git -c credential.helper= ls-remote --exit-code https://github.com/octocat/Hello-World.git HEAD
                printf developer-network-packages-ok
            """.trimIndent()
            withTimeout(240_000L) {
                bridge.connect()
                assertEquals(EngineStatus.Connected, bridge.status.value)
                val result = bridge.request("command/exec", JSONObject()
                    .put("command", JSONArray().put("/system/bin/sh").put("-c").put(script))
                    .put("cwd", work.absolutePath).put("timeoutMs", 180_000)
                    .put("outputBytesCap", 32_000)
                    .put("sandboxPolicy", JSONObject().put("type", "externalSandbox").put("networkAccess", "enabled")),
                    timeoutMillis = 200_000L)
                val stdout = result.optString("stdout")
                assertEquals(stdout + "\n" + result.optString("stderr"), 0, result.optInt("exitCode", -1))
                org.junit.Assert.assertTrue(stdout, stdout.contains("developer-network-packages-ok"))
            }
        } finally {
            bridge.close()
            check(work.deleteRecursively()) { "无法清理开发工具测试工作区" }
        }
    }

    /** Actual command RPC, real sockets and curl: HTTP rejection and stalled
     * response must fail with their real exit codes; the same core remains usable. */
    @Test fun realNetworkFailureAndTimeoutRecoverOnSameCore() = runBlocking<Unit> {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val bridge = CodexConnection(app)
        val server = ServerSocket(0, 4, java.net.InetAddress.getByName("127.0.0.1"))
        server.soTimeout = 90_000
        val service = async(Dispatchers.IO) {
            repeat(3) { index ->
                val accepted = try { server.accept() } catch (failure: java.net.SocketException) {
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    throw failure
                }
                accepted.use { connection ->
                    connection.soTimeout = 5_000
                    val reader = connection.getInputStream().bufferedReader(Charsets.US_ASCII)
                    check(reader.readLine()?.startsWith("GET /probe ") == true)
                    while (true) {
                        val line = reader.readLine() ?: error("Incomplete request")
                        if (line.isEmpty()) break
                    }
                    if (index == 1) {
                        // Keep the TCP connection open beyond curl's actual timeout.
                        Thread.sleep(1_800L)
                    } else {
                        val body = if (index == 0) "temporarily unavailable" else "network-restored"
                        val status = if (index == 0) "503 Service Unavailable" else "200 OK"
                        val response = "HTTP/1.1 $status\r\nContent-Length: " +
                            body.toByteArray(Charsets.US_ASCII).size + "\r\nConnection: close\r\n\r\n" + body
                        connection.getOutputStream().write(response.toByteArray(Charsets.US_ASCII))
                        connection.getOutputStream().flush()
                    }
                }
            }
        }
        try {
            withTimeout(90_000L) {
                bridge.connect()
                assertEquals(EngineStatus.Connected, bridge.status.value)
                suspend fun fetch(seconds: Int): JSONObject {
                    return bridge.request("command/exec", JSONObject()
                        .put("command", JSONArray().put("curl").put("--noproxy").put("*")
                            .put("--fail").put("--silent").put("--show-error")
                            .put("--connect-timeout").put("2").put("--max-time").put(seconds.toString())
                            .put("http://127.0.0.1:${server.localPort}/probe"))
                        .put("cwd", WorkspaceStorage.root(app).absolutePath)
                        .put("timeoutMs", 10_000)
                        .put("outputBytesCap", 16_000)
                        .put("sandboxPolicy", JSONObject().put("type", "externalSandbox")
                            .put("networkAccess", "enabled")), timeoutMillis = 15_000L)
                }
                val rejected = fetch(5)
                assertEquals(rejected.toString(), 22, rejected.getInt("exitCode"))
                val timedOut = fetch(1)
                assertEquals(timedOut.toString(), 28, timedOut.getInt("exitCode"))
                val recovered = fetch(5)
                assertEquals(recovered.toString(), 0, recovered.getInt("exitCode"))
                assertEquals("network-restored", recovered.getString("stdout").trim())
                assertEquals(EngineStatus.Connected, bridge.status.value)
                assertNotNull(bridge.request("account/read"))
                service.await()
            }
        } finally {
            service.cancel()
            server.close()
            service.join()
            bridge.close()
        }
    }

    @Test fun bundledCoreReportsAndroidCodeModeDefault() = runBlocking<Unit> {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val bridge = CodexConnection(app)
        try {
            withTimeout(90_000L) {
                bridge.connect()
                assertEquals(EngineStatus.Connected, bridge.status.value)
                var cursor: String? = null
                val seen = mutableSetOf<String>()
                var codeMode: JSONObject? = null
                var host: JSONObject? = null
                do {
                    val params = JSONObject().put("limit", 100)
                    cursor?.let { params.put("cursor", it) }
                    val response = bridge.request("experimentalFeature/list", params)
                    val features = response.getJSONArray("data")
                    for (i in 0 until features.length()) {
                        val item = features.getJSONObject(i)
                        when (item.getString("name")) {
                            "code_mode" -> codeMode = item
                            "code_mode_host" -> host = item
                        }
                    }
                    cursor = if (response.isNull("nextCursor")) null else response.getString("nextCursor")
                    cursor?.let { check(seen.add(it)) { "Repeated feature cursor" } }
                } while (cursor != null)
                assertEquals(true, checkNotNull(codeMode).getBoolean("defaultEnabled"))
                assertEquals(true, checkNotNull(host).getBoolean("defaultEnabled"))
            }
        } finally {
            bridge.close()
        }
    }

    @Test fun bundledCoreInitializesAndAnswersAccountRead() = runBlocking<Unit> {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val bridge = CodexConnection(app)
        try {
            withTimeout(90_000L) {
                bridge.connect()
                assertEquals(EngineStatus.Connected, bridge.status.value)
                val response = bridge.request("account/read")
                assertNotNull(response)
                val dir = WorkspaceStorage.root(app)
                val fixture = File(dir, "shared-storage-${UUID.randomUUID()}.txt")
                fixture.writeText("phone-file")
                try {
                val shellCommand = JSONObject()
                    .put("command", JSONArray()
                        .put("/system/bin/sh").put("-c")
                        .put("test \"$(cat '${fixture.name}')\" = phone-file && printf codex-write > '${fixture.name}' && printf codex-android-exec-ok"))
                    .put("cwd", dir.absolutePath)
                    .put("sandboxPolicy", JSONObject()
                        .put("type", "externalSandbox")
                        .put("networkAccess", "restricted"))
                    .put("timeoutMs", 15_000)
                val commandResult = bridge.request("command/exec", shellCommand)
                assertEquals("Android shell execution failed: " +
                    commandResult.optString("stderr"),
                    0, commandResult.optInt("exitCode", -1))
                assertEquals("codex-android-exec-ok",
                    commandResult.optString("stdout").trim())
                assertEquals("codex-write", fixture.readText())
                } finally {
                    fixture.delete()
                }
            }
        } catch (failure: Exception) {
            throw AssertionError(
                "Android Codex core start failed. ABI=" + Build.SUPPORTED_ABIS.joinToString() +
                "; status=" + bridge.status.value +
                "; recentStderr=" + bridge.recentStderr.value.joinToString(" / "),
                failure
            )
        } finally {
            bridge.close()
        }
    }
    @Test fun terminalStreamsUtf8AndAcceptsStdinOnRealAndroidCore() = runBlocking<Unit> {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val bridge = CodexConnection(app)
        try {
            withTimeout(90_000L) {
                bridge.connect()
                val root = WorkspaceStorage.root(app)
                val processId = UUID.randomUUID().toString()
                var output = TerminalSessionState.start(processId, "read user input")
                val ready = CompletableDeferred<Unit>()
                val replied = CompletableDeferred<Unit>()
                val collector = launch(start = CoroutineStart.UNDISPATCHED) {
                    bridge.events.collect { event ->
                        if (event.optString("method") == "command/exec/outputDelta") {
                            val params = event.optJSONObject("params") ?: return@collect
                            if (params.optString("processId") != processId) return@collect
                            output = output.append(params)
                            if (output.stdoutText.contains("ready")) ready.complete(Unit)
                            if (output.stdoutText.contains("ack:测试")) replied.complete(Unit)
                        }
                    }
                }
                try {
                    val job = async(Dispatchers.IO) {
                        bridge.request("command/exec",
                            TerminalSessionContract.execute(
                                "printf ready; read value; printf 'ack:%s' \"\$value\"",
                                root.absolutePath, processId
                            ), timeoutMillis = null)
                    }
                    withTimeout(20_000L) { ready.await() }
                    bridge.request("command/exec/write",
                        TerminalSessionContract.write(processId, "测试"))
                    val result = withTimeout(20_000L) { job.await() }
                    withTimeout(10_000L) { replied.await() }
                    assertEquals(0, result.getInt("exitCode"))
                    org.junit.Assert.assertTrue(output.stdoutText.contains("ack:测试"))
                } finally {
                    collector.cancelAndJoin()
                }
            }
        } finally {
            bridge.close()
        }
    }

    @Test fun terminalLongRunningProcessCanBeStoppedByProcessId() = runBlocking<Unit> {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val bridge = CodexConnection(app)
        try {
            withTimeout(90_000L) {
                bridge.connect()
                val root = WorkspaceStorage.root(app)
                val id = UUID.randomUUID().toString()
                val started = CompletableDeferred<Unit>()
                val collector = launch(start = CoroutineStart.UNDISPATCHED) {
                    bridge.events.collect { event ->
                        if (event.optString("method") == "command/exec/outputDelta" &&
                            event.optJSONObject("params")?.optString("processId") == id) {
                            started.complete(Unit)
                        }
                    }
                }
                try {
                    val job = async(Dispatchers.IO) {
                        bridge.request("command/exec",
                            TerminalSessionContract.execute(
                                "printf running; sleep 60",
                                root.absolutePath, id
                            ), timeoutMillis = null)
                    }
                    withTimeout(20_000L) { started.await() }
                    bridge.request("command/exec/terminate",
                        TerminalSessionContract.terminate(id))
                    val result = withTimeout(20_000L) { job.await() }
                    org.junit.Assert.assertTrue("终止后的进程应返回非零码",
                        result.getInt("exitCode") != 0)
                } finally {
                    collector.cancelAndJoin()
                }
            }
        } finally {
            bridge.close()
        }
    }

}
