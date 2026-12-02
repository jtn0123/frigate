package com.jtn.frigateviewer.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.CleartextRoutes
import com.jtn.frigateviewer.data.HttpPath
import com.jtn.frigateviewer.data.NetworkKind
import com.jtn.frigateviewer.data.Session
import com.jtn.frigateviewer.tunnel.RouteDecision
import com.jtn.frigateviewer.tunnel.TunnelStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class NetworkConsent(
    private val scope: CoroutineScope,
    private val session: () -> Session?,
    private val route: () -> RouteDecision,
    private val routes: CleartextRoutes,
) {
    private var lookup: Job? = null

    fun refresh() {
        lookup?.cancel()
        val owner = session()
        val decision = route()
        if (owner?.cleartext == null || !decision.canPrompt) {
            update(null)
            return
        }
        lookup = scope.launch {
            val path = currentPath(owner)
            if (session() === owner && route() == decision) update(path)
        }
    }

    fun confirm(key: String, save: () -> Unit) {
        val owner = session() ?: return
        scope.launch {
            val path = currentPath(owner)
            if (route().canPrompt && session() === owner && path?.fingerprint == key) save() else refresh()
        }
    }

    private suspend fun currentPath(owner: Session) = withContext(Dispatchers.IO) {
        routes.current(owner.api.base.host)?.takeUnless { it.ownTunnel || it.fingerprint in owner.settings.trustedNetworks }
    }

    private val asked = mutableSetOf<String>()
    var pending by mutableStateOf<String?>(null)
        private set

    var current by mutableStateOf<String?>(null)
        private set
    var kind by mutableStateOf(NetworkKind.WIFI)
        private set

    fun update(path: HttpPath?) {
        current = path?.fingerprint
        if (path != null) kind = path.kind
        pending = current?.takeUnless(asked::contains)
    }

    fun reopen() {
        // Forget the earlier Cancel, or the next denied request's refresh would close the prompt again.
        current?.let(asked::remove)
        pending = current
    }

    fun dismiss() {
        pending?.let(asked::add)
        pending = null
    }

    fun failed(key: String) {
        asked.remove(key)
        if (current == key) reopen()
    }

    fun reset() {
        asked.clear()
        update(null)
    }
}

@Composable
internal fun NetworkConsentDialog(vm: AppViewModel) {
    val consent = vm.networkConsent
    val key = consent.pending ?: return
    AlertDialog(
        onDismissRequest = consent::dismiss,
        title = { Text(stringResource(R.string.http_network_title)) },
        text = { Text(stringResource(R.string.http_network_detail, stringResource(consent.kind.label))) },
        confirmButton = {
            TextButton(onClick = {
                consent.dismiss()
                vm.trustNetwork(key)
            }) { Text(stringResource(R.string.http_trust)) }
        },
        dismissButton = { TextButton(onClick = consent::dismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
internal fun UnencryptedConnection(vm: AppViewModel, session: Session) {
    if (!session.api.base.isHttps) {
        Group(null) {
            Info(Icons.Outlined.Info, stringResource(R.string.http_connection), stringResource(R.string.http_connection_detail))
            if (vm.networkConsent.current != null) {
                TextButton(onClick = vm.networkConsent::reopen) { Text(stringResource(R.string.http_trust)) }
            }
        }
    }
}

internal val NetworkKind.label
    get() = when (this) {
        NetworkKind.WIFI -> R.string.network_wifi
        NetworkKind.MOBILE -> R.string.network_mobile
        NetworkKind.ETHERNET -> R.string.network_ethernet
        NetworkKind.VPN -> R.string.network_vpn
    }

private val RouteDecision.canPrompt get() = status is TunnelStatus.ServerRoute || status == TunnelStatus.OtherVpnInTheWay
