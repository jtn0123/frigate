package com.jtn.frigateviewer.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Build
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Logout
import androidx.compose.material.icons.automirrored.outlined.PlaylistAddCheck
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.DoneAll
import androidx.compose.material.icons.outlined.Fingerprint
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.MonitorHeart
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material.icons.outlined.Verified
import androidx.compose.material.icons.outlined.VideoLibrary
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.jtn.frigateviewer.BuildConfig
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.alerts.AlertSettings
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.Session
import com.jtn.frigateviewer.tunnel.ObservedOutage
import com.jtn.frigateviewer.tunnel.TunnelStatus
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.delay

internal val LocalSessionExit = staticCompositionLocalOf<EmptyAction?> { null }

@Composable
internal fun confirmedSessionExit(changesServer: Boolean, onExit: () -> Unit): EmptyAction {
    var confirmSignOut by rememberSaveable(changesServer) { mutableStateOf(false) }
    val signOut = stringResource(if (changesServer) R.string.set_change_server else R.string.set_sign_out)
    if (confirmSignOut) {
        AlertDialog(
            onDismissRequest = { confirmSignOut = false },
            title = {
                Text(stringResource(if (changesServer) R.string.set_change_server_confirm else R.string.set_sign_out_confirm))
            },
            text = { Text(stringResource(R.string.set_sign_out_detail)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmSignOut = false
                    onExit()
                }) { Text(signOut, color = Palette.Alert) }
            },
            dismissButton = { TextButton(onClick = { confirmSignOut = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }

    return remember(signOut) { EmptyAction(signOut) { confirmSignOut = true } }
}

@Composable
fun SettingsScreen(vm: AppViewModel, session: Session) {
    val settings by session.settingsFlow.collectAsState()
    var showCertificate by rememberSaveable { mutableStateOf(false) }
    val signOut = LocalSessionExit.current ?: confirmedSessionExit(settings.username.isEmpty(), vm::logout)
    ObserveSettingsOutage(vm, session)
    Column(Modifier.fillMaxSize()) {
        ScreenHeader(title = stringResource(R.string.set_title), subtitle = null)
        TabSheet {
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                Group(title = null) {
                    Info(
                        Icons.Outlined.VideoLibrary,
                        stringResource(R.string.saved_clips),
                        stringResource(R.string.clips_on_server),
                        onClick = { vm.nav.push(Overlay.SavedClips()) },
                    )
                }
                Group(stringResource(R.string.set_group_server)) {
                    Info(Icons.Outlined.Link, stringResource(R.string.set_address), settings.baseUrl.trimEnd('/'))
                    Info(
                        Icons.Outlined.Person,
                        stringResource(R.string.set_signed_in_as),
                        settings.username.ifEmpty { stringResource(R.string.set_no_login) },
                    )
                    ServerVersionNotice(session.client, vm.serverVersion)
                    Info(Icons.Outlined.Storage, stringResource(R.string.set_frigate_version), versionText(vm.serverVersion).resolve())
                    Info(
                        Icons.Outlined.MonitorHeart,
                        stringResource(R.string.set_server_health),
                        stringResource(R.string.set_server_health_detail),
                        onClick = { vm.nav.push(Overlay.Health) },
                    )
                    if (settings.certificatePin.isNotEmpty()) {
                        Info(
                            Icons.Outlined.Verified,
                            stringResource(R.string.set_trusted_certificate),
                            shortFingerprint(settings.certificatePin),
                            onClick = { showCertificate = true },
                        )
                    }
                }
                vm.remoteAccess?.let { remote ->
                    Group(stringResource(R.string.set_group_remote_access)) {
                        RemoteAccessSettings(remote, onShowLog = { vm.nav.push(Overlay.TunnelLog) })
                        AuthHistory(vm)
                    }
                }
                Group(stringResource(R.string.set_group_review)) {
                    Toggle(
                        title = stringResource(R.string.set_track_reviews),
                        description = stringResource(R.string.set_track_reviews_detail),
                        checked = settings.trackReviews,
                        onChange = vm::setTrackReviews,
                        icon = Icons.AutoMirrored.Outlined.PlaylistAddCheck,
                    )
                    if (settings.trackReviews) {
                        Toggle(
                            title = stringResource(R.string.set_mark_on_open),
                            description = stringResource(R.string.set_mark_on_open_detail),
                            checked = settings.markReviewedOnOpen,
                            onChange = vm::setMarkReviewedOnOpen,
                            icon = Icons.Outlined.DoneAll,
                        )
                    }
                }
                Group(stringResource(R.string.set_group_security)) {
                    AppLockToggle(vm)
                }
                Group(stringResource(R.string.set_group_appearance)) {
                    ThemePicker(selected = vm.theme, onSelect = vm::setTheme)
                }
                UnencryptedConnection(vm, session)
                AlertSettings(session, vm.alertPreferences, vm::cameraLabel)
                Group(stringResource(R.string.set_group_about)) {
                    Info(
                        Icons.Outlined.Info,
                        stringResource(R.string.set_app_version),
                        stringResource(R.string.set_version_build, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE),
                    )
                    Text(
                        stringResource(R.string.set_live_video_detail),
                        Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = Palette.TextSecondary,
                    )
                }
                Group(title = null) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable(role = Role.Button, onClick = signOut.onClick)
                            .heightIn(min = 56.dp)
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        Icon(Icons.AutoMirrored.Outlined.Logout, contentDescription = null, tint = Palette.Alert)
                        Text(
                            signOut.label,
                            style = MaterialTheme.typography.bodyLarge,
                            color = Palette.Alert,
                        )
                    }
                }
            }
        }
    }

    if (showCertificate) {
        AlertDialog(
            onDismissRequest = { showCertificate = false },
            icon = { Icon(Icons.Outlined.Verified, contentDescription = null) },
            title = { Text(stringResource(R.string.set_trusted_certificate)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.set_certificate_detail))
                    Text(settings.certificatePin, style = MonoSmall, color = Palette.TextPrimary)
                }
            },
            confirmButton = { TextButton(onClick = { showCertificate = false }) { Text(stringResource(R.string.set_done)) } },
        )
    }
}

