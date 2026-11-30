package io.github.sy220284.codexandroid

import android.os.Bundle
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.Manifest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.lifecycle.lifecycleScope
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge


class MainActivity : ComponentActivity() {
    // Process-wide session is shared with foreground task execution.
    private val model: CodexViewModel
        get() = (application as CodexApplication).session

    private var authorized by mutableStateOf(false)
    private var workspaceReady by mutableStateOf(false)
    private var workspaceFailure by mutableStateOf("")
    private var preparation: Job? = null
    private val legacyPermission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        refreshWorkspaceAccess()
    }
    private val storageSettings = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        refreshWorkspaceAccess()
    }
    private var permissionError by mutableStateOf("")

    internal val workspaceStartupPhase: String get() = when {
        !authorized -> "permission_required"
        workspaceReady -> "ready"
        workspaceFailure.isNotBlank() -> "failed"
        else -> "preparing"
    }

    /** Workspace preparation belongs to the Activity lifecycle, not a Compose frame. */
    private fun refreshWorkspaceAccess(force: Boolean = false) {
        val granted = WorkspaceStorage.authorized(this)
        val changed = granted != authorized
        authorized = granted
        if (!granted) {
            preparation?.cancel()
            workspaceReady = false
            workspaceFailure = ""
            return
        }
        if (!force && !changed &&
            (workspaceReady || preparation?.isActive == true || workspaceFailure.isNotBlank())) return
        preparation?.cancel()
        workspaceReady = false
        workspaceFailure = ""
        preparation = lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    (application as CodexApplication).prepareWorkspace()
                }
                // Pending data restore runs in prepareWorkspace before preferences are opened.
                UiPreferences.initialize(applicationContext)
                workspaceReady = true
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (error: Exception) {
                android.util.Log.e("CodexWorkspace", "工作区初始化失败", error)
                workspaceFailure = error.message ?: "工作区初始化失败，请检查手机存储"
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshWorkspaceAccess()
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        // Debug-device evidence only: distinguish a Back event reaching the
        // Activity from a shell callback consuming it or an IME handling it.
        val traceBack = event.keyCode == android.view.KeyEvent.KEYCODE_BACK &&
            (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (traceBack) {
            val ime = androidx.core.view.ViewCompat.getRootWindowInsets(window.decorView)
                ?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime())
            android.util.Log.d("CodexNavigation", "back key action=${event.action} focus=${hasWindowFocus()} ime=$ime")
        }
        val handled = super.dispatchKeyEvent(event)
        if (traceBack) android.util.Log.d("CodexNavigation", "back key action=${event.action} handled=$handled")
        return handled
    }

    private fun requestStorageAccess() {
        permissionError = ""
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                storageSettings.launch(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:$packageName")))
            } catch (_: android.content.ActivityNotFoundException) {
                try { storageSettings.launch(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
                catch (error: android.content.ActivityNotFoundException) {
                    permissionError = "系统未提供文件授权页面，请在设置中手动授权 Codex。"
                }
            }
        } else {
            legacyPermission.launch(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE,
                Manifest.permission.WRITE_EXTERNAL_STORAGE))
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        acceptDeepLink(intent)
    }

    private fun acceptDeepLink(intent: Intent?) {
        if (intent?.action != Intent.ACTION_VIEW) return
        val id = CodexDeepLink.threadId(intent.dataString) ?: return
        (application as CodexApplication).pendingDeepLink.value = id
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        UiPreferences.updateSystemTheme(newConfig)
    }

    private fun applySystemBarTheme(dark: Boolean) {
        val transparent = android.graphics.Color.TRANSPARENT
        val style = if (dark) SystemBarStyle.dark(transparent) else SystemBarStyle.light(transparent, transparent)
        enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        acceptDeepLink(intent)
        UiPreferences.updateSystemTheme(resources.configuration)
        refreshWorkspaceAccess()
        applySystemBarTheme(UiPreferences.darkMode.value)
        setContent {
            val dark by UiPreferences.darkMode
            LaunchedEffect(dark) { applySystemBarTheme(dark) }
            CodexTheme {
                if (authorized && workspaceReady) CodexShell(model)
                else Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
                        horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("手机工作区", style = MaterialTheme.typography.headlineSmall)
                        Text(WorkspaceStorage.DISPLAY_ROOT, style = MaterialTheme.typography.titleMedium)
                        when {
                            !authorized -> {
                                Text("授权后，Codex、终端和手机文件管理器可以直接操作同一份项目文件。账号和运行配置保存在应用私有目录。",
                                    style = MaterialTheme.typography.bodyMedium)
                                if (permissionError.isNotBlank()) ErrorText(permissionError)
                                CodexPrimaryButton(onClick = ::requestStorageAccess) { Text("授权文件访问") }
                            }
                            workspaceFailure.isNotBlank() -> {
                                ErrorText(workspaceFailure)
                                CodexPrimaryButton(onClick = { refreshWorkspaceAccess(force = true) }) { Text("重新检查") }
                            }
                            else -> AtlasOperationProgress("正在准备工作区并检查原有项目")
                        }
                    }
                }
            }
        }
    }
}
