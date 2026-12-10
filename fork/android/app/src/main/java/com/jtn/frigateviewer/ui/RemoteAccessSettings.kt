package com.jtn.frigateviewer.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.net.VpnService
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ReceiptLong
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.PlayCircleOutline
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.SwapHoriz
import androidx.compose.material.icons.outlined.VpnKey
import androidx.compose.material.icons.outlined.VpnLock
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
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.withStarted
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.StorageFailure
import com.jtn.frigateviewer.tunnel.ObservedOutage
import com.jtn.frigateviewer.tunnel.RemoteAccess
import com.jtn.frigateviewer.tunnel.TUNNEL_FILE_MAX_BYTES
import com.jtn.frigateviewer.tunnel.TunnelStatus
import com.jtn.frigateviewer.tunnel.consentResult
import com.jtn.frigateviewer.tunnel.describeHost
import com.jtn.frigateviewer.tunnel.import
import com.jtn.frigateviewer.tunnel.remove
import com.jtn.frigateviewer.tunnel.setEnabled
import com.jtn.frigateviewer.tunnel.tunnelEndpoint
import com.jtn.frigateviewer.tunnel.tunnelServer
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The WireGuard tunnel for watching away from home: importing the file the
 * VPN server exports, turning it on or off, and how it stands.
 */
