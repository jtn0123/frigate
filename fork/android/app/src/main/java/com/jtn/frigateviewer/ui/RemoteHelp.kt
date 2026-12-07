package com.jtn.frigateviewer.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

internal const val WIFIMAN = "com.ubnt.usurvey"

internal fun wifiManIntent(launch: (String) -> Intent?): Intent =
    launch(WIFIMAN) ?: Intent(Intent.ACTION_VIEW, "https://play.google.com/store/apps/details?id=$WIFIMAN".toUri())

private val NETWORK_FAILURES = setOf(Failure.Offline, Failure.Timeout, Failure.ServerNotFound)

internal val AppViewModel.isUnconfirmedCameraTimeout: Boolean
    get() = cameraStatus.isUnconfirmedTimeout(feed)

internal val AppViewModel.isUnconfirmedReviewTimeout: Boolean
    get() = reviewStore.fetches.status.isUnconfirmedTimeout(feed)

internal val AppViewModel.hasUnreachableCameraLoad: Boolean
    get() = (cameraStatus.lastFailure?.isUnreachable == true && !isUnconfirmedCameraTimeout) ||
        (cameras as? Remote.Failed)?.failure?.isUnreachable == true

internal val AppViewModel.hasUnreachableReviewLoad: Boolean
    get() = (reviewStore.fetches.status.lastFailure?.isUnreachable == true && !isUnconfirmedReviewTimeout) ||
        (reviews as? Remote.Failed)?.failure?.isUnreachable == true

internal val AppViewModel.hasUnreachableGridLoad: Boolean
    get() = hasUnreachableCameraLoad || hasUnreachableReviewLoad

private val Failure?.isTransportUnreachable: Boolean
    get() = this != null && isUnreachable && this !is Failure.Http

internal val AppViewModel.hasTransportUnreachableOnCurrentNetwork: Boolean
    get() {
        val networkGen = remoteAccess?.networkGeneration ?: 0
        val cameraTransport = !isUnconfirmedCameraTimeout &&
            cameraStatus.failedResult.isTransportUnreachable &&
            cameraStatus.failureNetworkGeneration == networkGen
        val reviewTransport = !isUnconfirmedReviewTimeout &&
            reviewStore.fetches.status.failedResult.isTransportUnreachable &&
            reviewStore.fetches.status.failureNetworkGeneration == networkGen
        return cameraTransport || reviewTransport
    }

internal val AppViewModel.cameraNoticeHandledByRemoteHelp: Boolean
    get() = cameraStatus.cachedAt != null ||
        cameras is Remote.Failed ||
        remoteAccess?.unreachable == true ||
        hasUnreachableReviewLoad ||
        isUnconfirmedReviewTimeout

