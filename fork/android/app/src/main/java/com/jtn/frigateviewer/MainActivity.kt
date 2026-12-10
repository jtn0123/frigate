package com.jtn.frigateviewer

import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.toArgb
import androidx.core.content.edit
import androidx.core.graphics.drawable.toDrawable
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.jtn.frigateviewer.alerts.AlertForeground
import com.jtn.frigateviewer.alerts.AlertTarget
import com.jtn.frigateviewer.alerts.AlertWork
import com.jtn.frigateviewer.alerts.OpenCameraAlert
import com.jtn.frigateviewer.alerts.expiryGeneration
import com.jtn.frigateviewer.ui.App
import com.jtn.frigateviewer.ui.AppTheme
import com.jtn.frigateviewer.ui.AppViewModel
import com.jtn.frigateviewer.ui.FrigateTheme
import com.jtn.frigateviewer.ui.LocalPip
import com.jtn.frigateviewer.ui.LockGate
import com.jtn.frigateviewer.ui.LockScreen
import com.jtn.frigateviewer.ui.PipController
import com.jtn.frigateviewer.ui.Tab
import com.jtn.frigateviewer.ui.protectScreenCapture
import com.jtn.frigateviewer.widget.CameraWidget
import com.jtn.frigateviewer.widget.refreshOnForeground
import com.jtn.frigateviewer.work.WorkClipJobs
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val pip by lazy { PipController(this) }
    private val remoteAccess by lazy { container.remoteAccess }

    private val vm: AppViewModel by viewModels {
        viewModelFactory {
            initializer {
                AppViewModel(
                    createSavedStateHandle(),
                    container.settingsStore,
                    media = container.mediaFiles,
                    remoteAccess = remoteAccess,
                    clipJobs = WorkClipJobs(applicationContext),
                    authHistory = FrigateApp.authHistory(),
                )
            }
        }
    }

    private var shortcut by mutableStateOf<ShortcutTarget?>(null)
    private var expiredGeneration by mutableStateOf<Long?>(null)
    private var alertTarget by mutableStateOf<AlertTarget?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Every theme is dark, so the bars' icons stay light whatever the system's own mode.
        enableEdgeToEdge(SystemBarStyle.dark(Color.TRANSPARENT), SystemBarStyle.dark(Color.TRANSPARENT))
        // Start restoring the saved session and camera list immediately instead of waiting for the first Compose frame.
        vm.loaded
        // Once only: a recreated activity has already opened it.
        if (savedInstanceState == null) openFromWidget(intent)
        if (savedInstanceState?.getBoolean("expiry_pending") != false) expiredGeneration = expiryGeneration(this, intent)
        if (savedInstanceState?.getBoolean("alert_pending") != false) alertTarget = AlertTarget.from(this, intent)
        shortcut = if (intent.fromHistory) {
            null
        } else if (savedInstanceState == null) {
            ShortcutTarget.from(intent)
        } else {
            savedInstanceState.getString("shortcut_action")?.let {
                ShortcutTarget(it, savedInstanceState.getString("shortcut_camera"))
            }
        }
        // Only the palette ID is mirrored here so the window and Compose can use it before DataStore returns.
        val launchTheme = AppTheme.byId(getPreferences(MODE_PRIVATE).getString(LAUNCH_THEME, null).orEmpty())
        window.setBackgroundDrawable(launchTheme.colors.background.toArgb().toDrawable())
        setContent {
            ViewerTheme(launchTheme) {
                // Protected until the settings are read, so no frame is captured before the lock is known.
                val captureProtected = !vm.loaded || vm.appLock
                DisposableEffect(captureProtected) {
                    protectScreenCapture(captureProtected)
                    onDispose {}
                }
                ViewerShortcuts(vm, shortcut) { shortcut = null }
                val unlocked = vm.loaded && !vm.locked
                LaunchedEffect(unlocked, expiredGeneration) {
                    if (unlocked) {
                        expiredGeneration?.let(vm::openExpiredAlert)
                        expiredGeneration = null
                    }
                }
                AlertForeground(vm)
                OpenCameraAlert(alertTarget, vm) {
                    alertTarget = null
                    setIntent(Intent(intent).replaceExtras(null as Bundle?).setIdentifier(null))
                }
                var reason by remember { mutableStateOf<String?>(null) }
                // The app stays beneath the lock, so unlocking returns to every screen as it was.
                LockGate(
                    isLocked = { vm.loaded && vm.appLock && vm.lock.locked },
                    lock = {
                        LockScreen(reason) {
                            container.unlock(this@MainActivity) { success, why ->
                                reason = why
                                if (success) vm.lock.unlocked()
                            }
                        }
                    },
                ) { locked ->
                    // Leaving the app from the lock screen must not float a video window.
                    CompositionLocalProvider(LocalPip provides pip.takeUnless { locked }) { App(vm, container.updater) }
                }
            }
        }
    }

    @Composable
    private fun ViewerTheme(launchTheme: AppTheme, content: @Composable () -> Unit) {
        val theme = if (vm.loaded) vm.theme else launchTheme
        LaunchedEffect(vm.loaded, vm.unsavedSession, theme) {
            if (vm.loaded && !vm.unsavedSession) {
                getPreferences(MODE_PRIVATE).edit { putString(LAUNCH_THEME, theme.id) }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) splashScreen.setSplashScreenTheme(theme.launchStyle)
            }
        }
        FrigateTheme(theme, content)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("shortcut_action", shortcut?.action)
        outState.putString("shortcut_camera", shortcut?.key)
        outState.putBoolean("expiry_pending", expiredGeneration != null)
        outState.putBoolean("alert_pending", alertTarget != null)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        expiredGeneration = expiryGeneration(this, intent)
        shortcut = ShortcutTarget.from(intent)
        alertTarget = AlertTarget.from(this, intent)
        openFromWidget(intent)
    }

    /** A tapped widget opens its camera over the camera list; another app's intent naming one is ignored. */
    private fun openFromWidget(intent: Intent) {
        val camera = intent.getStringExtra(CameraWidget.EXTRA_CAMERA) ?: return
        if (!WidgetLaunch.isFromWidget(this, intent)) return
        vm.nav.clear()
        vm.nav.tab = Tab.CAMERAS
        vm.nav.openCamera(camera)
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        pip.inPip = isInPictureInPictureMode
        // The video window was closed after the app stopped: the refresh its stop put off is due now.
        if (!isInPictureInPictureMode && !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) refreshWidgets()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        pip.onUserLeaveHint()
    }

    private var widgetRoute: Job? = null

    override fun onResume() {
        super.onResume()
        AlertWork.refreshPermission()
    }

    override fun onStart() {
        // Before super, which tells the screens they started: a lock due now holds them paused.
        vm.lock.onForeground()
        super.onStart()
        remoteAccess?.foreground()
        widgetRoute = lifecycleScope.launch { refreshOnForeground(applicationContext, remoteAccess) }
    }

    override fun onStop() {
        super.onStop()
        vm.snapshots.flush()
        vm.lock.onBackground()
        widgetRoute?.cancel()
        remoteAccess?.background()
        // Not while a video floats in its window: the app is still in use.
        if (!isInPictureInPictureMode) refreshWidgets()
    }

    /** Reviews may have been marked, so the widgets' counts are refreshed after every visit. */
    private fun refreshWidgets() {
        CameraWidget.requestUpdate(applicationContext)
    }
}

private const val LAUNCH_THEME = "launch_theme"

internal val AppTheme.launchStyle: Int get() = when (this) {
    AppTheme.T3_CODE -> R.style.Theme_FrigateViewer_Launch
    AppTheme.T3_CHAT -> R.style.Theme_FrigateViewer_Launch_Chat
    AppTheme.GROVE -> R.style.Theme_FrigateViewer_Launch_Grove
    AppTheme.OCEAN -> R.style.Theme_FrigateViewer_Launch_Ocean
    AppTheme.EMBER -> R.style.Theme_FrigateViewer_Launch_Ember
    AppTheme.IRIS -> R.style.Theme_FrigateViewer_Launch_Iris
}
