package com.jtn.frigateviewer.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.Camera
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.tunnel.OriginAnswer
import com.jtn.frigateviewer.tunnel.RemoteAccess
import com.jtn.frigateviewer.tunnel.TunnelStatus
import com.jtn.frigateviewer.tunnel.refreshNetworkState
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

internal const val WIFIMAN = "com.ubnt.usurvey"

internal fun wifiManIntent(launch: (String) -> Intent?): Intent =
    launch(WIFIMAN) ?: Intent(Intent.ACTION_VIEW, "https://play.google.com/store/apps/details?id=$WIFIMAN".toUri())

private val NETWORK_FAILURES = setOf(Failure.Offline, Failure.Timeout, Failure.ServerNotFound)

@Composable
internal fun showCameraRemoteHelp(vm: AppViewModel): Boolean {
    val remote = vm.remoteAccess
    val cameras = (vm.cameras as? Remote.Ready)?.value
    if (remote != null) ObserveCameraPictures(vm, remote, cameras)
    val failure = (vm.cameras as? Remote.Failed)?.takeIf {
        it.failure in NETWORK_FAILURES || remote?.unreachable == true
    }
    val cachedAt = vm.cameraStatus.cachedAt
    val message = if (vm.cameraStatus.refreshing) R.string.status_saved_cameras else R.string.status_cameras_cached
    val restored = cachedAt != null && vm.startup.confirmed == null
    val routeBlocked = remote?.unreachable == true && (vm.cameras == Remote.Loading || restored)
    if (remote != null && (failure != null || routeBlocked)) {
        val showOnlyRoute = cameras == null && failure?.failure != Failure.CertificateRejected
        Column(
            (if (showOnlyRoute) Modifier.fillMaxSize() else Modifier.fillMaxWidth()).padding(horizontal = 20.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
        ) {
            if (showOnlyRoute && failure != null) Text(failure.text.resolve(), textAlign = TextAlign.Center)
            if (cachedAt != null) CachedCameraText(message, cachedAt, TextAlign.Center)
            RouteHelp(remote, centered = true)
        }
        return showOnlyRoute
    }
    if (cachedAt != null) {
        if (remote?.unreachable == true) {
            Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp)) {
                CachedCameraText(message, cachedAt, TextAlign.Start)
                RouteConsent(remote, compact = true)
                RouteActions(remote, Alignment.Start, compact = true, onCheck = vm.cameraStatus::begin)
            }
        } else {
            CachedUpdateLine(message, cachedAt, vm::refreshCameras)
        }
    }
    return false
}

@Composable
private fun CachedCameraText(message: Int, updatedAt: Long, align: TextAlign) {
    Text(
        stringResource(message, timeAgo(updatedAt / 1000.0, LocalNow.current).resolve()),
        style = MaterialTheme.typography.bodySmall,
        color = Palette.TextSecondary,
        textAlign = align,
    )
}

@Composable
private fun ObserveCameraPictures(vm: AppViewModel, remote: RemoteAccess, cameras: List<Camera>?) {
    val generation = remote.routeGeneration
    LaunchedEffect(generation, cameras, remote.routeReady) {
        if (cameras != null && remote.routeReady) {
            val previous = cameras.associate { it.name to vm.snapshots[it.name].frame }
            snapshotFlow {
                cameras.any {
                    val frame = vm.snapshots[it.name].takeUnless { snapshot -> snapshot.cached }?.frame
                    frame != null && frame !== previous[it.name]
                }
            }
                .first { it }
            remote.observations.picture(generation)
        }
    }
}

@Composable
internal fun LoginRemoteHelp(vm: AppViewModel, retry: () -> Unit) {
    val remote = vm.remoteAccess ?: return
    var log by rememberSaveable { mutableStateOf(false) }
    if (remote.hasTunnelLog) {
        TextButton(onClick = { log = true }, contentPadding = RouteActionPadding) { Text(stringResource(R.string.set_wg_tunnel_log)) }
    }
    if (log) {
        Dialog(onDismissRequest = { log = false }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            TunnelLogScreen(remote, vm.savedSettings.baseUrl) { log = false }
        }
    }
    val pending = NETWORK_FAILURES.any { vm.loginError == it.text } || (remote.unreachable && vm.loginError is UiText.Plain)
    if (pending || remote.unreachable) {
        RouteHelp(remote, centered = false) { if (pending) retry() }
    }
}

internal val RemoteAccess.hasTunnelLog get() = tunnel != null || log.entries.isNotEmpty()

internal val RemoteAccess.canOfferWiFiman get() = status != TunnelStatus.NoNetwork && hasNetwork

internal val RemoteAccess.unreachable get() = status == TunnelStatus.ExternalUnavailable || status == TunnelStatus.FrigateUnreachable ||
    status == TunnelStatus.OtherVpnInTheWay || status == TunnelStatus.NeedsPermission || status == TunnelStatus.NoNetwork ||
    status is TunnelStatus.Failed

