package com.jtn.frigateviewer.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import androidx.test.core.app.ApplicationProvider
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.ui.uiText
import java.io.File
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class UpdateInstallReceiverAndInstallerTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun receiverEmitsPendingUserActionSuccessAbortedAndMappedFailures() = runTest {
        val receiver = UpdateInstallReceiver()

        // STATUS_PENDING_USER_ACTION with confirm intent.
        val confirm = Intent("android.content.pm.action.CONFIRM_INSTALL")
        val pendingDeferred = async(start = CoroutineStart.UNDISPATCHED) { UpdateInstallBus.events.first() }
        receiver.onReceive(
            context,
            Intent(UpdateInstallReceiver.ACTION_INSTALL_STATUS).apply {
                putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_PENDING_USER_ACTION)
                putExtra(PackageInstaller.EXTRA_SESSION_ID, 42)
                putExtra(Intent.EXTRA_INTENT, confirm)
            },
        )
        val pending = pendingDeferred.await() as InstallStatusEvent.PendingUserAction
        assertEquals(42, pending.sessionId)
        assertEquals("android.content.pm.action.CONFIRM_INSTALL", pending.confirmIntent.action)

        // STATUS_SUCCESS.
        val successDeferred = async(start = CoroutineStart.UNDISPATCHED) { UpdateInstallBus.events.first() }
        receiver.onReceive(
            context,
            Intent(UpdateInstallReceiver.ACTION_INSTALL_STATUS).apply {
                putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_SUCCESS)
                putExtra(PackageInstaller.EXTRA_SESSION_ID, 42)
            },
        )
        assertEquals(InstallStatusEvent.Success(42), successDeferred.await())

        // STATUS_FAILURE_ABORTED.
        val abortedDeferred = async(start = CoroutineStart.UNDISPATCHED) { UpdateInstallBus.events.first() }
        receiver.onReceive(
            context,
            Intent(UpdateInstallReceiver.ACTION_INSTALL_STATUS).apply {
                putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE_ABORTED)
                putExtra(PackageInstaller.EXTRA_SESSION_ID, 42)
            },
        )
        assertEquals(InstallStatusEvent.Aborted(42), abortedDeferred.await())

        // Mapped failure statuses.
        val failures = mapOf(
            PackageInstaller.STATUS_FAILURE_STORAGE to R.string.update_error_install_storage,
            PackageInstaller.STATUS_FAILURE_CONFLICT to R.string.update_error_install_conflict,
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE to R.string.update_error_install_incompatible,
            PackageInstaller.STATUS_FAILURE_BLOCKED to R.string.update_error_install_blocked,
            PackageInstaller.STATUS_FAILURE to R.string.update_error_install,
        )
        for ((status, resId) in failures) {
            val deferred = async(start = CoroutineStart.UNDISPATCHED) { UpdateInstallBus.events.first() }
            receiver.onReceive(
                context,
                Intent(UpdateInstallReceiver.ACTION_INSTALL_STATUS).apply {
                    putExtra(PackageInstaller.EXTRA_STATUS, status)
                    putExtra(PackageInstaller.EXTRA_SESSION_ID, 9)
                },
            )
            assertEquals(InstallStatusEvent.Failed(9, uiText(resId)), deferred.await())
        }
    }

    @Test
    fun androidApkInstallerStreamsApkCommitsSessionAndCleansUpOldDownloads() {
        val installer = AndroidApkInstaller(context)
        val dir = installer.updatesDir
        dir.mkdirs()
        val stale = File(dir, "old.apk").apply { writeText("stale") }
        val apk = File(context.cacheDir, "verified.apk").apply { writeBytes("apk-bytes".toByteArray()) }

        installer.cleanupOldDownloads()
        assertFalse(stale.exists())

        val sessionId = installer.install(apk)
        assertTrue("Expected non-negative PackageInstaller session id", sessionId >= 0)
        installer.abandonSession(sessionId)
    }
}
