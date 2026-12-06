package com.jtn.frigateviewer.widget

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Login
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.VideocamOff
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.jtn.frigateviewer.MainActivity
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.container
import com.jtn.frigateviewer.data.Camera
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.profile
import com.jtn.frigateviewer.ui.AppTheme
import com.jtn.frigateviewer.ui.EmptyAction
import com.jtn.frigateviewer.ui.EmptyState
import com.jtn.frigateviewer.ui.FrigateTheme
import com.jtn.frigateviewer.ui.Group
import com.jtn.frigateviewer.ui.LockScreen
import com.jtn.frigateviewer.ui.Palette
import com.jtn.frigateviewer.ui.RemoteContent
import com.jtn.frigateviewer.ui.ScreenHeader
import com.jtn.frigateviewer.ui.TabSheet
import com.jtn.frigateviewer.ui.loadRemote
import com.jtn.frigateviewer.ui.protectScreenCapture
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Picks the camera for a new widget, or a different one for a placed widget.
 * Android lets any app open it, so it only acts for one of this app's widgets,
 * and with the app lock on it lists nothing until unlocked.
 */
class WidgetSetupActivity : ComponentActivity() {
    private var cameras by mutableStateOf<Remote<List<Camera>>?>(Remote.Loading)
    private var theme by mutableStateOf(AppTheme.Default)

    /** Null until the settings are read; true while the app lock waits to be unlocked. */
    private var locked by mutableStateOf<Boolean?>(null)
    private var lockReason by mutableStateOf<String?>(null)
    private var settingsJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        // Backing out leaves no widget behind.
        setResult(RESULT_CANCELED, result(id))
        if (!isOwnWidget(id)) {
            finish()
            return
        }
        enableEdgeToEdge(SystemBarStyle.dark(Color.TRANSPARENT), SystemBarStyle.dark(Color.TRANSPARENT))
        readSettings()
        setContent {
            FrigateTheme(theme) {
                // The surface gives text the theme's color, as in the app.
                Surface(Modifier.fillMaxSize()) {
                    when (locked) {
                        null -> Unit
                        true -> LockScreen(lockReason, ::unlock)
                        false -> WidgetSetupScreen(
                            cameras,
                            onRetry = ::load,
                            onClose = ::finish,
                            onOpenApp = { openApp.launch(Intent(this, MainActivity::class.java)) },
                        ) { camera ->
                            WidgetChoices(this).set(id, WidgetChoice(camera.name, camera.label))
                            CameraWidget.requestUpdate(applicationContext, intArrayOf(id))
                            setResult(RESULT_OK, result(id))
                            finish()
                        }
                    }
                }
            }
        }
    }

    private val openApp = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { readSettings() }

    private fun readSettings() {
        locked = null
        // Protected until the settings are read, so no frame is captured before the lock is known.
        protectScreenCapture(true)
        settingsJob?.cancel()
        settingsJob = lifecycleScope.launch {
            var initial = true
            container.settingsStore.settings.collect { settings ->
                theme = AppTheme.byId(settings.theme)
                protectScreenCapture(settings.appLock)
                if (initial) {
                    initial = false
                    locked = settings.appLock
                    if (!settings.appLock) load()
                }
            }
        }
    }

    /** Whether [id] is a widget of this app's [CameraWidget], not another app's or a made-up one. */
    private fun isOwnWidget(id: Int): Boolean = id != AppWidgetManager.INVALID_APPWIDGET_ID &&
        AppWidgetManager.getInstance(this).getAppWidgetInfo(id)?.provider == ComponentName(this, CameraWidget::class.java)

    private fun unlock() {
        container.unlock(this) { success, why ->
            if (success) {
                locked = false
                load()
            } else {
                lockReason = why
            }
        }
    }

    private fun load() {
        cameras = Remote.Loading
        lifecycleScope.launch {
            val session = container.resumeSession(container.settingsStore.settings.first(), lifecycleScope)
            cameras = session?.let {
                loadRemote(onSessionLost = {}) {
                    val allowed = it.api.profile().allowedCameras
                    it.api.config().cameras.filter { camera -> camera.enabled && (allowed == null || camera.name in allowed) }
                }
            }
        }
    }

    private fun result(id: Int) = Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
}

/** The cameras to choose from; null [cameras] means nobody is signed in. */
@Composable
fun WidgetSetupScreen(
    cameras: Remote<List<Camera>>?,
    onRetry: () -> Unit,
    onClose: () -> Unit,
    onOpenApp: () -> Unit = {},
    onPick: (Camera) -> Unit,
) {
    Column(Modifier.fillMaxSize().background(Palette.Chrome)) {
        ScreenHeader(title = stringResource(R.string.widget_setup_title), subtitle = stringResource(R.string.widget_setup_subtitle)) {
            IconButton(onClick = onClose) { Icon(Icons.Outlined.Close, contentDescription = stringResource(R.string.cancel)) }
        }
        TabSheet {
            if (cameras == null) {
                EmptyState(
                    Icons.AutoMirrored.Outlined.Login,
                    stringResource(R.string.widget_setup_signed_out),
                    detail = stringResource(R.string.widget_setup_signed_out_detail),
                    action = EmptyAction(stringResource(R.string.widget_open_app), onOpenApp),
                )
                return@TabSheet
            }
            RemoteContent(cameras, onRetry = onRetry) { list ->
                if (list.isEmpty()) {
                    EmptyState(Icons.Outlined.VideocamOff, stringResource(R.string.no_cameras))
                    return@RemoteContent
                }
                Column(
                    Modifier.verticalScroll(rememberScrollState()).navigationBarsPadding().padding(horizontal = 12.dp, vertical = 16.dp),
                ) {
                    Group(title = null) {
                        list.forEach { camera ->
                            Text(
                                camera.label,
                                style = MaterialTheme.typography.bodyLarge,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable(role = Role.Button) { onPick(camera) }
                                    .padding(horizontal = 20.dp, vertical = 16.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}