@Composable
internal fun showCameraRemoteHelp(vm: AppViewModel, onRetry: () -> Unit = vm::refreshCameras): Boolean {
    val remote = vm.remoteAccess
    val cameras = (vm.cameras as? Remote.Ready)?.value
    val loadUnreachable = vm.hasUnreachableGridLoad
    if (remote != null) ObserveCameraPictures(vm, remote, cameras, loadUnreachable)
    val failure = (vm.cameras as? Remote.Failed)?.takeIf {
        it.failure.isUnreachable || remote?.unreachable == true
    }
    val cachedAt = vm.cameraStatus.cachedAt
    val restored = cachedAt != null && vm.startup.confirmed == null
    val routeBlocked = remote?.unreachable == true && (vm.cameras == Remote.Loading || restored)
    val allowWiFiman = remote != null && (remote.unreachable || vm.hasTransportUnreachableOnCurrentNetwork)
    val retryAfterRoute: (Boolean, Boolean) -> Unit = { published, becameReady ->
        if (!published) vm.refreshCameras()
        vm.refreshReviews()
        if (!becameReady) vm.snapshots.reloadAll()
    }
    if (remote != null && (failure != null || routeBlocked)) {
        val showOnlyRoute = cameras == null && failure?.failure != Failure.CertificateRejected
        val showsCantReach = (showOnlyRoute && failure?.failure?.isUnreachable == true) || (cachedAt != null && remote.unreachable)
        Column(
            (if (showOnlyRoute) Modifier.fillMaxSize() else Modifier.fillMaxWidth()).padding(horizontal = 20.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
        ) {
            if (showOnlyRoute && failure != null) {
                val text = if (failure.failure.isUnreachable) stringResource(R.string.status_cant_reach) else failure.text.resolve()
                Text(text, textAlign = TextAlign.Center)
            }
            if (cachedAt != null) {
                Text(
                    cachedStatusText(
                        updatedAt = cachedAt,
                        unreachable = remote.unreachable || vm.hasUnreachableCameraLoad,
                        failed = vm.cameraStatus.lastFailure != null,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = Palette.TextSecondary,
                    textAlign = TextAlign.Center,
                )
            }
            RouteHelp(
                remote,
                centered = true,
                shortUnreachable = showsCantReach,
                allowWiFiman = allowWiFiman,
                onRouteResult = retryAfterRoute,
            )
        }
        return showOnlyRoute
    }
    val reviewUnreachable = vm.hasUnreachableReviewLoad
    if (cachedAt != null) {
        val unreachable = remote?.unreachable == true || vm.hasUnreachableGridLoad
        val unconfirmedTimeout = vm.isUnconfirmedCameraTimeout && !unreachable
        val refreshingClean = vm.cameraStatus.lastFailure == null && (vm.cameraStatus.refreshing || vm.startup.reading)
        if (unconfirmedTimeout) {
            if (restored) {
                Text(
                    cachedStatusText(updatedAt = cachedAt, unreachable = false, failed = false),
                    Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = Palette.TextSecondary,
                )
            }
        } else if (!unreachable && refreshingClean) {
            Text(
                cachedStatusText(updatedAt = cachedAt, unreachable = false, failed = false),
                Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                style = MaterialTheme.typography.bodySmall,
                color = Palette.TextSecondary,
            )
        } else {
            val text = cachedStatusText(
                updatedAt = cachedAt,
                unreachable = unreachable,
                failed = vm.cameraStatus.lastFailure != null || reviewUnreachable,
            )
            CompactCameraNotice(
                text = text,
                unreachable = unreachable,
                remote = remote,
                allowWiFiman = allowWiFiman,
                onRetry = onRetry,
                onCheck = vm.cameraStatus::begin,
                onRouteResult = retryAfterRoute,
            )
        }
    } else if (cameras != null && (remote?.unreachable == true || reviewUnreachable)) {
        val reviewCachedAt = vm.reviewStore.cachedAt
        val text = if (reviewCachedAt != null) {
            cachedStatusText(updatedAt = reviewCachedAt, unreachable = true, failed = true)
        } else {
            stringResource(R.string.status_cant_reach)
        }
        CompactCameraNotice(
            text = text,
            unreachable = true,
            remote = remote,
            allowWiFiman = allowWiFiman,
            onRetry = onRetry,
            onCheck = vm.cameraStatus::begin,
            onRouteResult = retryAfterRoute,
        )
    }
    return false
}

private val TunnelStatus.compactHelp: UiText?
    get() = when (this) {
        TunnelStatus.ExternalUnavailable -> uiText(R.string.wg_external_check_vpn)
        TunnelStatus.FrigateUnreachable -> uiText(R.string.wg_peer_only_short)
        TunnelStatus.StoppedOutside, is TunnelStatus.Failed -> statusText(this)
        else -> null
    }

@Composable
private fun CompactCameraNotice(
    text: String,
    unreachable: Boolean,
    remote: RemoteAccess?,
    allowWiFiman: Boolean,
    onRetry: () -> Unit,
    onCheck: () -> Unit,
    onRouteResult: (published: Boolean, becameReady: Boolean) -> Unit,
) {
    if (remote == null || !unreachable) {
        RetryLine(text, Modifier.padding(horizontal = 16.dp), onRetry = onRetry)
        return
    }
    val showWiFiman = allowWiFiman && remote.canOfferWiFiman
    val hasConsent = remote.status == TunnelStatus.NeedsPermission || remote.status == TunnelStatus.OtherVpnInTheWay
    val helpLine = remote.status.compactHelp ?: uiText(R.string.wg_external_check_vpn).takeIf { showWiFiman && !hasConsent }
    if (helpLine == null && !hasConsent && !showWiFiman) {
        // Matches RetryLine so airplane-mode and server-down notices share one layout.
        val scope = rememberCoroutineScope()
        var checking by remember { mutableStateOf(false) }
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.CloudOff, contentDescription = null, tint = Palette.Alert, modifier = Modifier.size(18.dp))
            Text(
                text,
                style = MaterialTheme.typography.bodySmall,
                color = Palette.TextSecondary,
                modifier = Modifier.weight(1f).padding(start = 8.dp),
            )
            TextButton(
                enabled = !checking,
                onClick = {
                    if (checking) return@TextButton
                    checking = true
                    onCheck()
                    scope.launch {
                        try {
                            val beforeDecision = remote.routeDecision.value
                            val beforeReady = remote.readyGeneration
                            remote.check(reusePending = true).join()
                            onRouteResult(remote.routeDecision.value != beforeDecision, remote.readyGeneration != beforeReady)
                        } finally {
                            checking = false
                        }
                    }
                },
            ) {
                Text(stringResource(R.string.retry))
            }
        }
        return
    }
    Row(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Icon(
            Icons.Outlined.CloudOff,
            contentDescription = null,
            tint = Palette.Alert,
            modifier = Modifier.padding(top = 1.dp).size(18.dp),
        )
        Column(Modifier.weight(1f).padding(start = 8.dp)) {
            Text(text, style = MaterialTheme.typography.bodySmall, color = Palette.TextSecondary)
            helpLine?.let {
                Text(
                    it.resolve(),
                    style = MaterialTheme.typography.bodySmall,
                    color = Palette.TextSecondary,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
            RouteConsent(remote, compact = true)
            RouteActions(
                remote,
                Alignment.Start,
                compact = true,
                allowWiFiman = allowWiFiman,
                onCheck = onCheck,
                onRouteResult = onRouteResult,
            )
        }
    }
}

@Composable
private fun ObserveCameraPictures(vm: AppViewModel, remote: RemoteAccess, cameras: List<Camera>?, loadUnreachable: Boolean) {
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
    var hadUnreachableLoad by remember(remote) { mutableStateOf(false) }
    LaunchedEffect(remote, loadUnreachable, remote.networkGeneration) {
        vm.syncObservedOutage(remote)
    }
    LaunchedEffect(remote, loadUnreachable) {
        if (loadUnreachable) {
            hadUnreachableLoad = true
            remote.outage.reportUnreachable()
        } else {
            remote.outage.clear()
            if (hadUnreachableLoad) {
                hadUnreachableLoad = false
                remote.outage.reportReachable()
            }
        }
    }
}

internal val AppViewModel.hasLoginRemoteHelp: Boolean
    get() {
        val remote = remoteAccess ?: return false
        val pending = NETWORK_FAILURES.any { loginError == it.text } || (remote.unreachable && loginError is UiText.Plain)
        return remote.hasTunnelLog || pending || remote.unreachable
    }

@Composable
internal fun LoginRemoteHelp(vm: AppViewModel, retry: () -> Unit) {
    val remote = vm.remoteAccess ?: return
    var log by rememberSaveable { mutableStateOf(false) }
    val pending = NETWORK_FAILURES.any { vm.loginError == it.text } || (remote.unreachable && vm.loginError is UiText.Plain)
    if (pending || remote.unreachable) {
        RouteHelp(remote, centered = false, shortUnreachable = pending, showRetry = false) { if (pending) retry() }
    }
    if (remote.hasTunnelLog) {
        TextButton(onClick = { log = true }, contentPadding = RouteActionPadding) { Text(stringResource(R.string.set_wg_tunnel_log)) }
    }
    if (log) {
        Dialog(onDismissRequest = { log = false }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            TunnelLogScreen(remote, vm.savedSettings.baseUrl) { log = false }
        }
    }
}

internal val RemoteAccess.hasTunnelLog get() = tunnel != null || log.entries.isNotEmpty()

internal val RemoteAccess.canOfferWiFiman
    get() = status != TunnelStatus.NoNetwork && status != TunnelStatus.Connected && hasNetwork

internal val RemoteAccess.unreachable get() = status == TunnelStatus.ExternalUnavailable || status == TunnelStatus.FrigateUnreachable ||
    status == TunnelStatus.OtherVpnInTheWay || status == TunnelStatus.NeedsPermission || status == TunnelStatus.NoNetwork ||
    status is TunnelStatus.Failed

@Composable
internal fun RouteHelp(
    remote: RemoteAccess,
    centered: Boolean,
    shortUnreachable: Boolean = false,
    allowWiFiman: Boolean = true,
    showRetry: Boolean = true,
    onRouteResult: ((published: Boolean, becameReady: Boolean) -> Unit)? = null,
    retryLogin: (() -> Unit)? = null,
) {
    val status = when {
        shortUnreachable && remote.status == TunnelStatus.ExternalUnavailable -> uiText(R.string.wg_external_check_vpn)
        shortUnreachable && remote.status == TunnelStatus.FrigateUnreachable -> uiText(R.string.wg_peer_only_short)
        shortUnreachable && (
            remote.status == TunnelStatus.NotSetUp ||
                remote.status == TunnelStatus.Off ||
                remote.status == TunnelStatus.Home ||
                remote.status == TunnelStatus.OtherVpn
            ) ->
            uiText(R.string.wg_external_check_vpn).takeIf { allowWiFiman && remote.canOfferWiFiman }
        remote.status != TunnelStatus.NotSetUp -> statusText(remote.status)
        else -> null
    }
    status?.let {
        Text(
            it.resolve(),
            if (centered) Modifier else Modifier.padding(horizontal = 4.dp),
            textAlign = if (centered) TextAlign.Center else TextAlign.Start,
        )
    }
    RouteConsent(remote)
    RouteActions(
        remote,
        if (centered) Alignment.CenterHorizontally else Alignment.Start,
        retryLogin,
        allowWiFiman = allowWiFiman,
        showRetry = showRetry,
        onRouteResult = onRouteResult,
    )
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
    allowWiFiman: Boolean = true,
    showRetry: Boolean = true,
    onCheck: () -> Unit = {},
    onRouteResult: ((published: Boolean, becameReady: Boolean) -> Unit)? = null,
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
                val beforeDecision = remote.routeDecision.value
                val beforeReady = remote.readyGeneration
                remote.check(reusePending = true).join()
                val published = remote.routeDecision.value != beforeDecision
                val becameReady = remote.readyGeneration != beforeReady
                // A newly published route already starts camera (and, when newly ready, picture) reloads in AppViewModel.
                onRouteResult?.invoke(published, becameReady)
                retryLogin?.invoke()
            } finally {
                checking = false
            }
        }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        if (returningFromVpn) {
            returningFromVpn = false
            retryRoute()
        }
    }
    val centered = alignment == Alignment.CenterHorizontally
    val offerWiFiman = allowWiFiman && remote.canOfferWiFiman
    if (showRetry || offerWiFiman) {
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp, alignment)) {
            if (showRetry) {
                RouteActionButton(
                    label = stringResource(R.string.retry),
                    enabled = !checking,
                    centered = centered,
                    compact = compact,
                    onClick = ::retryRoute,
                )
            }
            if (offerWiFiman) {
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
