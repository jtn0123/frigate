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
import com.jtn.frigateviewer.data.Session

internal class NetworkConsent {
    private val asked = mutableSetOf<String>()
    var pending by mutableStateOf<String?>(null)
        private set

    fun ask(key: String) {
        if (asked.add(key)) pending = key
    }

    fun dismiss() {
        pending = null
    }

    fun reset() {
        asked.clear()
        dismiss()
    }
}

@Composable
internal fun NetworkConsentDialog(vm: AppViewModel) {
    val consent = vm.networkConsent
    val key = consent.pending ?: return
    AlertDialog(
        onDismissRequest = consent::dismiss,
        title = { Text(stringResource(R.string.http_network_title)) },
        text = { Text(stringResource(R.string.http_network_detail)) },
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
internal fun UnencryptedConnection(session: Session) {
    if (!session.api.base.isHttps) {
        Group(null) {
            Info(Icons.Outlined.Info, stringResource(R.string.http_connection), stringResource(R.string.http_connection_detail))
        }
    }
}
