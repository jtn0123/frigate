package com.jtn.frigateviewer.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.tunnel.OriginAnswer
import com.jtn.frigateviewer.tunnel.RemoteAccess
import com.jtn.frigateviewer.tunnel.TunnelStatus
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

internal const val WIFIMAN = "com.ubnt.usurvey"

internal fun wifiManIntent(launch: (String) -> Intent?): Intent =
    launch(WIFIMAN) ?: Intent(Intent.ACTION_VIEW, "https://play.google.com/store/apps/details?id=$WIFIMAN".toUri())

private val NETWORK_FAILURES = setOf(Failure.Offline, Failure.Timeout, Failure.ServerNotFound)

@Composable
internal fun showCameraRemoteHelp(vm: AppViewModel): Boolean {
    val remote = vm.remoteAccess ?: return false
    val generation = remote.routeGeneration
    val cameras = (vm.cameras as? Remote.Ready)?.value
    LaunchedEffect(generation, cameras, remote.routeReady) {
        if (cameras != null && remote.routeReady) {
            val previous = cameras.associate { it.name to vm.snapshots[it.name].frame }
            snapshotFlow {
                cameras.any {
                    val frame = vm.snapshots[it.name].frame
                    frame != null && frame !== previous[it.name]
                }
            }
                .first { it }
            remote.observations.picture(generation)
        }
    }
    val failure = (vm.cameras as? Remote.Failed)?.takeIf {
        it.failure in NETWORK_FAILURES || remote.unreachable
    }
    val routeBlocked = remote.unreachable && (vm.cameras == Remote.Loading || vm.cameraStatus.cachedAt != null)
    if (failure == null && !routeBlocked) return false
    if (failure != null) Text(failure.text.resolve())
    RouteHelp(remote, cameras = true, vm::refreshCameras)
    return cameras == null
}

@Composable
internal fun LoginRemoteHelp(vm: AppViewModel, retry: () -> Unit) {
    val remote = vm.remoteAccess ?: return
    var log by rememberSaveable { mutableStateOf(false) }
    TextButton(onClick = { log = true }) { Text(stringResource(R.string.set_wg_tunnel_log)) }
    if (log) {
        Dialog(onDismissRequest = { log = false }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            TunnelLogScreen(remote, vm.savedSettings.baseUrl) { log = false }
        }
    }
    val pending = NETWORK_FAILURES.any { vm.loginError == it.text } || (remote.unreachable && vm.loginError is UiText.Plain)
    if (pending || remote.unreachable) {
        RouteHelp(remote, cameras = false) { if (pending) retry() }
    }
}

private val RemoteAccess.unreachable get() = status == TunnelStatus.ExternalUnavailable || status == TunnelStatus.FrigateUnreachable ||
    status == TunnelStatus.OtherVpnInTheWay || status == TunnelStatus.NeedsPermission || status == TunnelStatus.NoNetwork ||
    status is TunnelStatus.Failed

@Composable
internal fun RouteHelp(remote: RemoteAccess, cameras: Boolean, retry: () -> Unit) {
    val context = LocalContext.current
    var unavailable by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    var departedGeneration by rememberSaveable { mutableStateOf<Int?>(null) }
    var checking by remember { mutableStateOf(false) }
    fun retryRoute(previous: Int) {
        if (checking) return
        checking = true
        scope.launch {
            try {
                remote.check().join()
                // Publishing a new route already schedules the pending camera/profile read.
                if (!cameras || previous == remote.readyGeneration) retry()
            } finally {
                checking = false
            }
        }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        departedGeneration?.let { previous ->
            departedGeneration = null
            retryRoute(previous)
        }
    }
    Text(statusText(remote.status).resolve())
    if (remote.status == TunnelStatus.NeedsPermission || remote.status == TunnelStatus.OtherVpnInTheWay) {
        ConsentAction(remote)
    }
    TextButton(onClick = { retryRoute(remote.readyGeneration) }, enabled = !checking) { Text(stringResource(R.string.retry)) }
    TextButton(onClick = {
        try {
            context.startActivity(wifiManIntent(context.packageManager::getLaunchIntentForPackage))
            departedGeneration = remote.readyGeneration
        } catch (_: ActivityNotFoundException) {
            unavailable = true
        }
    }) { Text(stringResource(R.string.wg_wifiman)) }
    if (unavailable) Text(stringResource(R.string.wg_no_store))
}

@Composable
internal fun TunnelIdlePreference(remote: RemoteAccess) {
    var choosing by rememberSaveable { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    TextButton(onClick = { choosing = true }) {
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
