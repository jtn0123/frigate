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
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Login
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.VideocamOff
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.jtn.frigateviewer.AppContainer
import com.jtn.frigateviewer.MainActivity
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.container
import com.jtn.frigateviewer.data.Camera
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.profile
import com.jtn.frigateviewer.ui.AppLock
import com.jtn.frigateviewer.ui.AppTheme
import com.jtn.frigateviewer.ui.EmptyAction
import com.jtn.frigateviewer.ui.EmptyState
import com.jtn.frigateviewer.ui.FrigateTheme
import com.jtn.frigateviewer.ui.Group
import com.jtn.frigateviewer.ui.LockScreen
import com.jtn.frigateviewer.ui.Palette
import com.jtn.frigateviewer.ui.PickerChoice
import com.jtn.frigateviewer.ui.RemoteContent
import com.jtn.frigateviewer.ui.ScreenHeader
import com.jtn.frigateviewer.ui.TabSheet
import com.jtn.frigateviewer.ui.loadRemote
import com.jtn.frigateviewer.ui.protectScreenCapture
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Picks the camera for a new widget, or a different one for a placed widget.
 * Android lets any app open it, so it only acts for one of this app's widgets,
 * and with the app lock on it lists nothing until unlocked.
 */
class WidgetSetupActivity : ComponentActivity() {
    private var ownWidget = false

    private val vm: WidgetSetupViewModel by viewModels {
        viewModelFactory {
            initializer { WidgetSetupViewModel(container) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        // Backing out leaves no widget behind.
        setResult(RESULT_CANCELED, result(id))
        if (!isOwnWidget(id)) {
            finish()
            return
        }
        ownWidget = true
        enableEdgeToEdge(SystemBarStyle.dark(Color.TRANSPARENT), SystemBarStyle.dark(Color.TRANSPARENT))
        // Protected until the settings are read, so no frame is captured before the lock is known.
        protectScreenCapture(vm.captureProtected.value)
        lifecycleScope.launch { vm.captureProtected.collect(::protectScreenCapture) }
        setContent {
            FrigateTheme(vm.theme) {
                // The surface gives text the theme's color, as in the app.
                Surface(Modifier.fillMaxSize()) {
                    when (vm.locked) {
                        null -> Unit
                        true -> LockScreen(vm.lockReason, ::unlock)
                        false -> WidgetSetupScreen(
                            vm.cameras,
                            selectedCamera = remember(id) { WidgetChoices(this)[id]?.camera },
                            onRetry = vm::load,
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

    private val openApp = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { vm.reloadAfterSignIn() }

    override fun onStart() {
        // Before super, which tells Compose it started: a lock due now hides the list first.
        if (ownWidget) vm.lock.onForeground()
        super.onStart()
    }

    override fun onStop() {
        super.onStop()
        if (ownWidget && !isChangingConfigurations) vm.lock.onBackground()
    }

    /** Whether [id] is a widget of this app's [CameraWidget], not another app's or a made-up one. */
    private fun isOwnWidget(id: Int): Boolean = id != AppWidgetManager.INVALID_APPWIDGET_ID &&
        AppWidgetManager.getInstance(this).getAppWidgetInfo(id)?.provider == ComponentName(this, CameraWidget::class.java)

    private fun unlock() {
        container.unlock(this) { success, why ->
            if (success) {
                vm.onUnlocked()
            } else {
                vm.onUnlockFailed(why)
            }
        }
    }

    private fun result(id: Int) = Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
}

/** Keeps the widget camera list and unlock state across activity recreations such as rotation. */
internal class WidgetSetupViewModel(private val container: AppContainer) : ViewModel() {
    var cameras by mutableStateOf<Remote<List<Camera>>?>(Remote.Loading)
        private set
    var theme by mutableStateOf(AppTheme.Default)
        private set
    private val _captureProtected = MutableStateFlow(true)
    val captureProtected: StateFlow<Boolean> get() = _captureProtected

    val lock = AppLock()

    private var loaded by mutableStateOf(false)
    private var appLock by mutableStateOf(true)

    /** Null until the settings are read; true while the app lock waits to be unlocked. */
    val locked: Boolean? get() = if (!loaded) null else appLock && lock.locked
    var lockReason by mutableStateOf<String?>(null)
        private set

    private var needsLoad = true
    private var loadJob: Job? = null

    init {
        viewModelScope.launch {
            container.settingsStore.settings.collect { settings ->
                val wasLocked = locked != false
                val wasAppLock = appLock
                theme = AppTheme.byId(settings.theme)
                _captureProtected.value = settings.appLock
                appLock = settings.appLock
                if (!loaded) {
                    loaded = true
                } else if (!wasAppLock && settings.appLock) {
                    lockReason = null
                    lock.lock()
                }
                if (wasLocked && locked == false && needsLoad) load()
            }
        }
    }

    fun onUnlocked() {
        lockReason = null
        lock.unlocked()
        if (needsLoad) load()
    }

    fun onUnlockFailed(reason: String?) {
        lockReason = reason
    }

    fun reloadAfterSignIn() {
        needsLoad = true
        if (locked == false) load()
    }

    fun load() {
        needsLoad = false
        loadJob?.cancel()
        cameras = Remote.Loading
        loadJob = viewModelScope.launch {
            val session = container.resumeSession(container.settingsStore.settings.first(), viewModelScope)
            if (session == null) {
                cameras = null
                return@launch
            }
            var sessionLost = false
            val result = loadRemote(onSessionLost = { sessionLost = true }) {
                val allowed = session.api.profile().allowedCameras
                session.api.config().cameras.filter { camera -> camera.enabled && (allowed == null || camera.name in allowed) }
            }
            cameras = if (sessionLost) null else result
        }
    }
}

/** The cameras to choose from; null [cameras] means nobody is signed in. */
@Composable
fun WidgetSetupScreen(
    cameras: Remote<List<Camera>>?,
    onRetry: () -> Unit,
    onClose: () -> Unit,
    onOpenApp: () -> Unit = {},
    selectedCamera: String? = null,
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
                val state = rememberLazyListState(list.indexOfFirst { it.name == selectedCamera }.coerceAtLeast(0))
                Column(Modifier.navigationBarsPadding().padding(horizontal = 12.dp, vertical = 16.dp)) {
                    Group(title = null) {
                        LazyColumn(Modifier.selectableGroup(), state = state) {
                            items(list, key = { it.name }) { camera ->
                                PickerChoice(camera.label, camera.name == selectedCamera, horizontalPadding = 8.dp) { onPick(camera) }
                            }
                        }
                    }
                }
            }
        }
    }
}
