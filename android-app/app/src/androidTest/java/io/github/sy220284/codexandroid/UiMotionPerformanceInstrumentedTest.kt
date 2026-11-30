package io.github.sy220284.codexandroid

import android.graphics.Rect
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.FrameMetrics
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Window
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Collections

/** A normal Activity, with the platform animation clock and physical touch events. */
class UiMotionPerformanceInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    private data class FrameSample(
        val intendedVsyncNs: Long,
        val durationNs: Long,
        val deadlineNs: Long,
        val phasesNs: List<Long>,
    )

    private fun findVisible(root: AccessibilityNodeInfo, label: String, clickable: Boolean, textOnly: Boolean): Rect? {
        val matches = root.isVisibleToUser && (root.text?.toString() == label ||
            (!textOnly && root.contentDescription?.toString() == label))
        if (matches) {
            var action = root
            var owned = false
            try {
                while (clickable && !action.isClickable) {
                    val parent = action.parent ?: return null
                    if (owned) action.recycle()
                    action = parent
                    owned = true
                }
                val rect = Rect()
                action.getBoundsInScreen(rect)
                val labelBounds = Rect()
                root.getBoundsInScreen(labelBounds)
                // Touch the visible part of the actual labeled action, rather than
                // the potentially much larger ancestor's center.
                if (action.isVisibleToUser && !rect.isEmpty &&
                    (!clickable || action.isEnabled && rect.intersect(labelBounds))) return rect
            } finally { if (owned) action.recycle() }
        }
        for (i in 0 until root.childCount) {
            val child = root.getChild(i) ?: continue
            try {
                val result = findVisible(child, label, clickable, textOnly)
                if (result != null) return result
            } finally { child.recycle() }
        }
        return null
    }

    private fun waitForLabel(label: String, clickable: Boolean = false, textOnly: Boolean = false): Rect {
        val deadline = SystemClock.uptimeMillis() + 15_000L
        while (SystemClock.uptimeMillis() < deadline) {
            val root = instrumentation.uiAutomation.rootInActiveWindow
            if (root != null) {
                try {
                    val result = findVisible(root, label, clickable, textOnly)
                    if (result != null) return result
                } finally { root.recycle() }
            }
            Thread.sleep(100)
        }
        val folder = requireNotNull(instrumentation.targetContext.getExternalFilesDir(null))
        val root = instrumentation.uiAutomation.rootInActiveWindow
        val evidence = StringBuilder()
        fun describe(node: AccessibilityNodeInfo, depth: Int) {
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            evidence.append(" ".repeat(depth)).append(node.className).append(" text=").append(node.text)
                .append(" description=").append(node.contentDescription).append(" visible=").append(node.isVisibleToUser)
                .append(" clickable=").append(node.isClickable).append(" enabled=").append(node.isEnabled)
                .append(" bounds=").append(bounds.toShortString()).append('\n')
            for (i in 0 until node.childCount) node.getChild(i)?.let { child ->
                try { describe(child, depth + 1) } finally { child.recycle() }
            }
        }
        if (root != null) try { describe(root, 0) } finally { root.recycle() }
        // Only read diagnostics after a failure, outside the measured input path.
        // The tag contains route/dispatch state, never task or account content.
        evidence.append("\nBack dispatch evidence (current process):\n")
        try {
            val log = instrumentation.uiAutomation.executeShellCommand(
                "logcat -d --pid=${android.os.Process.myPid()} -s CodexNavigation:D")
            val trace = android.os.ParcelFileDescriptor.AutoCloseInputStream(log)
                .bufferedReader().use { it.readText() }
            evidence.append(trace.takeLast(16000))
            if (trace.isBlank()) evidence.append("No navigation dispatch records")
        } catch (failure: Exception) {
            evidence.append("Navigation dispatch evidence unavailable: ").append(failure.message)
        }
        File(folder, "ui-motion-failure.txt").writeText(evidence.toString())
        captureFailureDisplayScreenshot("ui-motion-failure.png")
        throw AssertionError("Actual accessibility label did not become visible: $label; $evidence")
    }

    private fun physicalTap(label: String) {
        val rect = waitForLabel(label, clickable = true)
        val t = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(t, SystemClock.uptimeMillis(), action,
                rect.exactCenterX(), rect.exactCenterY(), 0)
            try {
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                instrumentation.sendPointerSync(event)
            } finally { event.recycle() }
        }
        Thread.sleep(650)
    }

    private fun visibleLabel(label: String): Rect? {
        val root = instrumentation.uiAutomation.rootInActiveWindow ?: return null
        return try { findVisible(root, label, false, true) } finally { root.recycle() }
    }

    private fun physicalSwipe(x: Float, from: Float, to: Float) {
        val start = SystemClock.uptimeMillis()
        for (step in 0..16) {
            val action = when (step) { 0 -> MotionEvent.ACTION_DOWN; 16 -> MotionEvent.ACTION_UP; else -> MotionEvent.ACTION_MOVE }
            val y = from + (to - from) * step / 16
            val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, x, y, 0)
            try { event.source = InputDevice.SOURCE_TOUCHSCREEN; instrumentation.sendPointerSync(event) }
            finally { event.recycle() }
            Thread.sleep(24)
        }
        Thread.sleep(650)
    }

    @Test fun realNavigationFramesAndRepeatedGestures() {
        val samples = Collections.synchronizedList(mutableListOf<FrameSample>())
        val stageStarts = mutableListOf<Pair<Long, String>>()
        val drawerRoundStarts = mutableListOf<Long>()
        val transcriptOnly = InstrumentationRegistry.getArguments().getString("transcriptOnly") == "true"
        var completedDrawerRounds = 0
        var scrollAnchorVerified = false
        val memory = android.os.Debug.MemoryInfo()
        fun pssKib(): Int {
            android.os.Debug.getMemoryInfo(memory)
            return memory.totalPss
        }
        var beforePss = 0
        var afterPss = 0
        fun beginStage(stage: String) {
            stageStarts.add(System.nanoTime() to stage)
        }
        val phaseIds = listOf(FrameMetrics.INPUT_HANDLING_DURATION, FrameMetrics.ANIMATION_DURATION,
            FrameMetrics.LAYOUT_MEASURE_DURATION, FrameMetrics.DRAW_DURATION, FrameMetrics.SYNC_DURATION,
            FrameMetrics.COMMAND_ISSUE_DURATION, FrameMetrics.SWAP_BUFFERS_DURATION, FrameMetrics.GPU_DURATION)
        val phaseNames = listOf("input", "animation", "layout_measure", "draw", "sync", "command_issue", "swap_buffers", "gpu")
        val lost = java.util.concurrent.atomic.AtomicInteger()
        val thread = HandlerThread("ci-frame-metrics").apply { start() }
        val listener = Window.OnFrameMetricsAvailableListener { _, metrics, dropped ->
            val total = metrics.getMetric(FrameMetrics.TOTAL_DURATION)
            val deadline = metrics.getMetric(FrameMetrics.DEADLINE)
            if (total > 0) {
                samples.add(FrameSample(metrics.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP),
                    total, deadline, phaseIds.map { metrics.getMetric(it) }))
            }
            lost.addAndGet(dropped)
        }
        val originalMotion = UiPreferences.reducedMotion.value
        var refreshRate = 60f
        var rendererPipelines = emptyList<String>()
        var attached = false
        val intent = android.content.Intent(instrumentation.targetContext, MainActivity::class.java)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK)
        val scenario = ActivityScenario.launch<MainActivity>(intent)
        var tracing = false
        var scenarioFailure: Throwable? = null
        try {
            if (InstrumentationRegistry.getArguments().getString("methodTrace") == "true") {
                val folder = requireNotNull(instrumentation.targetContext.getExternalFilesDir(null))
                android.os.Debug.startMethodTracingSampling(File(folder, "ui-motion-failure.trace").absolutePath,
                    8 * 1024 * 1024, 10000)
                tracing = true
            }
            scenario.onActivity {
                UiPreferences.setReducedMotion(false)
                refreshRate = it.display?.refreshRate ?: 60f
            }
            waitForLabel("打开侧边导航", clickable = true)
            waitForLabel("输入任务指令")
            Thread.sleep(700)
            val rendererDump = instrumentation.uiAutomation.executeShellCommand(
                "dumpsys gfxinfo " + instrumentation.targetContext.packageName)
            rendererPipelines = android.os.ParcelFileDescriptor.AutoCloseInputStream(rendererDump)
                .bufferedReader().use { reader ->
                    reader.readLines().map { it.trim() }.filter { it.startsWith("Pipeline=") }.distinct()
                }
            beforePss = pssKib()
            scenario.onActivity {
                it.window.addOnFrameMetricsAvailableListener(listener, Handler(thread.looper))
                attached = true
            }
            if (!transcriptOnly) repeat(4) {
                drawerRoundStarts.add(System.nanoTime())
                beginStage("drawer_open")
                physicalTap("打开侧边导航")
                beginStage("drawer_close_settings_entrance")
                physicalTap("设置")
                waitForLabel("设置", textOnly = true)
                // The drawer shortcut shares the destination title. Verify
                // destination-only content before sending the actual Back event.
                waitForLabel("运行服务", textOnly = true)
                beginStage("settings_back_chat_entrance")
                instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                Thread.sleep(650)
                // Both settings and chat expose the same drawer button. It
                // cannot establish a successful Back navigation. Require the
                // conversation-only input first, then the actual send control.
                waitForLabel("输入任务指令")
                waitForLabel("打开侧边导航", clickable = true)
                waitForLabel("发送给 Codex")
                completedDrawerRounds++
            }
            val history = (0 until 32).map { i ->
                TimelineItem("motion-history-$i", "agentMessage", "滚动阅读记录 $i", "completed", turnId = "motion-turn-$i")
            }
            val tail = TimelineEventReducer.reduce("item/started", JSONObject().put("turnId", "motion-live")
                .put("item", JSONObject().put("id", "motion-tail").put("type", "agentMessage")
                    .put("text", "流式阶段末尾\n\n").put("phase", "final_answer")), emptyList()).single()
            beginStage("reply_stream_initial")
            scenario.onActivity { activity ->
                val vm = (activity.application as CodexApplication).session
                val state = vm.conversationState.value
                vm.conversationState.value = state.copy(turnId = "motion-live", running = true,
                    source = ConversationSourceIdentity(vm.bridge.connectedSession.value ?: Long.MIN_VALUE,
                        vm.catalogWarmup.accountRevision.value),
                    timeline = IndexedTimeline.from(history + tail))
            }
            val tailRect = waitForLabel("流式阶段末尾", textOnly = true)
            beginStage("reply_scroll_drag")
            val distance = (tailRect.centerY() * .35f).coerceAtLeast(120f)
            physicalSwipe(tailRect.exactCenterX(), tailRect.exactCenterY() - distance, tailRect.exactCenterY() - 16f)
            waitForLabel("返回最新进度", clickable = true)
            val anchor = history.map { it.text }.firstNotNullOfOrNull { label ->
                visibleLabel(label)?.let { label to it }
            } ?: error("长回复滚动后没有可见历史锚点")
            beginStage("reply_stream_while_reading")
            repeat(10) { n ->
                scenario.onActivity { activity ->
                    val vm = (activity.application as CodexApplication).session
                    vm.timeline.value = TimelineEventReducer.reduce("item/agentMessage/delta", JSONObject()
                        .put("turnId", "motion-live").put("itemId", "motion-tail").put("delta", "新增内容 $n\n\n"), vm.timeline.value)
                }
                Thread.sleep(100)
                val during = waitForLabel(anchor.first, textOnly = true)
                assertTrue("流式更新 $n 后历史锚点偏移", kotlin.math.abs(during.top - anchor.second.top) <= 2)
            }
            val after = waitForLabel(anchor.first, textOnly = true)
            assertTrue("实际滚动阅读位置偏移：" + anchor.second + " -> " + after,
                kotlin.math.abs(after.top - anchor.second.top) <= 2)
            scrollAnchorVerified = true
            beginStage("reply_scroll_return")
            physicalTap("返回最新进度")
            waitForLabel("新增内容 9", textOnly = true)
            beginStage("reply_stream_finish")
            scenario.onActivity { activity ->
                val vm = (activity.application as CodexApplication).session
                vm.timeline.value = TimelineEventReducer.reduce("item/completed", JSONObject().put("turnId", "motion-live")
                    .put("item", JSONObject().put("id", "motion-tail").put("type", "agentMessage")
                        .put("text", "流式最终成果").put("phase", "final_answer")), vm.timeline.value)
                vm.timeline.value = TimelineEventReducer.reduce("turn/completed", JSONObject().put("turn",
                    JSONObject().put("id", "motion-live").put("status", "completed")), vm.timeline.value)
                vm.running.value = false; vm.activeTurn.value = null
            }
            waitForLabel("流式最终成果", textOnly = true)
        } catch (failure: Throwable) {
            scenarioFailure = failure
        } finally {
            scenario.onActivity {
                if (attached) it.window.removeOnFrameMetricsAvailableListener(listener)
                afterPss = pssKib()
                val vm = (it.application as CodexApplication).session
                vm.timeline.value = emptyList(); vm.running.value = false; vm.activeTurn.value = null
                UiPreferences.setReducedMotion(originalMotion)
            }
            scenario.close()
            thread.quitSafely()
            thread.join(3000L)
            if (tracing) android.os.Debug.stopMethodTracing()
        }
        val frames = synchronized(samples) { samples.toList() }
        val values = frames.map { it.durationNs }
        val sorted = values.sorted()
        val p95 = if (sorted.isEmpty()) Double.POSITIVE_INFINITY else
            sorted[(kotlin.math.ceil(sorted.size * .95).toInt() - 1).coerceAtLeast(0)] / 1_000_000.0
        val budget = 1_000_000_000.0 / refreshRate
        val missed = frames.count { frame ->
            frame.durationNs > (if (frame.deadlineNs > 0) frame.deadlineNs.toDouble() else budget)
        }
        val verySlow = values.count { it > 100_000_000L }
        val report = JSONObject().put("scenario", if (transcriptOnly) "isolated_transcript" else "drawer_settings_back_4_rounds")
            .put("completed_drawer_rounds", completedDrawerRounds)
            .put("pss_before_kib", beforePss).put("pss_after_kib", afterPss)
            .put("refresh_hz", refreshRate.toDouble()).put("frames", values.size)
            .put("renderer_pipelines", JSONArray(rendererPipelines))
            .put("deadline_misses", missed).put("very_slow_frames", verySlow)
            .put("listener_dropped", lost.get())
            .put("p95_ms", if (p95.isFinite()) p95 else JSONObject.NULL)
            .put("frame_ns", JSONArray(values)).put("deadline_ns", JSONArray(frames.map { it.deadlineNs }))
            .put("intended_vsync_ns", JSONArray(frames.map { it.intendedVsyncNs }))
            .put("stage_starts", JSONArray(stageStarts.map { (timestamp, stage) ->
                JSONObject().put("time_ns", timestamp).put("stage", stage)
            }))
        // Diagnose CPU/UI versus renderer costs without weakening the original gate.
        val phaseReport = JSONObject()
        phaseNames.forEachIndexed { index, name ->
            val sortedPhase = frames.map { it.phasesNs[index] }.filter { it >= 0 }.sorted()
            if (sortedPhase.isNotEmpty()) phaseReport.put(name, JSONObject()
                .put("samples", sortedPhase.size)
                .put("p95_ms", sortedPhase[(kotlin.math.ceil(sortedPhase.size * .95).toInt() - 1).coerceAtLeast(0)] / 1_000_000.0))
        }
        report.put("phase_metrics", phaseReport)
        // Keep per-frame phase samples aligned with intended vsync and total
        // duration; aggregate percentiles cannot explain an individual slow frame.
        report.put("phase_names", JSONArray(phaseNames))
        report.put("phase_ns", JSONArray(frames.map { JSONArray(it.phasesNs) }))
        // A slow frame can finish after the next gesture begins. Attribute it
        // by its intended vsync on the same monotonic clock as the stage markers.
        val stageReport = JSONObject()
        frames.groupBy({ frame ->
            stageStarts.lastOrNull { (timestamp, _) -> timestamp <= frame.intendedVsyncNs }?.second
                ?: "startup"
        }).forEach { (stage, stageFrames) ->
            val ordered = stageFrames.map(FrameSample::durationNs).sorted()
            fun percentile(p: Double) = ordered[(kotlin.math.ceil(ordered.size * p).toInt() - 1).coerceAtLeast(0)] / 1_000_000.0
            stageReport.put(stage, JSONObject()
                .put("frames", ordered.size)
                .put("p50_ms", percentile(.50))
                .put("p95_ms", percentile(.95))
                .put("p99_ms", percentile(.99))
                .put("deadline_misses", stageFrames.count { frame ->
                    frame.durationNs > (if (frame.deadlineNs > 0) frame.deadlineNs.toDouble() else budget)
                })
                .put("very_slow_frames", ordered.count { it > 100_000_000L }))
        }
        report.put("navigation_stage_metrics", stageReport)
        val drawerRounds = JSONArray()
        for ((index, start) in drawerRoundStarts.withIndex()) {
            val end = stageStarts.firstOrNull { (at, stage) -> at >= start && stage == "drawer_close_settings_entrance" }?.first
                ?: Long.MAX_VALUE
            val roundFrames = frames.filter { it.intendedVsyncNs in start until end }.map { it.durationNs }.sorted()
            drawerRounds.put(JSONObject().put("round", index + 1)
                .put("kind", if (index == 0) "first_open" else "reopen")
                .put("frames", roundFrames.size)
                .put("p95_ms", if (roundFrames.isEmpty()) JSONObject.NULL else
                    roundFrames[(kotlin.math.ceil(roundFrames.size * .95).toInt() - 1).coerceAtLeast(0)] / 1_000_000.0))
        }
        report.put("drawer_open_rounds", drawerRounds)
        report.put("long_reply_scroll_anchor_verified", scrollAnchorVerified)
        report.put("scenario_completed", scenarioFailure == null)
        scenarioFailure?.let { failure ->
            report.put("failed_stage", stageStarts.lastOrNull()?.second ?: "startup")
            report.put("failure_type", failure.javaClass.simpleName)
            report.put("failure_message", failure.message ?: failure.toString())
        }
        val folder = requireNotNull(instrumentation.targetContext.getExternalFilesDir(null))
        File(folder, if (transcriptOnly) "ui-motion-transcript.json" else "ui-motion-performance.json").writeText(report.toString(2))
        scenarioFailure?.let { throw it }
        for (stage in listOf("reply_scroll_drag", "reply_scroll_return")) {
            val measured = stageReport.optJSONObject(stage)
            assertTrue("缺少长回复实际动效帧：" + stage, measured != null && measured.optInt("frames") > 0)
        }
        InstrumentationRegistry.getArguments().getString("expectedRenderer")?.let { expected ->
            assertTrue("Unexpected actual renderer: $report", expected in rendererPipelines)
        }
        assertTrue("Insufficient rendered frame evidence: $report", values.size >= 12 && lost.get() == 0)
        assertTrue("Severe emulator rendering regression: $report", p95 <= 120.0 &&
            verySlow.toDouble() / values.size <= .15)
    }
}
