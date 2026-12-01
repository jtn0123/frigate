package com.jtn.frigateviewer.work

import android.Manifest
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.edit
import com.jtn.frigateviewer.alerts.hasPostPermission

/** The save already started. Permission only controls Android's result notification. */
@Composable
internal fun rememberClipPermissionRequest(): () -> Unit {
    val context = LocalContext.current
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    return {
        val prefs = context.getSharedPreferences("clip_notifications", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("first_save", false)) {
            prefs.edit { putBoolean("first_save", true) }
            if (!hasPostPermission(context)) permission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}
