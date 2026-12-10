package com.jtn.frigateviewer.update

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.ui.uiText
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class UpdateInstallReceiverAndInstallerTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun updateInstallReceiverIsNotExportedInManifest() {
        val component = ComponentName(context, UpdateInstallReceiver::class.java)
        val info = context.packageManager.getReceiverInfo(component, PackageManager.ComponentInfoFlags.of(0L))
        assertFalse("UpdateInstallReceiver must stay android:exported=false", info.exported)
    }

    @Test
    fun receiverEmitsPendingUserActionSuccessAbortedAndMappedFailures() = runTest {
        val receiver = UpdateInstallReceiver()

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

        val successDeferred = async(start = CoroutineStart.UNDISPATCHED) { UpdateInstallBus.events.first() }
        receiver.onReceive(
            context,
            Intent(UpdateInstallReceiver.ACTION_INSTALL_STATUS).apply {
                putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_SUCCESS)
                putExtra(PackageInstaller.EXTRA_SESSION_ID, 42)
            },
        )
        assertEquals(InstallStatusEvent.Success(42), successDeferred.await())

        val abortedDeferred = async(start = CoroutineStart.UNDISPATCHED) { UpdateInstallBus.events.first() }
        receiver.onReceive(
            context,
            Intent(UpdateInstallReceiver.ACTION_INSTALL_STATUS).apply {
                putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE_ABORTED)
                putExtra(PackageInstaller.EXTRA_SESSION_ID, 42)
            },
        )
        assertEquals(InstallStatusEvent.Aborted(42), abortedDeferred.await())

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
    fun androidApkInstallerStreamsExactBytesCommitsSessionAndRejectsTamperedSha() {
        val installer = AndroidApkInstaller(context)
        val dir = installer.updatesDir
        dir.mkdirs()
        val stale = File(dir, "old.apk").apply { writeText("stale") }
        val kept = File(dir, "active.apk").apply { writeText("active") }
        val payload = "verified-apk-stream-payload".toByteArray()
        val apk = File(context.cacheDir, "verified.apk").apply { writeBytes(payload) }

        installer.cleanupOldDownloads(keep = kept)
        assertFalse("Stale file must be removed", stale.exists())
        assertTrue("Active file passed as keep must remain", kept.exists())

        // Verify streaming writes exact APK bytes and computes matching SHA-256.
        val capturedBytes = ByteArrayOutputStream()
        val streamedSha = AndroidApkInstaller.streamFileAndHash(apk, capturedBytes)
        assertArrayEquals("Streamed bytes must equal verified APK bytes", payload, capturedBytes.toByteArray())
        assertEquals(sha256Hex(payload), streamedSha)

        // Verify commit PendingIntent uses explicit component, action, and FLAG_MUTABLE | FLAG_UPDATE_CURRENT.
        val pendingIntent = AndroidApkInstaller.buildCommitPendingIntent(context, 42)
        val shadowPending = shadowOf(pendingIntent)
        assertTrue("Commit PendingIntent must be a broadcast", pendingIntent.isBroadcast)
        assertEquals(
            ComponentName(context, UpdateInstallReceiver::class.java),
            shadowPending.savedIntent.component,
        )
        assertEquals(UpdateInstallReceiver.ACTION_INSTALL_STATUS, shadowPending.savedIntent.action)
        assertTrue((shadowPending.flags and PendingIntent.FLAG_MUTABLE) != 0)
        assertTrue((shadowPending.flags and PendingIntent.FLAG_UPDATE_CURRENT) != 0)

        // Committing with matching SHA-256 creates, writes, and commits the PackageInstaller session.
        val pmInstaller = context.packageManager.packageInstaller
        val finishedSessions = mutableListOf<Pair<Int, Boolean>>()
        val callback = object : PackageInstaller.SessionCallback() {
            override fun onCreated(sessionId: Int) = Unit

            override fun onBadgingChanged(sessionId: Int) = Unit

            override fun onActiveChanged(sessionId: Int, active: Boolean) = Unit

            override fun onProgressChanged(sessionId: Int, progress: Float) = Unit

            override fun onFinished(sessionId: Int, success: Boolean) {
                finishedSessions += sessionId to success
            }
        }
        pmInstaller.registerSessionCallback(callback, Handler(Looper.getMainLooper()))
        var callbackSessionId: Int? = null
        val sessionId = installer.install(apk, sha256Hex(payload)) { createdId ->
            callbackSessionId = createdId
            // Robolectric's ShadowSession.commit() posts onFinished() immediately; draining the looper here
            // proves onSessionCreated runs before commit() rather than after it.
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(
                "onSessionCreated must run before session.commit()",
                finishedSessions.none { (id, _) -> id == createdId },
            )
        }
        assertEquals("onSessionCreated must receive the created session id", sessionId, callbackSessionId)
        assertTrue("Expected non-negative PackageInstaller session id", sessionId >= 0)
        val sessionInfo = pmInstaller.getSessionInfo(sessionId)
        assertNotNull("Session must be registered with PackageInstaller", sessionInfo)
        assertEquals(context.packageName, sessionInfo?.appPackageName)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("Committed session must finish after commit", finishedSessions.contains(sessionId to true))

        // Committing with a mismatched SHA-256 refuses to commit and abandons the session.
        val sessionsBefore = pmInstaller.allSessions.size
        try {
            installer.install(apk, "0".repeat(64))
            fail("Expected IOException when streamed bytes do not match expectedSha256")
        } catch (_: IOException) {
            assertEquals("Tampered stream session must be abandoned", sessionsBefore, pmInstaller.allSessions.size)
        }
        pmInstaller.unregisterSessionCallback(callback)
    }

    @Test
    fun androidApkInstallerAbandonsUncommittedSessionWhenCallbackCancels() {
        val installer = AndroidApkInstaller(context)
        val payload = "cancel-before-commit-payload".toByteArray()
        val apk = File(context.cacheDir, "cancel-before-commit.apk").apply { writeBytes(payload) }
        val pmInstaller = context.packageManager.packageInstaller
        val finishedSessions = mutableListOf<Pair<Int, Boolean>>()
        val callback = object : PackageInstaller.SessionCallback() {
            override fun onCreated(sessionId: Int) = Unit

            override fun onBadgingChanged(sessionId: Int) = Unit

            override fun onActiveChanged(sessionId: Int, active: Boolean) = Unit

            override fun onProgressChanged(sessionId: Int, progress: Float) = Unit

            override fun onFinished(sessionId: Int, success: Boolean) {
                finishedSessions += sessionId to success
            }
        }
        pmInstaller.registerSessionCallback(callback, Handler(Looper.getMainLooper()))
        val sessionsBefore = pmInstaller.allSessions.size
        try {
            installer.install(apk, sha256Hex(payload)) {
                throw CancellationException("user cancelled before commit")
            }
            fail("Expected CancellationException when aborted inside onSessionCreated")
        } catch (_: CancellationException) {
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("Uncommitted cancelled session must be abandoned", sessionsBefore, pmInstaller.allSessions.size)
            assertTrue("Cancelled session must never commit successfully", finishedSessions.none { (_, success) -> success })
            assertTrue("Abandoning the uncommitted session must report failure", finishedSessions.any { (_, success) -> !success })
        } finally {
            pmInstaller.unregisterSessionCallback(callback)
        }
    }

    @Test
    fun androidApkInstallerSwallowsCleanupAndAbandonErrorsWithoutLeakingPaths() {
        val warnings = mutableListOf<String>()
        val installer = AndroidApkInstaller(context) { warnings += it }
        installer.updatesDir.mkdirs()

        val failingKeep = object : File(installer.updatesDir, "active.apk") {
            override fun getCanonicalPath(): String = throw IOException("/data/user/0/private/active.apk")
        }
        installer.cleanupOldDownloads(keep = failingKeep)
        assertTrue("Expected IOException warning from cleanup", warnings.any { it.contains("IOException") })
        assertTrue("Warning must not contain user file paths", warnings.none { it.contains("/data/user") })

        // Abandoning an invalid or already-gone session must never throw.
        installer.abandonSession(-1)
        installer.abandonSession(999_999)
    }
}
