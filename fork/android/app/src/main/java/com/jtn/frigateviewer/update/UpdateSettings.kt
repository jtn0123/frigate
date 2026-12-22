package com.jtn.frigateviewer.update

import android.content.ActivityNotFoundException
import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.SystemUpdate
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.withStarted
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.ui.Info
import com.jtn.frigateviewer.ui.LocalLocked
import com.jtn.frigateviewer.ui.LockAwareAlertDialog
import com.jtn.frigateviewer.ui.Palette
import com.jtn.frigateviewer.ui.resolve
import kotlin.math.roundToInt

/**
 * Settings > About update section: displays update status, a manual "Check now" action,
 * capped plain-text release notes when an update is available, and the lock-aware
 * download/verification/install dialog.
 */
@Composable
internal fun UpdateSettings(updater: AppUpdater) {
    if (!updater.enabled) return
    val context = LocalContext.current
    val locked = LocalLocked.current
    val latestLocked by rememberUpdatedState(locked)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var showDialog by rememberSaveable { mutableStateOf(false) }
    var pendingPermissionReturn by remember { mutableStateOf(false) }

    val unknownSourcesLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (latestLocked) {
            updater.installs.abort(markLockedError = true)
        } else {
            pendingPermissionReturn = true
        }
    }
    val confirmInstallLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (latestLocked) {
            updater.installs.abort(markLockedError = true)
        }
    }

    LaunchedEffect(pendingPermissionReturn, locked) {
        if (!pendingPermissionReturn) return@LaunchedEffect
        if (locked) {
            pendingPermissionReturn = false
            updater.installs.abort(markLockedError = true)
            return@LaunchedEffect
        }
        // Wait for STARTED so a return delivered before onStart() is dropped if the app locks on return.
        lifecycle.withStarted {}
        pendingPermissionReturn = false
        updater.onPermissionSettingsReturned()
    }

    LaunchedEffect(updater.installState, locked) {
        val state = updater.installState
        if (state !is UpdateInstallState.PendingConfirmation) return@LaunchedEffect
        if (locked) {
            updater.installs.abort(markLockedError = true)
            return@LaunchedEffect
        }
        lifecycle.withStarted {}
        updater.installs.confirmationLaunched(state.sessionId)
        try {
            confirmInstallLauncher.launch(state.confirmIntent)
        } catch (_: ActivityNotFoundException) {
            updater.installs.onConfirmationLaunchFailed()
        } catch (_: SecurityException) {
            updater.installs.onConfirmationLaunchFailed()
        }
    }

    val available = updater.available
    val summary = when {
        updater.checking -> stringResource(R.string.update_checking)
        available != null -> stringResource(R.string.update_available, available.versionName)
        else -> stringResource(R.string.update_up_to_date, updater.currentVersionName)
    }

    Info(
        icon = Icons.Outlined.SystemUpdate,
        label = stringResource(R.string.update_title),
        value = summary,
        onClick = if (available != null && !locked) {
            {
                showDialog = true
            }
        } else {
            null
        },
        actionLabel = if (available != null) stringResource(R.string.update_open_details) else null,
    )

    if (available != null && available.releaseNotes.isNotBlank()) {
        Text(
            available.releaseNotes,
            modifier = Modifier.padding(
                start = NOTES_START_PADDING_DP.dp,
                end = HORIZONTAL_PADDING_DP.dp,
                bottom = NOTES_BOTTOM_PADDING_DP.dp,
            ),
            style = MaterialTheme.typography.bodySmall,
            color = Palette.TextSecondary,
            maxLines = INLINE_NOTES_MAX_LINES,
            overflow = TextOverflow.Ellipsis,
        )
    }

    val busy = updater.checking ||
        updater.installState is UpdateInstallState.Downloading ||
        updater.installState is UpdateInstallState.Verifying ||
        updater.installState is UpdateInstallState.Installing ||
        updater.installState is UpdateInstallState.PendingConfirmation
    TextButton(
        onClick = { if (!locked) updater.checkNow() },
        enabled = !busy && !locked,
        modifier = Modifier.padding(start = BUTTON_START_PADDING_DP.dp, end = BUTTON_END_PADDING_DP.dp),
    ) {
        Text(stringResource(R.string.update_check_now))
    }

    if (updater.recentlyChecked) {
        Text(
            stringResource(R.string.update_recent_check),
            style = MaterialTheme.typography.bodySmall,
            color = Palette.TextSecondary,
            modifier = Modifier
                .padding(horizontal = HORIZONTAL_PADDING_DP.dp, vertical = ERROR_VERTICAL_PADDING_DP.dp)
                .semantics { liveRegion = LiveRegionMode.Polite },
        )
    }

    updater.checkError?.let { error ->
        Text(
            error.resolve(),
            style = MaterialTheme.typography.bodySmall,
            color = Palette.Alert,
            modifier = Modifier
                .padding(horizontal = HORIZONTAL_PADDING_DP.dp, vertical = ERROR_VERTICAL_PADDING_DP.dp)
                .semantics { liveRegion = LiveRegionMode.Polite },
        )
    }

    if (showDialog && available != null) {
        UpdateInstallDialog(
            update = available,
            currentVersionName = updater.currentVersionName,
            state = updater.installState,
            locked = locked,
            onInstall = { if (!locked) updater.startInstall() },
            onCancelInstall = { updater.cancelInstall() },
            onOpenUnknownSources = {
                if (!locked) {
                    val intent = Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        "package:${context.packageName}".toUri(),
                    )
                    try {
                        unknownSourcesLauncher.launch(intent)
                    } catch (_: ActivityNotFoundException) {
                        updater.installs.onConfirmationLaunchFailed()
                    }
                }
            },
            onDismiss = {
                showDialog = false
                updater.dismissInstallState()
            },
        )
    }
}