@Composable
internal fun RouteHelp(remote: RemoteAccess, centered: Boolean, retryLogin: (() -> Unit)? = null) {
    if (remote.status != TunnelStatus.NotSetUp) {
        Text(
            statusText(remote.status).resolve(),
            if (centered) Modifier else Modifier.padding(horizontal = 4.dp),
            textAlign = if (centered) TextAlign.Center else TextAlign.Start,
        )
    }
    RouteConsent(remote)
    RouteActions(remote, if (centered) Alignment.CenterHorizontally else Alignment.Start, retryLogin)
}

@Composable
private fun RouteConsent(remote: RemoteAccess, compact: Boolean = false) {
    if (remote.status == TunnelStatus.NeedsPermission || remote.status == TunnelStatus.OtherVpnInTheWay) {
        ConsentAction(remote, compact = compact)
    }
}

private val RouteActionPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp)

@Composable
private fun RouteActions(
    remote: RemoteAccess,
    alignment: Alignment.Horizontal,
    retryLogin: (() -> Unit)? = null,
    compact: Boolean = false,
    onCheck: () -> Unit = {},
) {
    val context = LocalContext.current
    var unavailable by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    var returningFromVpn by rememberSaveable { mutableStateOf(false) }
    var checking by remember { mutableStateOf(false) }
    fun retryRoute() {
        if (checking) return
        checking = true
        onCheck()
        scope.launch {
            try {
                remote.check(reusePending = true).join()
                // Publishing a new route already schedules the pending camera/profile read.
                retryLogin?.invoke()
            } finally {
                checking = false
            }
        }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        remote.refreshNetworkState()
        if (returningFromVpn) {
            returningFromVpn = false
            retryRoute()
        }
    }
    var showWiFiman by remember(remote) { mutableStateOf(remote.canOfferWiFiman) }
    if (remote.status != TunnelStatus.Checking && remote.status != TunnelStatus.Connecting) {
        showWiFiman = remote.canOfferWiFiman
    }
    val centered = alignment == Alignment.CenterHorizontally
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp, alignment)) {
        RouteActionButton(
            label = stringResource(R.string.retry),
            enabled = !checking,
            centered = centered,
            compact = compact,
            onClick = ::retryRoute,
        )
        if (showWiFiman) {
            RouteActionButton(
                label = stringResource(R.string.wg_wifiman),
                centered = centered,
                compact = compact,
                onClick = {
                    try {
                        context.startActivity(wifiManIntent(context.packageManager::getLaunchIntentForPackage))
                        returningFromVpn = true
                    } catch (_: ActivityNotFoundException) {
                        unavailable = true
                    }
                },
            )
        }
    }
    if (unavailable) Text(stringResource(R.string.wg_no_store))
}

@Composable
private fun RouteActionButton(
    label: String,
    enabled: Boolean = true,
    centered: Boolean = false,
    compact: Boolean = false,
    onClick: () -> Unit,
) {
    val horizontal = when {
        centered -> 8.dp
        compact -> 0.dp
        else -> 4.dp
    }
    Box(
        Modifier
            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
            .clip(ButtonDefaults.textShape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = horizontal, vertical = 8.dp),
        contentAlignment = if (centered) Alignment.Center else Alignment.CenterStart,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelLarge,
            color = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
        )
    }
}

@Composable
internal fun TunnelIdlePreference(remote: RemoteAccess) {
    var choosing by rememberSaveable { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    TextButton(onClick = { choosing = true }, modifier = Modifier.padding(start = 44.dp, end = 4.dp)) {
        Text(stringResource(R.string.wg_idle) + ": " + pluralStringResource(R.plurals.wg_minutes, remote.idleMinutes, remote.idleMinutes))
    }
    if (choosing) {
        AlertDialog(
            onDismissRequest = { choosing = false },
            title = { Text(stringResource(R.string.wg_idle)) },
            text = {
                Column {
                    com.jtn.frigateviewer.tunnel.TUNNEL_IDLE_MINUTES.forEach { minutes ->
                        TextButton(onClick = {
                            choosing = false
                            scope.launch { remote.store.tunnelPreferences.setIdleMinutes(minutes) }
                        }) {
                            Text(pluralStringResource(R.plurals.wg_minutes, minutes, minutes))
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { choosing = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
internal fun RouteObservations(remote: RemoteAccess) {
    if (remote.stats?.lastHandshakeMs != null) Text(stringResource(R.string.wg_handshake))
    if (remote.observations.originAnswer != OriginAnswer.UNREACHED) Text(stringResource(R.string.wg_reached))
    if (remote.observations.originAnswer == OriginAnswer.SIGN_IN) Text(stringResource(R.string.wg_sign_in))
    if (remote.observations.signInRequired) Text(stringResource(R.string.wg_session_login))
    if (remote.observations.pictureLoaded) Text(stringResource(R.string.wg_picture))
}
