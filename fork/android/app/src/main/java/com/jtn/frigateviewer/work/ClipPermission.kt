package com.jtn.frigateviewer.work

import android.Manifest
import android.content.Context
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.content.edit
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.alerts.hasPostPermission
import com.jtn.frigateviewer.ui.LockAwareAlertDialog

/** The save already started. Permission only controls Android's result notification. */
@Composable
internal fun rememberClipPermissionRequest(): () -> Unit {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return {}
    val context = LocalContext.current
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    var explain by rememberSaveable { mutableStateOf(false) }
    if (explain) {
        LockAwareAlertDialog(
            onDismissRequest = { explain = false },
            title = { Text(stringResource(R.string.clip_permission_title)) },
            text = { Text(stringResource(R.string.clip_permission_detail)) },
            confirmButton = {
                TextButton(onClick = {
                    explain = false
                    permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                }) { Text(stringResource(R.string.clip_permission_continue)) }
            },
            dismissButton = { TextButton(onClick = { explain = false }) { Text(stringResource(R.string.clip_permission_skip)) } },
        )
    }
    return {
        val prefs = context.getSharedPreferences("clip_notifications", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("first_save", false)) {
            prefs.edit { putBoolean("first_save", true) }
            if (!hasPostPermission(context)) explain = true
        }
    }
}
