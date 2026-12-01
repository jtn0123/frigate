package com.jtn.frigateviewer.alerts

import android.Manifest
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.container
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.Session
import com.jtn.frigateviewer.data.profile
import com.jtn.frigateviewer.data.remote
import com.jtn.frigateviewer.ui.Group
import com.jtn.frigateviewer.ui.Info
import com.jtn.frigateviewer.ui.Toggle
import kotlinx.coroutines.launch

@Composable
internal fun AlertSettings(session: Session, label: (String) -> String) = key(session.settings.generation) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    AlertSection(expanded, onExpand = { expanded = !expanded }) {
        AlertChoices(session, label)
    }
}

@Composable
internal fun AlertSection(expanded: Boolean, onExpand: () -> Unit, content: @Composable () -> Unit) {
    Group(stringResource(R.string.alert_title)) {
        Info(
            Icons.Outlined.Notifications,
            stringResource(R.string.alert_choose),
            stringResource(R.string.alert_scope),
            onClick = onExpand,
        )
        if (expanded) {
            AlertText(R.string.alert_delay)
            content()
        }
    }
}

@Composable
private fun AlertChoices(session: Session, label: (String) -> String) {
    val context = LocalContext.current
    val store = context.container.settingsStore
    val saved by store.settings.collectAsState(initial = session.settings)
    val scope = rememberCoroutineScope()
    val notifications = remember(context) { AlertNotifications(context) }
    var allowed by remember { mutableStateOf<Remote<List<String>>>(Remote.Loading) }
    var attempt by remember { mutableStateOf(0) }
    var pending by rememberSaveable { mutableStateOf<String?>(null) }
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    var blocked by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(session.client, attempt) {
        allowed = remote { requireNotNull(session.api.profile().alertCameras(session.settings)).sorted() }
    }
    fun select(camera: String, enabled: Boolean) {
        scope.launch {
            if (!enabled || notifications.permitted) store.alerts.setEnabled(session.settings, camera, enabled)
        }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        blocked = !granted || !notifications.permitted
        if (!blocked) pending?.let { select(it, true) }
        pending = null
    }
    when (val cameras = allowed) {
        Remote.Loading -> AlertText(R.string.alert_loading)
        is Remote.Failed -> TextButton(onClick = { attempt++ }) { Text(stringResource(R.string.alert_retry)) }
        is Remote.Ready -> {
            if (cameras.value.isEmpty()) AlertText(R.string.alert_no_cameras)
            if (saved.appLock) AlertText(R.string.alert_lock)
            if (session.settings.generation < 0) AlertText(R.string.alert_unsaved)
            AlertCameraRows(
                cameras.value.associateWith(label),
                saved.cameraAlerts,
                !saved.appLock && saved.canResume &&
                    session.settings.generation >= 0,
                edit = { editing = it },
            ) { camera, enable ->
                when {
                    !enable || notifications.permitted -> select(camera, enable)
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !hasPostPermission(context) -> {
                        pending = camera
                        permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                    else -> blocked = true
                }
            }
        }
    }
    editing?.let { camera ->
        val cursor = saved.cameraAlerts[camera]
        if (cursor != null && (allowed as? Remote.Ready)?.value?.contains(camera) == true) {
            ObjectFilter(label(camera), cursor.objects, dismiss = { editing = null }) { labels ->
                scope.launch { store.alerts.setObjects(session.settings, camera, labels) }
                editing = null
            }
        }
    }
    if (blocked) {
        TextButton(onClick = {
            val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            context.startActivity(intent)
            blocked = false
        }) { Text(stringResource(R.string.alert_permission_settings)) }
    }
}

@Composable
private fun AlertText(resource: Int) =
    Text(stringResource(resource), Modifier.padding(horizontal = 16.dp, vertical = 4.dp), style = MaterialTheme.typography.bodyMedium)

@Composable
internal fun AlertCameraRows(
    cameras: Map<String, String>,
    selected: Map<String, AlertCursor>,
    enabled: Boolean,
    edit: (String) -> Unit,
    select: (String, Boolean) -> Unit,
) {
    Column {
        cameras.forEach { (name, label) ->
            Toggle(
                label,
                stringResource(if (name in selected) R.string.alert_on else R.string.alert_off),
                name in selected,
                { select(name, it) },
                enabled = enabled || name in selected,
            )
            selected[name]?.let { cursor ->
                TextButton(onClick = { edit(name) }, enabled = enabled) {
                    val labels = cursor.objects.joinToString(", ").ifEmpty { stringResource(R.string.alert_all) }
                    Text(stringResource(R.string.alert_objects, labels))
                }
            }
        }
    }
}
