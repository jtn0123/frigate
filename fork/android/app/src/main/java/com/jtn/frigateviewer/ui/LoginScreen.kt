package com.jtn.frigateviewer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.FrigateApi
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

@Composable
fun LoginScreen(vm: AppViewModel) {
    val saved = vm.savedSettings
    var url by rememberSaveable { mutableStateOf(saved.baseUrl.trimEnd('/')) }
    var user by rememberSaveable { mutableStateOf(saved.username) }
    // Not saveable: saved instance state is written outside the app's encrypted settings.
    var password by remember { mutableStateOf("") }
    var passwordVisible by remember { mutableStateOf(false) }
    var selfSigned by rememberSaveable { mutableStateOf(saved.selfSignedCert) }
    var confirmNoLogin by rememberSaveable { mutableStateOf<String?>(null) }
    var acceptedNoLogin by rememberSaveable { mutableStateOf<String?>(null) }
    val canConnect = url.isNotBlank() && !vm.loggingIn
    val connect: (Boolean) -> Unit = { recheckRoute ->
        val confirmed = vm.savedSettings.noLoginConfirmed + setOfNotNull(acceptedNoLogin)
        val unconfirmed = unconfirmedNoLoginUrl(url, user, confirmed)
        if (unconfirmed != null) {
            confirmNoLogin = unconfirmed
        } else if (recheckRoute) {
            vm.login(url, user, password, selfSigned)
        } else {
            vm.form.retryAfterRouteCheck(url, user, password, selfSigned)
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Column(Modifier.widthIn(max = 480.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
            Column(Modifier.padding(horizontal = 4.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(
                    Modifier.size(56.dp).clip(CircleShape).background(Palette.Accent.copy(alpha = 0.16f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Outlined.Videocam, contentDescription = null, tint = Palette.Accent, modifier = Modifier.size(28.dp))
                }
                Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineLarge)
                Text(
                    stringResource(R.string.set_login_intro),
                    style = MaterialTheme.typography.bodyMedium,
                    color = Palette.TextSecondary,
                )
            }
            Group(stringResource(R.string.set_group_server)) {
                OutlinedTextField(
                    value = url,
                    onValueChange = {
                        url = it
                        // An error is about what was entered; editing it starts over.
                        vm.clearLoginError()
                    },
                    label = { Text(stringResource(R.string.set_login_address)) },
                    placeholder = { Text("https://192.168.1.10:8971") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
                    modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 12.dp),
                )
                Toggle(
                    stringResource(R.string.set_login_self_signed),
                    stringResource(R.string.set_login_self_signed_detail),
                    checked = selfSigned,
                    onChange = {
                        selfSigned = it
                        vm.clearLoginError()
                    },
                )
            }
            Group(stringResource(R.string.set_login_group)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(
                        value = user,
                        onValueChange = {
                            user = it
                            vm.clearLoginError()
                        },
                        label = { Text(stringResource(R.string.set_login_username)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                        // Password managers fill the two fields they find marked.
                        modifier = Modifier.fillMaxWidth().semantics { contentType = ContentType.Username },
                    )
                    OutlinedTextField(
                        value = password,
                        onValueChange = {
                            password = it
                            vm.clearLoginError()
                        },
                        label = { Text(stringResource(R.string.set_login_password)) },
                        singleLine = true,
                        visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            IconButton(onClick = { passwordVisible = !passwordVisible }) {
                                Icon(
                                    if (passwordVisible) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                                    stringResource(if (passwordVisible) R.string.hide_password else R.string.show_password),
                                )
                            }
                        },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                        // Done connects, as the button below would.
                        keyboardActions = KeyboardActions(onDone = {
                            defaultKeyboardAction(ImeAction.Done)
                            if (canConnect) connect(true)
                        }),
                        modifier = Modifier.fillMaxWidth().semantics { contentType = ContentType.Password },
                    )
                }
            }
            if (vm.loginError != null || vm.hasLoginRemoteHelp) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    vm.loginError?.let {
                        Text(
                            it.resolve(),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodyMedium,
                            // Read out when it appears, as the focus is still on the button or keyboard.
                            modifier = Modifier.padding(horizontal = 4.dp).semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    }
                    LoginRemoteHelp(vm) { connect(false) }
                }
            }
            Button(
                onClick = { connect(true) },
                enabled = canConnect,
                colors = accentButtonColors(),
                modifier = Modifier.fillMaxWidth().height(52.dp),
            ) {
                if (vm.loggingIn) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                } else {
                    Text(stringResource(R.string.set_login_connect))
                }
            }
        }
    }

    vm.pendingCertificate?.let { CertificateDialog(it, onTrust = vm::trustCertificate, onCancel = vm::rejectCertificate) }
    if (!vm.locked) {
        vm.pendingHttpLogin?.let { HttpLoginDialog(it, onAllow = vm::allowHttpLogin, onCancel = vm::rejectHttpLogin) }
        confirmNoLogin?.let { pendingUrl ->
            NoLoginDialog(
                onConnect = {
                    acceptedNoLogin = pendingUrl
                    confirmNoLogin = null
                    vm.login(url, user, password, selfSigned)
                },
                onCancel = { confirmNoLogin = null },
            )
        }
    }
}

/** Normalized server URL that still needs confirmation before connecting without a username, or null. */
internal fun unconfirmedNoLoginUrl(url: String, user: String, confirmed: Set<String>): String? {
    if (user.isNotBlank()) return null
    val base = FrigateApi.normalizeBaseUrl(url)
    return base.takeIf { it.toHttpUrlOrNull() != null && it !in confirmed }
}

/** Asks before connecting to Frigate's unauthenticated port with a blank username. */
@Composable
internal fun NoLoginDialog(onConnect: () -> Unit, onCancel: () -> Unit) {
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(stringResource(R.string.set_login_no_login_title)) },
        text = { Text(stringResource(R.string.set_login_no_login_detail)) },
        confirmButton = { TextButton(onClick = onConnect) { Text(stringResource(R.string.set_login_no_login_confirm)) } },
        dismissButton = { TextButton(onClick = onCancel) { Text(stringResource(R.string.cancel)) } },
    )
}

