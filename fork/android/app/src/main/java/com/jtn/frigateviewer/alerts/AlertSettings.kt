package com.jtn.frigateviewer.alerts

import android.Manifest
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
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
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.Session
import com.jtn.frigateviewer.data.StorageState
import com.jtn.frigateviewer.data.remote
import com.jtn.frigateviewer.ui.Group
import com.jtn.frigateviewer.ui.Info
import com.jtn.frigateviewer.ui.Palette
import com.jtn.frigateviewer.ui.Toggle
import com.jtn.frigateviewer.ui.dayLabel
import com.jtn.frigateviewer.ui.formatTime
import com.jtn.frigateviewer.ui.resolve
import kotlinx.coroutines.launch

@Composable
internal fun AlertSettings(session: Session, preferences: AlertPreferences, label: (String) -> String) {
    val settings by session.settingsFlow.collectAsState()
    key(settings.generation) {
        var expanded by rememberSaveable { mutableStateOf(false) }
        val context = LocalContext.current
        val notifications = remember(context) { AlertNotifications(context) }
        var permitted by remember { mutableStateOf(notifications.permitted) }
        LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { permitted = notifications.permitted }
        AlertSection(expanded, settings.cameraAlerts.size, paused = settings.appLock || !permitted, onExpand = { expanded = !expanded }) {
            val checked = settings.lastAlertCheckMs
            val last = when {
                checked > 0 -> {
                    val seconds = checked / 1000.0
                    val stamp = stringResource(R.string.widget_date_time, dayLabel(seconds).resolve(), formatTime(seconds))
                    stringResource(R.string.alert_last_checked, stamp)
                }
                settings.cameraAlerts.isNotEmpty() -> stringResource(R.string.alert_never_checked)
                else -> null
            }
            if (last != null) {
                Text(last, Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodyMedium, color = Palette.TextSecondary)
            }
            AlertChoices(session, preferences, label, notifications, permitted) { permitted = it }
        }
    }
}

@Composable
internal fun AlertSection(expanded: Boolean, selectedCount: Int, paused: Boolean, onExpand: () -> Unit, content: @Composable () -> Unit) {
    val summary = when {
        selectedCount == 0 -> stringResource(R.string.alert_none_on)
        paused -> stringResource(R.string.alert_summary_paused)
        else -> pluralStringResource(R.plurals.alert_cameras_on, selectedCount, selectedCount)
    }
    Group(stringResource(R.string.alert_title)) {
        Info(
            Icons.Outlined.Notifications,
            stringResource(R.string.alert_choose),
            summary,
            onClick = onExpand,
            actionLabel = stringResource(if (expanded) R.string.alert_collapse else R.string.alert_expand),
            trailingIcon = if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
        )
        if (expanded) {
            AlertText(R.string.alert_delay)
            content()
        }
    }
}

@Composable
private fun AlertChoices(
    session: Session,
    preferences: AlertPreferences,
    label: (String) -> String,
    notifications: AlertNotifications,
    permitted: Boolean,
    onPermission: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    val saved by session.settingsFlow.collectAsState()
    val scope = rememberCoroutineScope()
    var access by remember(session.client) { mutableStateOf<Remote<AlertAccess>>(Remote.Loading) }
    val recorder = (access as? Remote.Ready)?.value
    var attempt by remember { mutableStateOf(0) }
    var pending by rememberSaveable { mutableStateOf<String?>(null) }
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    var blocked by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(permitted) {
        if (permitted) blocked = false
    }
    LaunchedEffect(session.client, attempt) {
        access = remote { session.api.alertAccess(session.settings) }
    }
    fun select(camera: String, enabled: Boolean) {
        scope.launch {
            if (!enabled || notifications.permitted) {
                val state = preferences.setEnabled(session.settings, camera, enabled, recorder?.serverNowMs())
                if (enabled && state == StorageState.READY && !session.settings.appLock) notifications.ensureChannel()
            }
        }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val allowed = granted && notifications.permitted
        onPermission(allowed)
        blocked = !allowed
        AlertWork.refreshPermission()
        if (!blocked) pending?.let { select(it, true) }
        pending = null
    }
    when (val result = access) {
        Remote.Loading -> AlertText(R.string.alert_loading)
        is Remote.Failed -> {
            AlertText(R.string.alert_access_failed)
            TextButton(onClick = { attempt++ }, modifier = Modifier.padding(start = 4.dp)) { Text(stringResource(R.string.retry)) }
        }
        is Remote.Ready -> {
            val cameras = result.value.cameras
            if (cameras.isEmpty()) AlertText(R.string.alert_no_cameras)
            if (saved.appLock) AlertText(R.string.alert_lock)
            if (saved.generation < 0) AlertText(R.string.alert_unsaved)
            AlertCameraRows(
                cameras.associateWith(label),
                saved.cameraAlerts,
                !saved.appLock && saved.canResume &&
                    saved.generation >= 0,
                edit = { editing = it },
                permitted = permitted,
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
        if (cursor != null && recorder?.cameras?.contains(camera) == true) {
            ObjectFilter(label(camera), cursor.objects, dismiss = { editing = null }) { labels ->
                scope.launch { preferences.setObjects(session.settings, camera, labels, recorder.serverNowMs()) }
                editing = null
            }
        }
    }
    if (blocked || (!permitted && saved.cameraAlerts.isNotEmpty())) {
        TextButton(modifier = Modifier.padding(start = 4.dp), onClick = {
            val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            context.startActivity(intent)
        }) { Text(stringResource(R.string.alert_permission_settings)) }
    }
}

@Composable
private fun AlertText(resource: Int) =
    Text(
        stringResource(resource),
        Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        style = MaterialTheme.typography.bodyMedium,
        color = Palette.TextSecondary,
    )

@Composable
internal fun AlertCameraRows(
    cameras: Map<String, String>,
    selected: Map<String, AlertCursor>,
    enabled: Boolean,
    edit: (String) -> Unit,
    permitted: Boolean = true,
    select: (String, Boolean) -> Unit,
) {
    Column {
        cameras.forEach { (name, label) ->
            val subscribed = name in selected
            val paused = subscribed && !permitted
            val description = when {
                paused -> R.string.alert_paused
                subscribed -> R.string.alert_on
                else -> R.string.alert_off
            }
            Toggle(
                label,
                stringResource(description),
                subscribed && permitted,
                { select(name, it) },
                padding = PaddingValues(start = 16.dp, end = 16.dp, top = 16.dp, bottom = if (subscribed) 0.dp else 16.dp),
                enabled = !paused && (enabled || subscribed),
            )
            if (paused) {
                TextButton(modifier = Modifier.padding(start = 4.dp), onClick = {
                    select(name, false)
                }) { Text(stringResource(R.string.alert_unsubscribe, label)) }
            }
            selected[name]?.let { cursor ->
                TextButton(onClick = { edit(name) }, enabled = enabled, modifier = Modifier.padding(start = 4.dp)) {
                    val labels = cursor.objects.joinToString(", ").ifEmpty { stringResource(R.string.alert_all) }
                    Text(stringResource(R.string.alert_objects, labels))
                }
            }
        }
    }
}