@Composable
private fun UpdateInstallDialog(
    update: AvailableUpdate,
    currentVersionName: String,
    state: UpdateInstallState,
    locked: Boolean,
    onInstall: () -> Unit,
    onCancelInstall: () -> Unit,
    onOpenUnknownSources: () -> Unit,
    onDismiss: () -> Unit,
) {
    val active = state is UpdateInstallState.Downloading ||
        state is UpdateInstallState.Verifying ||
        state is UpdateInstallState.Installing ||
        state is UpdateInstallState.PendingConfirmation

    LockAwareAlertDialog(
        onDismissRequest = { if (!active) onDismiss() },
        icon = { androidx.compose.material3.Icon(Icons.Outlined.SystemUpdate, contentDescription = null) },
        title = {
            val titleText = if (state is UpdateInstallState.PermissionRequired) {
                stringResource(R.string.update_permission_title)
            } else {
                stringResource(R.string.update_dialog_title, update.versionName)
            }
            Text(titleText)
        },
        text = {
            UpdateDialogBody(
                update = update,
                currentVersionName = currentVersionName,
                state = state,
            )
        },
        confirmButton = {
            when (state) {
                UpdateInstallState.Idle, is UpdateInstallState.Error -> TextButton(
                    onClick = onInstall,
                    enabled = !locked,
                ) {
                    Text(stringResource(R.string.update_install))
                }
                UpdateInstallState.PermissionRequired -> TextButton(
                    onClick = onOpenUnknownSources,
                    enabled = !locked,
                ) {
                    Text(stringResource(R.string.update_permission_open_settings))
                }
                UpdateInstallState.Installed -> TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.set_done))
                }
                else -> Unit
            }
        },
        dismissButton = {
            when (state) {
                is UpdateInstallState.Downloading,
                UpdateInstallState.Installing,
                is UpdateInstallState.PendingConfirmation,
                -> TextButton(onClick = onCancelInstall) {
                    Text(stringResource(R.string.cancel))
                }
                UpdateInstallState.Idle,
                UpdateInstallState.PermissionRequired,
                is UpdateInstallState.Error,
                -> TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.update_later))
                }
                else -> Unit
            }
        },
    )
}

@Composable
private fun UpdateDialogBody(
    update: AvailableUpdate,
    currentVersionName: String,
    state: UpdateInstallState,
) {
    Column(verticalArrangement = Arrangement.spacedBy(DIALOG_SPACING_DP.dp)) {
        when (state) {
            UpdateInstallState.PermissionRequired -> {
                Text(
                    stringResource(R.string.update_permission_detail),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            is UpdateInstallState.Downloading -> {
                val progress = state.progress
                val label = if (progress != null) {
                    stringResource(R.string.update_downloading_percent, (progress * PERCENT_SCALE).roundToInt())
                } else {
                    stringResource(R.string.update_downloading)
                }
                Text(label, style = MaterialTheme.typography.bodyMedium)
                if (progress != null) {
                    LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
            UpdateInstallState.Verifying -> {
                Text(stringResource(R.string.update_verifying), style = MaterialTheme.typography.bodyMedium)
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            UpdateInstallState.Installing, is UpdateInstallState.PendingConfirmation -> {
                Text(stringResource(R.string.update_installing), style = MaterialTheme.typography.bodyMedium)
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            UpdateInstallState.Installed -> {
                Text(stringResource(R.string.update_installed), style = MaterialTheme.typography.bodyMedium)
            }
            UpdateInstallState.Idle, is UpdateInstallState.Error -> {
                Text(
                    stringResource(R.string.update_dialog_versions, currentVersionName, update.versionName),
                    style = MaterialTheme.typography.bodyMedium,
                    color = Palette.TextSecondary,
                )
                val notes = update.releaseNotes.ifBlank { stringResource(R.string.update_release_notes_empty) }
                Column(
                    modifier = Modifier
                        .heightIn(max = NOTES_DIALOG_MAX_HEIGHT_DP.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    Text(notes, style = MaterialTheme.typography.bodySmall)
                }
                if (state is UpdateInstallState.Error) {
                    Text(
                        state.message.resolve(),
                        style = MaterialTheme.typography.bodySmall,
                        color = Palette.Alert,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            }
        }
    }
}

private const val NOTES_START_PADDING_DP = 56
private const val HORIZONTAL_PADDING_DP = 16
private const val NOTES_BOTTOM_PADDING_DP = 4
private const val INLINE_NOTES_MAX_LINES = 6
private const val BUTTON_START_PADDING_DP = 44
private const val BUTTON_END_PADDING_DP = 4
private const val ERROR_VERTICAL_PADDING_DP = 8
private const val DIALOG_SPACING_DP = 12
private const val NOTES_DIALOG_MAX_HEIGHT_DP = 240
private const val PERCENT_SCALE = 100
