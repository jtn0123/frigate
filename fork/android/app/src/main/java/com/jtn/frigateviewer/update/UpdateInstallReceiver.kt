package com.jtn.frigateviewer.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import androidx.core.content.IntentCompat
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.ui.UiText
import com.jtn.frigateviewer.ui.uiText
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/** In-process bus delivering [PackageInstaller] session commit callbacks to [AppUpdater]. */
object UpdateInstallBus {
    private const val BUFFER_CAPACITY = 8
    private val mutableEvents = MutableSharedFlow<InstallStatusEvent>(extraBufferCapacity = BUFFER_CAPACITY)
    val events: SharedFlow<InstallStatusEvent> = mutableEvents.asSharedFlow()

    fun emit(event: InstallStatusEvent) {
        mutableEvents.tryEmit(event)
    }
}

/**
 * Non-exported receiver for [PackageInstaller.Session.commit] status broadcasts.
 *
 * It never starts an Activity itself; instead it forwards [InstallStatusEvent.PendingUserAction]
 * through [UpdateInstallBus] so the foreground UI can honor [com.jtn.frigateviewer.ui.LocalLocked]
 * before launching Android's install confirmation dialog.
 */
class UpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        if (intent?.action != ACTION_INSTALL_STATUS) return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, INVALID_SESSION_ID)
        val event = when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)
                if (confirm != null) {
                    InstallStatusEvent.PendingUserAction(sessionId, confirm)
                } else {
                    InstallStatusEvent.Failed(sessionId, uiText(R.string.update_error_install))
                }
            }
            PackageInstaller.STATUS_SUCCESS -> InstallStatusEvent.Success(sessionId)
            PackageInstaller.STATUS_FAILURE_ABORTED -> InstallStatusEvent.Aborted(sessionId)
            else -> InstallStatusEvent.Failed(sessionId, failureMessage(status))
        }
        UpdateInstallBus.emit(event)
    }

    internal companion object {
        const val ACTION_INSTALL_STATUS = "com.jtn.frigateviewer.update.INSTALL_STATUS"
        private const val INVALID_SESSION_ID = -1

        fun failureMessage(status: Int): UiText = when (status) {
            PackageInstaller.STATUS_FAILURE_STORAGE -> uiText(R.string.update_error_install_storage)
            PackageInstaller.STATUS_FAILURE_CONFLICT -> uiText(R.string.update_error_install_conflict)
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> uiText(R.string.update_error_install_incompatible)
            PackageInstaller.STATUS_FAILURE_BLOCKED -> uiText(R.string.update_error_install_blocked)
            else -> uiText(R.string.update_error_install)
        }
    }
}