@Composable
fun RemoteAccessSettings(remote: RemoteAccess, onShowLog: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var problem by rememberSaveable { mutableStateOf<String?>(null) }
    var managing by rememberSaveable { mutableStateOf(false) }
    var confirmRemove by rememberSaveable { mutableStateOf(false) }

    val locked = LocalLocked.current
    val latestLocked by rememberUpdatedState(locked)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val saveFailed = stringResource(R.string.set_wg_save_failed)
    val importLocked = stringResource(R.string.set_wg_import_locked)
    var pendingImport by remember { mutableStateOf<Uri?>(null) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        if (latestLocked) {
            problem = importLocked
            return@rememberLauncherForActivityResult
        }
        pendingImport = uri
    }
    LaunchedEffect(pendingImport, locked) {
        val uri = pendingImport ?: return@LaunchedEffect
        if (locked) {
            pendingImport = null
            problem = importLocked
            return@LaunchedEffect
        }
        // Wait for STARTED so a result delivered before onStart() is dropped if the app locks on return.
        // LocalLocked also covers the inner auth/session LockGate when the viewer is temporarily blocked.
        lifecycle.withStarted {}
        problem = when (val file = readTunnelFile(context, uri)) {
            is PickedFile.Read -> try {
                remote.import(file.name, file.text)
            } catch (_: StorageFailure) {
                saveFailed
            }
            is PickedFile.Unreadable -> file.problem
        }
        pendingImport = null
    }
    // WireGuard files have no registered type, so any file can be picked; the contents are checked.
    val chooseFile = { pick.launch(arrayOf("*/*")) }

    Toggle(
        stringResource(R.string.wg_external),
        stringResource(R.string.wg_external_detail),
        checked = remote.externalVpn,
        onChange = { scope.launch { remote.store.tunnelPreferences.setExternalVpn(it) } },
        icon = Icons.Outlined.VpnLock,
    )
    val tunnel = remote.tunnel
    if (remote.externalVpn) {
        Text(
            remote.externalVpnStatus.resolve(),
            modifier = Modifier.padding(start = 56.dp, end = 16.dp, top = 4.dp, bottom = 4.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = Palette.TextSecondary,
        )
        if (remote.canRetryExternalVpn) {
            TextButton(onClick = { remote.check() }, modifier = Modifier.padding(start = 44.dp, end = 4.dp)) {
                Text(stringResource(R.string.retry))
            }
        }
        if (tunnel != null) ConsentAction(remote, offerManualStart = true)
    } else if (tunnel == null) {
        remote.unmanagedOutageStatus?.let { status ->
            Text(
                status.resolve(),
                modifier = Modifier.padding(start = 56.dp, end = 16.dp, top = 4.dp, bottom = 4.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = Palette.TextSecondary,
            )
        }
        Info(
            Icons.Outlined.VpnKey,
            stringResource(R.string.set_wg_set_up),
            stringResource(R.string.set_wg_set_up_detail),
            onClick = chooseFile,
            actionLabel = stringResource(R.string.set_wg_choose_file),
        )
    } else {
        Toggle(
            title = stringResource(R.string.set_wg_use_away),
            description = remote.displayStatus.resolve(),
            checked = tunnel.enabled,
            onChange = remote::setEnabled,
            icon = Icons.Outlined.VpnKey,
        )
        TunnelIdlePreference(remote)
        ConsentAction(remote, offerManualStart = true)
        (remote.status as? TunnelStatus.Failed)?.takeIf { it.noAnswer }?.let { NoAnswerChecks(tunnel.config) }
        // The server it dials, so a wrong address in the file can be spotted here.
        val endpoint = remember(tunnel.config) { tunnelEndpoint(tunnel.config) }
        val name = tunnel.name.ifEmpty { stringResource(R.string.set_wg_imported) }
        Info(
            Icons.Outlined.Description,
            stringResource(R.string.set_wg_tunnel_file),
            endpoint?.let { stringResource(R.string.set_wg_file_and_server, name, stringResource(R.string.set_wg_server, it)) } ?: name,
            onClick = { managing = true },
            actionLabel = stringResource(R.string.set_wg_replace_or_remove),
        )
    }
    if (remote.hasTunnelLog) {
        Info(
            Icons.AutoMirrored.Outlined.ReceiptLong,
            stringResource(R.string.set_wg_tunnel_log),
            stringResource(R.string.set_wg_tunnel_log_detail),
            onClick = onShowLog,
        )
    }
    problem?.let { ImportProblem(it) }

    if (managing) {
        LockAwareAlertDialog(
            onDismissRequest = { managing = false },
            title = { Text(stringResource(R.string.set_wg_tunnel_file)) },
            text = { Text(stringResource(R.string.set_wg_manage_detail)) },
            confirmButton = {
                TextButton(onClick = {
                    managing = false
                    chooseFile()
                }) { Text(stringResource(R.string.set_wg_replace)) }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = { managing = false }) { Text(stringResource(R.string.cancel)) }
                    TextButton(onClick = {
                        managing = false
                        confirmRemove = true
                    }) { Text(stringResource(R.string.set_wg_remove), color = Palette.Alert) }
                }
            },
        )
    }

    if (confirmRemove) {
        LockAwareAlertDialog(
            onDismissRequest = { confirmRemove = false },
            title = { Text(stringResource(R.string.set_wg_remove_confirm)) },
            text = { Text(stringResource(R.string.set_wg_remove_detail)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmRemove = false
                    problem = null
                    remote.remove()
                }) { Text(stringResource(R.string.set_wg_remove), color = Palette.Alert) }
            },
            dismissButton = { TextButton(onClick = { confirmRemove = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
internal fun ConsentAction(remote: RemoteAccess, offerManualStart: Boolean = false, compact: Boolean = false) {
    val context = LocalContext.current
    val locked = LocalLocked.current
    val latestLocked by rememberUpdatedState(locked)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val consentLocked = stringResource(R.string.set_wg_consent_locked)
    var consentUnavailable by rememberSaveable { mutableStateOf(false) }
    var consentProblem by rememberSaveable { mutableStateOf<String?>(null) }
    var takeoverRequested by rememberSaveable { mutableStateOf(false) }
    var forceRequested by rememberSaveable { mutableStateOf(false) }
    var pendingConsent by remember { mutableStateOf<PendingVpnConsent?>(null) }
    val allow = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val takeover = takeoverRequested
        val force = forceRequested
        takeoverRequested = false
        forceRequested = false
        if (latestLocked) {
            consentProblem = consentLocked
            return@rememberLauncherForActivityResult
        }
        pendingConsent = PendingVpnConsent(
            granted = result.resultCode == Activity.RESULT_OK,
            takeover = takeover,
            force = force,
        )
    }
    LaunchedEffect(pendingConsent, locked) {
        val pending = pendingConsent ?: return@LaunchedEffect
        if (locked) {
            pendingConsent = null
            consentProblem = consentLocked
            return@LaunchedEffect
        }
        // Wait for STARTED so a result delivered before onStart() is dropped if the app locks on return.
        // LocalLocked also covers the inner auth/session LockGate when the viewer is temporarily blocked.
        lifecycle.withStarted {}
        consentProblem = null
        consentUnavailable = !pending.granted
        remote.consentResult(pending.granted, pending.takeover, pending.force)
        pendingConsent = null
    }

    val tunnelActive = remote.status == TunnelStatus.Connecting || remote.status == TunnelStatus.Connected
    LaunchedEffect(tunnelActive, consentProblem) {
        if (tunnelActive && consentProblem != null) {
            consentProblem = null
        }
    }

    fun askForPermission(takeOver: Boolean = false, force: Boolean = false) {
        consentProblem = null
        if (remote.otherVpnOn && !takeOver) {
            remote.check()
            return
        }
        try {
            val request = VpnService.prepare(context)
            takeoverRequested = takeOver
            forceRequested = force
            if (request != null) allow.launch(request) else remote.consentResult(true, takeOver, force)
        } catch (_: ActivityNotFoundException) {
            consentUnavailable = true
            remote.consentResult(false)
        } catch (_: SecurityException) {
            consentUnavailable = true
            remote.consentResult(false)
        }
    }

    val takeover = remote.status == TunnelStatus.OtherVpnInTheWay
    if (takeover || remote.status == TunnelStatus.NeedsPermission) {
        val label = stringResource(if (takeover) R.string.set_wg_use_app_tunnel else R.string.set_wg_allow_vpn)
        val detail = stringResource(if (takeover) R.string.set_wg_use_app_tunnel_detail else R.string.set_wg_allow_vpn_detail)
        if (compact) {
            TextButton(
                onClick = { askForPermission(takeOver = takeover) },
                shape = RectangleShape,
                contentPadding = PaddingValues(vertical = 8.dp),
            ) {
                Column(Modifier.fillMaxWidth()) {
                    Text(label)
                    Text(detail, style = MaterialTheme.typography.bodySmall, color = Palette.TextSecondary)
                }
            }
        } else {
            Info(
                if (takeover) Icons.Outlined.SwapHoriz else Icons.Outlined.Shield,
                label,
                detail,
                onClick = { askForPermission(takeOver = takeover) },
                actionLabel = label,
            )
        }
    }
    val otherBlocksPermission = remote.status == TunnelStatus.NeedsPermission && remote.otherVpnActive
    if (consentUnavailable || remote.status == TunnelStatus.OtherVpnInTheWay || otherBlocksPermission) {
        TextButton(
            onClick = { context.startActivity(Intent(android.provider.Settings.ACTION_VPN_SETTINGS)) },
            modifier = if (offerManualStart) Modifier.padding(start = 44.dp, end = 4.dp) else Modifier,
            contentPadding = if (compact) PaddingValues(vertical = 8.dp) else ButtonDefaults.TextButtonContentPadding,
        ) {
            Text(stringResource(R.string.wg_android_settings))
        }
    }
    if (offerManualStart && remote.canStartManually) {
        val otherVpnActive = remote.otherVpnActive
        Info(
            Icons.Outlined.PlayCircleOutline,
            stringResource(R.string.wg_start_anyway),
            stringResource(if (otherVpnActive) R.string.wg_start_anyway_detail_other_vpn else R.string.wg_start_anyway_detail),
            onClick = { askForPermission(takeOver = remote.otherVpnOn, force = true) },
            actionLabel = stringResource(R.string.wg_start_anyway),
        )
    }
    if (!tunnelActive) consentProblem?.let { ImportProblem(it) }
}

/** Why the picked file was not used. */
@Composable
internal fun ImportProblem(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = Palette.Alert,
        // Said by TalkBack when it appears, since the file picker has just closed and focus is elsewhere.
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
    )
}

/**
 * What to check when the tunnel runs but the VPN server never answers: the
 * causes are on the gateway or the way to it, so the phone cannot see them.
 */
@Composable
private fun NoAnswerChecks(config: String) {
    val server = remember(config) { tunnelServer(config) }
    Column(Modifier.padding(start = 56.dp, end = 16.dp, bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        var expanded by rememberSaveable { mutableStateOf(false) }
        TextButton(onClick = { expanded = !expanded }, contentPadding = PaddingValues(vertical = 8.dp)) {
            Text(stringResource(R.string.set_check_title))
            Icon(
                if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                stringResource(if (expanded) R.string.rev_expanded else R.string.rev_collapsed),
            )
        }
        if (expanded) {
            noAnswerChecks(server).filterNot { it == uiText(R.string.set_check_title) }.forEach {
                Text(it.resolve(), style = MaterialTheme.typography.bodySmall, color = Palette.TextSecondary)
            }
        }
    }
}

/** The checks, worded for the file's server [server] (host and port). */
internal fun noAnswerChecks(server: Pair<String, Int>?): List<UiText> {
    val (host, port) = server ?: return listOf(uiText(R.string.set_check_no_server))
    val kind = describeHost(host)
    val unreachable = kind.contains("private") || kind.contains("carrier-grade")
    return listOf(
        uiText(R.string.set_check_title),
        uiText(R.string.set_check_client),
        uiText(R.string.set_check_server_on),
        uiText(if (unreachable) R.string.set_check_server_unreachable else R.string.set_check_server_kind, kind),
        uiText(R.string.set_check_udp, port),
        uiText(R.string.set_check_official_app),
    )
}

internal val RemoteAccess.observedOutageStatus: UiText?
    get() = when {
        observedOutage == ObservedOutage.NONE -> null
        !hasNetwork -> uiText(R.string.set_status_no_network)
        (externalVpn || !managesRoute) && observedOutageOnCurrentNetwork -> uiText(R.string.wg_external_unavailable)
        else -> uiText(R.string.status_cant_reach)
    }

internal val RemoteAccess.unmanagedOutageStatus: UiText?
    get() = if (managesRoute) null else observedOutageStatus

internal val RemoteAccess.canRetryExternalVpn: Boolean
    get() = externalVpn && hasNetwork && when (status) {
        TunnelStatus.ExternalUnavailable, TunnelStatus.FrigateUnreachable, is TunnelStatus.Failed -> true
        TunnelStatus.Home, TunnelStatus.OtherVpn -> observedOutage != ObservedOutage.NONE
        else -> false
    }

internal val RemoteAccess.externalVpnStatus: UiText
    get() = when (status) {
        TunnelStatus.Home -> observedOutageStatus ?: uiText(R.string.wg_external_reachable)
        TunnelStatus.OtherVpn -> observedOutageStatus ?: uiText(R.string.wg_external_reachable_vpn)
        TunnelStatus.Checking -> observedOutageStatus ?: uiText(R.string.wg_external_checking)
        TunnelStatus.Connected -> when {
            observedOutage == ObservedOutage.NONE -> statusText(status)
            !hasNetwork -> uiText(R.string.set_status_no_network)
            else -> uiText(R.string.status_cant_reach)
        }
        else -> statusText(status)
    }

internal val RemoteAccess.displayStatus: UiText
    get() = if (externalVpn) {
        externalVpnStatus
    } else {
        when (status) {
            is TunnelStatus.ServerRoute -> observedOutageStatus ?: statusText(status)
            else -> statusText(status)
        }
    }

internal fun statusText(status: TunnelStatus): UiText = when (status) {
    is TunnelStatus.Idle -> status.label
    TunnelStatus.NeedsPermission -> uiText(R.string.set_status_needs_permission)
    TunnelStatus.Checking -> uiText(R.string.set_status_checking)
    TunnelStatus.Home -> uiText(R.string.set_status_home)
    TunnelStatus.OtherVpn -> uiText(R.string.set_status_other_vpn)
    TunnelStatus.OtherVpnInTheWay -> uiText(R.string.set_status_other_vpn_in_the_way)
    TunnelStatus.StoppedOutside -> uiText(R.string.set_status_stopped_outside)
    TunnelStatus.ExternalUnavailable -> uiText(R.string.wg_external_unavailable)
    TunnelStatus.FrigateUnreachable -> uiText(R.string.wg_peer_only)
    TunnelStatus.NoNetwork -> uiText(R.string.set_status_no_network)
    TunnelStatus.Connecting -> uiText(R.string.set_status_connecting)
    TunnelStatus.Connected -> uiText(R.string.set_status_connected)
    is TunnelStatus.Failed -> status.description()
}

private val TunnelStatus.Idle.label: UiText
    get() = when (this) {
        TunnelStatus.NotSetUp, TunnelStatus.Off -> uiText(R.string.set_status_off)
        TunnelStatus.Inactive -> uiText(R.string.wg_inactive)
    }

private fun TunnelStatus.Failed.description() =
    if (noAnswer) uiText(R.string.wg_no_handshake) else uiText(R.string.set_status_failed, message)

/** A picked file, read, or why it could not be. */
internal sealed interface PickedFile {
    data class Read(val name: String, val text: String) : PickedFile

    data class Unreadable(val problem: String) : PickedFile
}

/** The picked file's name and text, or why it cannot be used: unreadable, or far too big to be a WireGuard file. */
internal suspend fun readTunnelFile(context: Context, uri: Uri): PickedFile = withContext(Dispatchers.IO) {
    val resolver = context.contentResolver
    try {
        val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }.orEmpty()
        val bytes = resolver.openInputStream(uri)?.use { it.readAtMost(TUNNEL_FILE_MAX_BYTES + 1) }
        when {
            bytes == null -> PickedFile.Unreadable(context.getString(R.string.set_wg_unreadable))
            bytes.size > TUNNEL_FILE_MAX_BYTES -> PickedFile.Unreadable(context.getString(R.string.set_wg_too_big))
            else -> PickedFile.Read(name, decodeTunnelFile(bytes))
        }
    } catch (_: IOException) {
        PickedFile.Unreadable(context.getString(R.string.set_wg_unreadable))
    } catch (_: SecurityException) {
        PickedFile.Unreadable(context.getString(R.string.set_wg_unreadable))
    }
}

/**
 * The file's text. Windows Notepad's "Unicode" saves UTF-16, which read as
 * UTF-8 would be unreadable, so its byte order mark picks the decoding.
 */
internal fun decodeTunnelFile(bytes: ByteArray): String = when {
    bytes.startsWith(0xFF, 0xFE) -> String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
    bytes.startsWith(0xFE, 0xFF) -> String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
    else -> bytes.decodeToString()
}

private fun ByteArray.startsWith(first: Int, second: Int) = size >= 2 && this[0] == first.toByte() && this[1] == second.toByte()

/** Up to [limit] bytes, so a huge file picked by mistake is not read whole. */
private fun InputStream.readAtMost(limit: Int): ByteArray {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(BUFFER_BYTES)
    while (out.size() < limit) {
        val read = read(buffer, 0, minOf(buffer.size, limit - out.size()))
        if (read < 0) break
        out.write(buffer, 0, read)
    }
    return out.toByteArray()
}

private data class PendingVpnConsent(
    val granted: Boolean,
    val takeover: Boolean,
    val force: Boolean,
)

private const val BUFFER_BYTES = 8 * 1024