/**
 * Keeps Settings' observed outage status current while Settings stays open, using silent camera
 * reads instead of adding automatic route checks.
 */
@Composable
private fun ObserveSettingsOutage(vm: AppViewModel, session: Session) {
    var handledSignal by remember(vm) { mutableIntStateOf(0) }
    LaunchedEffect(vm, vm.feed.confirmedOutageSignal) {
        val signal = vm.feed.confirmedOutageSignal
        if (signal != 0 && signal != handledSignal) {
            handledSignal = signal
            val serverUnreachable = vm.remoteAccess?.unreachable == true || vm.hasUnreachableGridLoad
            if (!serverUnreachable && !vm.cameraStatus.refreshing && !vm.startup.reading) {
                vm.refreshCamerasSilently()
            }
        }
    }
    LaunchedEffect(vm, vm.feed.connected) {
        if (vm.feed.connected) {
            val recovering = vm.cameraStatus.cachedAt != null || vm.remoteAccess?.status == TunnelStatus.ExternalUnavailable
            if (recovering && !vm.cameraStatus.refreshing && !vm.startup.reading) {
                vm.refreshCamerasSilently()
            }
        }
    }
    val remote = vm.remoteAccess
    val showingOutage = remote != null && remote.hasNetwork && (
        remote.status == TunnelStatus.ExternalUnavailable ||
            remote.observedOutage != ObservedOutage.NONE
        )
    LaunchedEffect(vm, session.api, showingOutage) {
        if (!showingOutage) return@LaunchedEffect
        while (true) {
            delay(SETTINGS_RECOVERY_POLL_MS)
            if (!vm.cameraStatus.refreshing && !vm.startup.reading) {
                vm.refreshCamerasSilently()?.join()
            }
            if (vm.cameraStatus.failedResult == null && vm.hasUnreachableReviewLoad && !vm.refreshingReviews) {
                vm.reviewStore.refresh(session.api)?.join()
            }
        }
    }
}

private const val SETTINGS_RECOVERY_POLL_MS = 15_000L

