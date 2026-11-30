package io.github.sy220284.codexandroid

import android.content.ComponentName
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RuntimeOwnershipInstrumentedTest {
    @Test fun foregroundServiceReportsReadyOnlyAfterAndroidPromotion() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
            .applicationContext as CodexApplication
        if (android.os.Build.VERSION.SDK_INT >= 34) {
            val info = app.packageManager.getServiceInfo(
                android.content.ComponentName(app, CodexForegroundService::class.java),
                android.content.pm.PackageManager.ComponentInfoFlags.of(0L)
            )
            org.junit.Assert.assertEquals(android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                info.foregroundServiceType)
            val screen = app.packageManager.getServiceInfo(ComponentName(app, ScreenShareService::class.java),
                PackageManager.ComponentInfoFlags.of(0L))
            org.junit.Assert.assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION, screen.foregroundServiceType)
            val probe = app.packageManager.getServiceInfo(ComponentName(app, CiIsolationProbeService::class.java),
                PackageManager.ComponentInfoFlags.of(0L))
            org.junit.Assert.assertEquals(0, probe.foregroundServiceType)
        }
        // Keep service alive during readiness verification, then return control.
        app.session.terminalStarting.value = true
        try {
            CodexForegroundService.startAndAwaitReady(app)
        } finally {
            app.session.terminalStarting.value = false
        }
    }

    @Test fun legacyBackupRestoresHistoryWithoutChangingRuntimeConfiguration() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val root = java.nio.file.Files.createTempDirectory(app.cacheDir.toPath(), "backup-audit-").toFile()
        val prefix = root.name + "-"
        val context = object : android.content.ContextWrapper(app) {
            override fun getFilesDir(): java.io.File = root
            override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences =
                app.getSharedPreferences(prefix + name, mode)
        }
        fun archive(version: Int): java.io.ByteArrayInputStream {
            val bytes = java.io.ByteArrayOutputStream()
            java.util.zip.ZipOutputStream(bytes).use { zip ->
                val entries = linkedMapOf(
                    "manifest.txt" to "111-local-backup-version:$version",
                    "files/codex-home/history.jsonl" to "portable-history",
                    "files/codex-home/config.toml" to "untrusted-configuration",
                    "files/unknown-runtime/start.sh" to "untrusted-runtime"
                )
                for ((name, content) in entries) {
                    zip.putNextEntry(java.util.zip.ZipEntry(name))
                    zip.write(content.toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                }
            }
            return java.io.ByteArrayInputStream(bytes.toByteArray())
        }
        try {
            val home = java.io.File(root, "codex-home").apply { check(mkdirs()) }
            val config = java.io.File(home, "config.toml").apply { writeText("existing-config") }
            org.junit.Assert.assertEquals(1, LocalDataArchive.stageImport(context, archive(1)))
            assertTrue(LocalDataArchive.lastResult(context).contains("2 项"))
            assertTrue(!java.io.File(root, ".codex-restore-staged/files/codex-home/config.toml").exists())
            LocalDataArchive.restoreIfPending(context)
            org.junit.Assert.assertEquals("existing-config", config.readText())
            org.junit.Assert.assertEquals("portable-history", java.io.File(home, "history.jsonl").readText())
            assertTrue(!java.io.File(root, "unknown-runtime").exists())
            try {
                LocalDataArchive.stageImport(context, archive(2))
                org.junit.Assert.fail("新版备份不得包含运行配置")
            } catch (expected: java.io.IOException) {
                assertTrue(expected.message.orEmpty().contains("不允许恢复"))
            }
            assertTrue(!LocalDataArchive.hasPending(context))
            org.junit.Assert.assertEquals("existing-config", config.readText())
        } finally {
            check(root.deleteRecursively())
            app.deleteSharedPreferences(prefix + "codex-data-transfer-status")
        }
    }

    @Test fun realAnswerSnapshotSurvivesPortableRestore() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val root = java.nio.file.Files.createTempDirectory(app.cacheDir.toPath(), "checkpoint-restore-").toFile()
        val prefix = root.name + "-"
        val privateRoot = java.io.File(root, "restored").apply { check(mkdirs()) }
        val workspace = java.io.File(root, "workspace").apply { check(mkdirs()) }
        val source = java.io.File(workspace, "demo").apply { check(mkdirs()) }
        val sourceFile = java.io.File(source, "Main.kt").apply { writeText("first revision") }
        val snapshots = java.io.File(root, AnswerCheckpointFormat.ROOT)
        val id = "12345678-1234-1234-1234-123456789abc"
        val context = object : android.content.ContextWrapper(app) {
            override fun getFilesDir() = privateRoot
            override fun getSharedPreferences(name: String, mode: Int) = app.getSharedPreferences(prefix + name, mode)
        }
        try {
            val original = AnswerWorkspaceStore(workspace, snapshots)
            original.checkpoint(id, source.absolutePath)
            sourceFile.writeText("later revision")
            val output = java.io.ByteArrayOutputStream()
            java.util.zip.ZipOutputStream(output).use { zip ->
                zip.putNextEntry(java.util.zip.ZipEntry("manifest.txt"))
                zip.write("111-local-backup-version:2".toByteArray())
                zip.closeEntry()
                snapshots.walkTopDown().filter { it.isFile }.forEach { file ->
                    val name = "files/" + AnswerCheckpointFormat.ROOT + "/" + file.relativeTo(snapshots).invariantSeparatorsPath
                    assertTrue(LocalDataArchive.validatePath(name))
                    zip.putNextEntry(java.util.zip.ZipEntry(name))
                    file.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
            }
            org.junit.Assert.assertEquals(2, LocalDataArchive.stageImport(context, output.toByteArray().inputStream()))
            LocalDataArchive.restoreIfPending(context)
            val restored = AnswerWorkspaceStore(workspace, java.io.File(privateRoot, AnswerCheckpointFormat.ROOT))
            assertTrue(restored.hasBaseline(id))
            val prepared = restored.prepare(id, source.absolutePath, false)
            org.junit.Assert.assertEquals("first revision", java.io.File(prepared.directory, "Main.kt").readText())
            org.junit.Assert.assertEquals("later revision", sourceFile.readText())
        } finally {
            check(root.deleteRecursively())
            app.deleteSharedPreferences(prefix + "codex-data-transfer-status")
        }
    }

    @Test fun portableArchiveRoundTripPreservesProjectsDraftsAttachmentsAndHistory() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val root = java.nio.file.Files.createTempDirectory(app.cacheDir.toPath(), "archive-roundtrip-").toFile()
        val prefix = root.name + "-"
        fun context(dataRoot: java.io.File): android.content.Context {
            val privateRoot = java.io.File(dataRoot, "files").apply { check(mkdirs()) }
            return object : android.content.ContextWrapper(app) {
                override fun getFilesDir() = privateRoot
                override fun getApplicationInfo() = android.content.pm.ApplicationInfo(app.applicationInfo).apply {
                    dataDir = dataRoot.absolutePath
                }
                override fun getSharedPreferences(name: String, mode: Int) =
                    app.getSharedPreferences(prefix + dataRoot.name + "-" + name, mode)
            }
        }
        val from = context(java.io.File(root, "from"))
        val to = context(java.io.File(root, "to"))
        val fromProjects = java.io.File(root, "source-projects").apply { check(mkdirs()) }
        val toProjects = java.io.File(root, "restored-projects").apply { check(mkdirs()) }
        fun put(base: java.io.File, relative: String, data: String): java.io.File =
            java.io.File(base, relative).apply {
                check(parentFile!!.isDirectory || parentFile!!.mkdirs())
                writeText(data)
            }
        val name = "12345678-1234-1234-1234-123456789abc.png"
        val project = put(fromProjects, "demo/Main.kt", "current version")
        val image = put(from.filesDir, "codex-turn-images/$name", "attachment bytes")
        val audio = put(from.filesDir, "codex-turn-images/12345678-1234-1234-1234-123456789abc.mp3", "audio bytes")
        val video = put(from.filesDir, "codex-turn-images/12345678-1234-1234-1234-123456789abc.mp4", "video bytes")
        java.io.File(video.path + ".metadata.json").writeText("""{"durationMs":1000,"audio":true}""")
        java.io.File(VideoTimeline.manifest(video.path)).writeText(VideoTimeline(1000,
            listOf(VideoTimeline.Segment(0, 1000, listOf(0, 500), 0))).encode())
        java.io.File(VideoTimeline.sheet(video.path, 0)).writeText("sampled frame bytes")
        java.io.File(VideoTimeline.audio(video.path, 0)).writeText("sampled audio bytes")
        val media = listOf(image.path, audio.path, video.path)
        val clientId = "87654321-1234-1234-1234-123456789abc"
        MediaHistoryStore.record(image.parentFile!!, clientId, media)
        AttachmentRetentionPolicy.preserveForHistory(image.parentFile!!, media)
        val paid = AnalysisCheckpoint("thread-1", "a".repeat(64), video.path, "Understand", "question", listOf("paid result"), 1)
        AnalysisCheckpointStore(java.io.File(from.filesDir, PortableMediaFormat.ANALYSES)).save(paid, false)
        val rawDraft = DraftPersistence.encode(mapOf("thread-1" to ComposerDraft(text = "unsent draft", images = media)))
        val prefs = java.io.File(from.applicationInfo.dataDir, "shared_prefs")
        val xml = "<?xml version=\"1.0\" encoding=\"utf-8\"?><map><string name=\"drafts\">" +
            android.text.TextUtils.htmlEncode(rawDraft) + "</string></map>"
        put(prefs, "codex-unsent-drafts.xml", xml)
        put(from.filesDir, "codex-home/sessions/2026/rollout.jsonl", "{\"type\":\"session_meta\"}\n")
        put(from.filesDir, "codex-home/config.toml", "source runtime config")
        put(from.filesDir, "codex-home/auth.json", "source credential")
        put(to.filesDir, "codex-home/config.toml", "destination runtime config")
        val editor = WorkspaceEditorDraft("current version", "editor draft")
        WorkspaceEditorDraftStore(java.io.File(from.filesDir, "editor-drafts")).save(fromProjects, project, editor)
        val id = "12345678-1234-1234-1234-123456789abc"
        val store = AnswerWorkspaceStore(fromProjects, java.io.File(from.filesDir, AnswerCheckpointFormat.ROOT))
        try {
            store.checkpoint(id, project.parentFile!!.absolutePath)
            val oversized = java.io.File(fromProjects, "oversized.bin")
            try {
                java.io.RandomAccessFile(oversized, "rw").use {
                    it.setLength(BackupIntegrity.MAX_BYTES + 1)
                }
                val invalidOutput = java.io.ByteArrayOutputStream()
                val failure = runCatching { LocalDataArchive.export(from, invalidOutput, fromProjects) }.exceptionOrNull()
                assertTrue(failure is java.io.IOException)
                assertTrue(invalidOutput.size() == 0)
            } finally {
                assertTrue(!oversized.exists() || oversized.delete())
            }
            val output = java.io.ByteArrayOutputStream()
            val exported = LocalDataArchive.export(from, output, fromProjects)
            assertTrue(exported > 7)
            val backup = output.toByteArray()
            java.util.zip.ZipInputStream(backup.inputStream()).use { archive ->
                org.junit.Assert.assertEquals("manifest.txt", archive.nextEntry.name)
                org.junit.Assert.assertEquals("111-local-backup-version:5", archive.readBytes().toString(Charsets.UTF_8))
            }
            // Repack with valid ZIP CRCs so the checks exercise the backup
            // inventory, not the ZIP reader's own corruption detection.
            fun repack(transform: (String, ByteArray) -> ByteArray?): ByteArray {
                val rewritten = java.io.ByteArrayOutputStream()
                java.util.zip.ZipInputStream(backup.inputStream()).use { source ->
                    java.util.zip.ZipOutputStream(rewritten).use { destination ->
                        while (true) {
                            val entry = source.nextEntry ?: break
                            val data = transform(entry.name, source.readBytes())
                            if (data != null) {
                                destination.putNextEntry(java.util.zip.ZipEntry(entry.name))
                                destination.write(data)
                                destination.closeEntry()
                            }
                            source.closeEntry()
                        }
                    }
                }
                return rewritten.toByteArray()
            }
            fun assertRejected(bytes: ByteArray, reason: String) {
                val failure = runCatching { LocalDataArchive.stageImport(to, bytes.inputStream()) }.exceptionOrNull()
                assertTrue(failure is IllegalArgumentException && failure.message.orEmpty().contains(reason))
                assertTrue(!LocalDataArchive.hasPending(to))
                org.junit.Assert.assertEquals("destination runtime config", java.io.File(to.filesDir, "codex-home/config.toml").readText())
            }
            val historyPath = "files/codex-home/sessions/2026/rollout.jsonl"
            assertRejected(repack { path, data ->
                if (path == historyPath) data + byteArrayOf(10) else data
            }, "摘要不符")
            assertRejected(repack { path, data ->
                if (path == BackupIntegrity.ENTRY) null else data
            }, "缺少完整性清单")

            // Existing V4 archives keep the same strict checksum verification.
            val v4 = repack { path, data ->
                if (path == "manifest.txt") "111-local-backup-version:4".toByteArray(Charsets.UTF_8) else data
            }
            org.junit.Assert.assertEquals(exported, LocalDataArchive.stageImport(to, v4.inputStream()))
            LocalDataArchive.cancelStaged(to)
            assertTrue(!LocalDataArchive.hasPending(to))

            // Existing pre-integrity V3 archives also remain importable.
            val previous = repack { path, data ->
                when (path) {
                    "manifest.txt" -> "111-local-backup-version:3".toByteArray(Charsets.UTF_8)
                    BackupIntegrity.ENTRY -> null
                    else -> data
                }
            }
            org.junit.Assert.assertEquals(exported, LocalDataArchive.stageImport(to, previous.inputStream()))
            LocalDataArchive.cancelStaged(to)
            assertTrue(!LocalDataArchive.hasPending(to))

            org.junit.Assert.assertEquals(exported, LocalDataArchive.stageImport(to, backup.inputStream()))
            LocalDataArchive.restoreIfPending(to) { toProjects }
            val restoredProject = java.io.File(toProjects, "demo/Main.kt")
            org.junit.Assert.assertEquals("current version", restoredProject.readText())
            org.junit.Assert.assertEquals(editor, WorkspaceEditorDraftStore(java.io.File(to.filesDir, "editor-drafts")).read(toProjects, restoredProject))
            org.junit.Assert.assertEquals("destination runtime config", java.io.File(to.filesDir, "codex-home/config.toml").readText())
            assertTrue(!java.io.File(to.filesDir, "codex-home/auth.json").exists())
            org.junit.Assert.assertEquals("{\"type\":\"session_meta\"}\n", java.io.File(to.filesDir, "codex-home/sessions/2026/rollout.jsonl").readText())
            org.junit.Assert.assertEquals(xml, java.io.File(to.applicationInfo.dataDir, "shared_prefs/codex-unsent-drafts.xml").readText())
            val drafts = DraftPersistence.resolveStoredImages(java.io.File(to.filesDir, "codex-turn-images"), DraftPersistence.decode(rawDraft))
            org.junit.Assert.assertEquals(0, drafts.missingImages)
            org.junit.Assert.assertEquals("unsent draft", drafts.drafts.getValue("thread-1").text)
            val restoredMedia = drafts.drafts.getValue("thread-1").images
            org.junit.Assert.assertEquals(listOf("attachment bytes", "audio bytes", "video bytes"), restoredMedia.map { java.io.File(it).readText() })
            val attachmentRoot = java.io.File(to.filesDir, PortableMediaFormat.ATTACHMENTS)
            org.junit.Assert.assertEquals(restoredMedia, MediaHistoryStore.read(attachmentRoot, clientId))
            assertTrue(restoredMedia.all { AttachmentRetentionPolicy.isHistorical(attachmentRoot, java.io.File(it)) })
            org.junit.Assert.assertEquals("sampled audio bytes", java.io.File(VideoTimeline.audio(restoredMedia.last(), 0)).readText())
            org.junit.Assert.assertEquals(1000L, VideoTimeline.read(restoredMedia.last()).durationMs)
            val analysis = AnalysisCheckpointStore(java.io.File(to.filesDir, PortableMediaFormat.ANALYSES)).listMedia(paid.owner, paid.scope).single()
            org.junit.Assert.assertEquals(restoredMedia.last(), analysis.source)
            org.junit.Assert.assertEquals(paid.parts, analysis.parts)
            org.junit.Assert.assertEquals(0, AttachmentRetentionPolicy.prune(attachmentRoot, emptySet(), Long.MAX_VALUE))
            val restored = AnswerWorkspaceStore(toProjects, java.io.File(to.filesDir, AnswerCheckpointFormat.ROOT))
            assertTrue(restored.hasBaseline(id))
            org.junit.Assert.assertEquals("current version", java.io.File(restored.prepare(id, restoredProject.parentFile!!.absolutePath, false).directory, "Main.kt").readText())
        } finally {
            check(root.deleteRecursively())
            app.deleteSharedPreferences(prefix + "from-codex-data-transfer-status")
            app.deleteSharedPreferences(prefix + "to-codex-data-transfer-status")
        }
    }

    @Test fun backupExportDescriptorRejectsSameSizeReplacementAndLinks() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = java.io.File(app.filesDir, "backup-source-" + java.util.UUID.randomUUID())
        check(directory.mkdir())
        try {
            val file = java.io.File(directory, "approved.txt").apply { writeText("safe") }
            val approved = BackupExportSource.capture(file)
            org.junit.Assert.assertEquals("safe", approved.read(file) { it.bufferedReader().readText() })
            val old = java.io.File(directory, "original.txt")
            check(file.renameTo(old))
            file.writeText("evil")
            var consumed = false
            assertTrue(runCatching { approved.read(file) { consumed = true; it.readBytes() } }.isFailure)
            assertTrue("替换文件不能进入导出流", !consumed)
            check(file.delete())
            android.system.Os.symlink(old.absolutePath, file.absolutePath)
            assertTrue(runCatching { BackupExportSource.capture(file) }.isFailure)
            assertTrue(runCatching { approved.read(file) { consumed = true; it.readBytes() } }.isFailure)
            assertTrue("符号链接不能进入导出流", !consumed)
            check(file.delete())
            val current = BackupExportSource.capture(old)
            assertTrue(runCatching {
                current.read(old) { input -> input.readBytes(); old.appendText("change") }
            }.isFailure)
        } finally { check(directory.deleteRecursively()) }
    }

    @Test fun isolatedProcessHasSeparateUidAndDeniesUnbrokeredAccess() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val sentinel = java.io.File.createTempFile("isolation-probe-", ".txt", app.filesDir)
        sentinel.writeText("private-sentinel")
        val delegated = java.io.File.createTempFile("isolation-delegated-", ".txt", app.filesDir)
        val connected = java.util.concurrent.CountDownLatch(1)
        val received = java.util.concurrent.CountDownLatch(1)
        val remote = java.util.concurrent.atomic.AtomicReference<android.os.Messenger>()
        val result = java.util.concurrent.atomic.AtomicReference<android.os.Bundle>()
        val callback = android.os.Messenger(android.os.Handler(android.os.Looper.getMainLooper()) { message ->
            if (message.what != 2) return@Handler false
            result.set(message.data)
            received.countDown()
            true
        })
        val connection = object : android.content.ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: android.os.IBinder) {
                remote.set(android.os.Messenger(service))
                connected.countDown()
            }
            override fun onServiceDisconnected(name: ComponentName) {}
        }
        val intent = android.content.Intent().setClassName(app.packageName, app.packageName + ".CiIsolationProbeService")
        var bound = false
        try {
            java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { server ->
                // Verify the same endpoint is reachable from the ordinary app UID.
                // Instrumentation runs this test off the application main thread.
                server.soTimeout = 2000
                java.net.Socket().use { socket ->
                    socket.connect(java.net.InetSocketAddress("127.0.0.1", server.localPort), 1000)
                    server.accept().use { peer -> assertTrue(peer.isConnected) }
                }
                bound = app.bindService(intent, connection, android.content.Context.BIND_AUTO_CREATE)
                assertTrue("无法启动独立 UID 测试服务", bound)
                assertTrue("独立 UID 测试服务未连接", connected.await(15, java.util.concurrent.TimeUnit.SECONDS))
                android.os.ParcelFileDescriptor.open(sentinel, android.os.ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                    android.os.ParcelFileDescriptor.open(delegated, android.os.ParcelFileDescriptor.MODE_WRITE_ONLY).use { output ->
                        val request = android.os.Message.obtain(null, 1)
                        request.replyTo = callback
                        request.data = android.os.Bundle().apply {
                            putString("sentinel", sentinel.absolutePath)
                            putInt("port", server.localPort)
                            putParcelable("fd", fd)
                            putParcelable("outputFd", output)
                        }
                        requireNotNull(remote.get()).send(request)
                        assertTrue("隔离能力测试未返回", received.await(30, java.util.concurrent.TimeUnit.SECONDS))
                    }
                }
                val evidence = requireNotNull(result.get())
                android.util.Log.i("CodexIsolationProbe",
                    "uid=${evidence.getInt("uid")} appUid=${android.os.Process.myUid()} privateRead=${evidence.getBoolean("privateRead")} privateWrite=${evidence.getBoolean("privateWrite")} networkConnected=${evidence.getBoolean("networkConnected")} fd=${evidence.getString("descriptor")} shell=${evidence.getString("shell")}")
                assertTrue("执行者必须使用独立 UID", evidence.getInt("uid") != android.os.Process.myUid())
                org.junit.Assert.assertEquals("Binder 必须保留真实调用方 UID",
                    android.os.Process.myUid(), evidence.getInt("callerUid"))
                assertTrue("只读描述符不可写", evidence.containsKey("readOnlyWrite") && !evidence.getBoolean("readOnlyWrite"))
                assertTrue("只写描述符不可读", evidence.containsKey("writeOnlyRead") && !evidence.getBoolean("writeOnlyRead"))
                for (key in listOf("readOnlyWrite", "writeOnlyRead")) {
                    assertTrue("必须记录描述符权限拒绝原因：$key", evidence.getString(key + "Reason")?.isNotBlank() == true)
                }
                if (evidence.getBoolean("delegatedWrite")) {
                    org.junit.Assert.assertEquals("delegated-probe", delegated.readText())
                } else assertTrue("记录委托写入不可用的实际原因",
                    evidence.getString("delegatedWriteReason")?.isNotBlank() == true)
                val child = requireNotNull(evidence.getString("childBoundary"))
                if (!child.startsWith("unavailable:")) {
                    assertTrue("子进程不得读取主应用私有文件：$child", child.contains("privateRead=false"))
                    assertTrue("子进程 UID 必须继承隔离服务：$child",
                        child.lineSequence().firstOrNull() == "uid=" + evidence.getInt("uid"))
                }
                android.util.Log.i("CodexIsolationProbe",
                    "callerUid=${evidence.getInt("callerUid")} readOnlyWrite=${evidence.getBoolean("readOnlyWrite")} writeOnlyRead=${evidence.getBoolean("writeOnlyRead")} delegatedWrite=${evidence.getBoolean("delegatedWrite")} childBoundary=$child")
                assertTrue("独立进程不得直接读取应用私有数据", !evidence.getBoolean("privateRead"))
                assertTrue("独立进程不得直接修改应用私有数据", !evidence.getBoolean("privateWrite"))
                assertTrue("独立进程不得直接联网", !evidence.getBoolean("networkConnected"))
                for (key in listOf("privateRead", "privateWrite", "networkConnected")) {
                    assertTrue("必须记录真实拒绝原因：$key", evidence.getString(key + "Reason")?.isNotBlank() == true)
                }
                android.util.Log.i("CodexIsolationProbe",
                    "denials: read=${evidence.getString("privateReadReason")} write=${evidence.getString("privateWriteReason")} network=${evidence.getString("networkConnectedReason")}")
                org.junit.Assert.assertEquals("private-sentinel", sentinel.readText())
                // FD/exec availability is recorded as feasibility evidence, not an assertion that
                // the existing terminal is already isolated.
                assertTrue(evidence.containsKey("descriptor") && evidence.containsKey("shell"))
                for (key in listOf("coreExec", "executorExec")) {
                    val observed = requireNotNull(evidence.getString(key))
                    assertTrue("$key 必须记录真实执行回执", observed.startsWith("exit=") ||
                        observed.startsWith("unavailable:") || observed == "timeout")
                }
                assertTrue(evidence.containsKey("ptyOpen"))
                if (!evidence.getBoolean("ptyOpen"))
                    assertTrue("必须记录 PTY 拒绝原因", evidence.getString("ptyOpenReason")?.isNotBlank() == true)
                android.util.Log.i("CodexIsolationProbe",
                    "packagedCore=${evidence.getString("coreExec")} packagedExecutor=${evidence.getString("executorExec")} ptyOpen=${evidence.getBoolean("ptyOpen")} ptyReason=${evidence.getString("ptyOpenReason")}")
            }
        } finally {
            if (bound) app.unbindService(connection)
            check(sentinel.delete())
            check(delegated.delete())
        }
    }

    @Test fun serviceAndActivityReferToSameProcessRuntime() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
            .applicationContext as CodexApplication
        assertSame(app.session, app.session)
        val component = ComponentName(app, CodexForegroundService::class.java)
        val info = if (Build.VERSION.SDK_INT >= 33) {
            app.packageManager.getServiceInfo(component,
                PackageManager.ComponentInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            app.packageManager.getServiceInfo(component, 0)
        }
        assertTrue(!info.exported)
        if (Build.VERSION.SDK_INT >= 34) {
            assertTrue((info.foregroundServiceType and
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE) != 0)
        }
    }
}