/** Asks before a password goes over plain HTTP to a private or shared address. */
@Composable
internal fun HttpLoginDialog(pending: PendingHttpLogin, onAllow: () -> Unit, onCancel: () -> Unit) {
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(stringResource(R.string.login_http_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (com.jtn.frigateviewer.data.isSharedAddress(pending.host)) Text(stringResource(R.string.login_http_detail, pending.host))
                Text(stringResource(R.string.http_password, pending.host, stringResource(pending.kind.label)))
            }
        },
        confirmButton = { TextButton(onClick = onAllow) { Text(stringResource(R.string.login_http_allow)) } },
        dismissButton = { TextButton(onClick = onCancel) { Text(stringResource(R.string.cancel)) } },
    )
}

/** Asks the user to trust a self-signed certificate before any password is sent. */
@Composable
internal fun CertificateDialog(pending: PendingCertificate, onTrust: () -> Unit, onCancel: () -> Unit) {
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(stringResource(if (pending.changed) R.string.set_cert_changed else R.string.set_cert_trust_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    stringResource(if (pending.changed) R.string.set_cert_changed_detail else R.string.set_cert_trust_detail),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(pending.fingerprint, style = MonoSmall, color = Palette.TextPrimary)
            }
        },
        confirmButton = { TextButton(onClick = onTrust) { Text(stringResource(R.string.set_cert_trust)) } },
        dismissButton = { TextButton(onClick = onCancel) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
internal fun UnsavedSessionNotice(insets: WindowInsets = WindowInsets.safeDrawing) {
    InfoNotice(
        stringResource(R.string.auth_save_failed),
        Modifier.windowInsetsPadding(insets.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)).padding(vertical = 12.dp),
    )
}