@Composable
private fun AuthHistory(vm: AppViewModel) {
    var open by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    val res = LocalResources.current
    Info(
        Icons.Outlined.Info,
        stringResource(R.string.auth_history),
        stringResource(R.string.auth_history_detail),
        onClick = { open = true },
    )
    if (open) {
        val entries = vm.authHistory.entries
        AlertDialog(
            onDismissRequest = { open = false },
            title = { Text(stringResource(R.string.auth_history)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (entries.isEmpty()) {
                        Text(
                            stringResource(R.string.auth_history_empty),
                            style = MaterialTheme.typography.bodyMedium,
                            color = Palette.TextSecondary,
                        )
                    } else {
                        val clock = remember { DateFormat.getTimeInstance() }
                        entries.forEach { Text("${clock.format(Date(it.at))}  ${authEventText(it.text).resolve()}", style = MonoSmall) }
                    }
                }
            },
            dismissButton = {
                TextButton(
                    enabled = entries.isNotEmpty(),
                    onClick = {
                        val report = authHistoryReport(
                            entries = entries,
                            about = listOf(
                                "App ${BuildConfig.VERSION_NAME} (${BuildConfig.BUILD_TYPE})",
                                "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.MANUFACTURER} ${Build.MODEL}",
                            ),
                            resources = res,
                        )
                        context.getSystemService(ClipboardManager::class.java)
                            .setPrimaryClip(ClipData.newPlainText(res.getString(R.string.auth_history_report_title), report))
                    },
                ) {
                    Text(stringResource(R.string.set_log_copy))
                }
            },
            confirmButton = { TextButton(onClick = { open = false }) { Text(stringResource(R.string.set_done)) } },
        )
    }
}

internal fun versionText(version: Remote<String>): UiText = when (version) {
    Remote.Loading -> uiText(R.string.settings_version_checking)
    is Remote.Ready -> UiText.Plain(version.value)
    is Remote.Failed -> uiText(R.string.settings_version_unknown, version.text)
}

/** The first and last three bytes, enough to recognize a fingerprint at a glance. */
internal fun shortFingerprint(fingerprint: String): String {
    val bytes = fingerprint.split(':')
    if (bytes.size <= FINGERPRINT_ENDS * 2) return fingerprint
    return bytes.take(FINGERPRINT_ENDS).joinToString(":") + " … " + bytes.takeLast(FINGERPRINT_ENDS).joinToString(":")
}

/** An optional muted title over a card of rows; the rows need no dividers on its 28dp corners. */
@Composable
internal fun Group(title: String?, content: @Composable ColumnScope.() -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (title != null) {
            Text(
                title,
                style = MaterialTheme.typography.titleSmall,
                color = Palette.TextSecondary,
                modifier = Modifier.padding(start = 16.dp).semantics { heading() },
            )
        }
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(28.dp)).background(Palette.Surface).padding(vertical = 4.dp),
        ) {
            content()
        }
    }
}

/** An icon, a label and its value below; with [onClick], a chevron says it opens something. */
@Composable
internal fun Info(
    icon: ImageVector,
    label: String,
    value: String,
    onClick: (() -> Unit)? = null,
    /** What a tap does, for TalkBack ("Double tap to …"); "Show [label]" unless the row is an action. */
    actionLabel: String? = null,
    trailingIcon: ImageVector = Icons.Outlined.ChevronRight,
) {
    val interaction = if (onClick == null) {
        Modifier.semantics(mergeDescendants = true) {}
    } else {
        Modifier.clickable(onClickLabel = actionLabel ?: stringResource(R.string.set_show_row, label), onClick = onClick)
    }
    Row(
        Modifier
            .fillMaxWidth()
            .then(interaction)
            .heightIn(min = 72.dp)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Icon(icon, contentDescription = null, tint = Palette.TextSecondary)
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            Text(
                value,
                style = MaterialTheme.typography.bodyMedium,
                color = Palette.TextSecondary,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (onClick !=
            null
        ) {
            Icon(trailingIcon, contentDescription = null, tint = Palette.TextSecondary.copy(alpha = CHEVRON_ALPHA))
        }
    }
}

private const val FINGERPRINT_ENDS = 3
private const val CHEVRON_ALPHA = 0.42f

/** Turning the lock on asks to unlock first, so it cannot be turned on in a way that locks the user out. */
@Composable
private fun AppLockToggle(vm: AppViewModel) {
    val activity = LocalActivity.current
    val available = activity?.canUnlock() == true
    Toggle(
        title = stringResource(R.string.set_require_unlock),
        description = if (available || vm.appLock) {
            stringResource(R.string.set_require_unlock_detail)
        } else {
            stringResource(R.string.set_require_unlock_unavailable)
        },
        checked = vm.appLock,
        onChange = { on ->
            if (!on) {
                vm.setAppLock(false)
            } else {
                activity?.authenticate { success, _ ->
                    if (success) {
                        vm.lock.unlocked()
                        vm.setAppLock(true)
                    }
                }
            }
        },
        icon = Icons.Outlined.Fingerprint,
        enabled = available || vm.appLock,
    )
}
