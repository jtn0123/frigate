package com.jtn.frigateviewer.ui

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.isNewerRelease
import java.util.WeakHashMap
import okhttp3.OkHttpClient

internal const val TESTED_SERVER_SERIES = "0.18"

private val release = Regex("""v?(\d{1,9})\.(\d{1,9})\.\d+(?:[-+][A-Za-z0-9][A-Za-z0-9.+-]*)?""")

internal fun serverVersionWarning(version: String): Int? {
    val (major, minor) = release.matchEntire(version.trim())?.destructured ?: return null
    val series = "$major.$minor"
    return when {
        isNewerRelease(series, TESTED_SERVER_SERIES) -> R.string.server_version_newer
        isNewerRelease(TESTED_SERVER_SERIES, series) -> R.string.server_version_older
        else -> null
    }
}

// Settings copies share their client's result and dismissal. A new login gets a new client.
private val notices = WeakHashMap<OkHttpClient, ServerVersionNoticeState>()

private class ServerVersionNoticeState(version: String) {
    var warning by mutableStateOf(serverVersionWarning(version))
}

@Composable
internal fun ServerVersionNotice(client: OkHttpClient, version: Remote<String>) {
    if (version !is Remote.Ready) return
    val state = remember(client, version) { notices.getOrPut(client) { ServerVersionNoticeState(version.value) } }
    state.warning?.let { warning ->
        InfoNotice(stringResource(warning, TESTED_SERVER_SERIES)) {
            TextButton(onClick = { state.warning = null }, contentPadding = PaddingValues(0.dp)) {
                Text(stringResource(R.string.server_notice_dismiss), Modifier.widthIn(min = ButtonDefaults.MinWidth))
            }
        }
    }
}
