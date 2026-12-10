package com.jtn.frigateviewer.update

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.util.Log
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.CancellationException

/** Abstracts Android's [PackageInstaller] and cache directory cleanup for unit tests. */
interface ApkInstaller {
    val updatesDir: File

    fun canRequestPackageInstalls(): Boolean

    /**
     * Streams [apkFile] into a [PackageInstaller.Session] while re-hashing every byte written.
     * Invokes [onSessionCreated] with the session ID right before committing so callers can
     * track status broadcasts without racing the commit, and refuses to commit if the streamed
     * SHA-256 differs from [expectedSha256].
     */
    fun install(
        apkFile: File,
        expectedSha256: String,
        onSessionCreated: (Int) -> Unit = {},
    ): Int

    fun abandonSession(sessionId: Int)

    fun cleanupOldDownloads(keep: File? = null)
}

/** Streams a verified APK into a [PackageInstaller.Session] and commits it for user confirmation. */
class AndroidApkInstaller(
    private val context: Context,
    private val logWarning: (String) -> Unit = { Log.w(LOG_TAG, it) },
) : ApkInstaller {
    override val updatesDir: File
        get() = File(context.cacheDir, UPDATES_DIR_NAME)

    override fun canRequestPackageInstalls(): Boolean = context.packageManager.canRequestPackageInstalls()

    override fun install(
        apkFile: File,
        expectedSha256: String,
        onSessionCreated: (Int) -> Unit,
    ): Int {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
            }
        }
        var sessionId = INVALID_SESSION_ID
        var session: PackageInstaller.Session? = null
        var committed = false
        try {
            sessionId = installer.createSession(params)
            session = installer.openSession(sessionId)
            val actualSha256 = streamAndHash(apkFile, session)
            val expectedBytes = expectedSha256.lowercase().toByteArray(Charsets.UTF_8)
            val actualBytes = actualSha256.lowercase().toByteArray(Charsets.UTF_8)
            if (!MessageDigest.isEqual(expectedBytes, actualBytes)) {
                throw IOException("Streamed APK checksum did not match expected SHA-256")
            }
            val pendingIntent = buildCommitPendingIntent(context, sessionId)
            onSessionCreated(sessionId)
            session.commit(pendingIntent.intentSender)
            committed = true
            return sessionId
        } finally {
            if (!committed) abandonQuietly(session, sessionId)
            session?.close()
        }
    }

    private fun streamAndHash(apkFile: File, session: PackageInstaller.Session): String =
        session.openWrite(SESSION_ENTRY_NAME, 0L, apkFile.length()).use { out ->
            val sha = streamFileAndHash(apkFile, out)
            session.fsync(out)
            sha
        }

    private fun abandonQuietly(session: PackageInstaller.Session?, sessionId: Int) {
        if (session != null) {
            runUpdateCleanupSafely("Abandon install session", logWarning) { session.abandon() }
        } else if (sessionId != INVALID_SESSION_ID) {
            abandonSession(sessionId)
        }
    }

    override fun abandonSession(sessionId: Int) {
        runUpdateCleanupSafely("Abandon install session", logWarning) {
            context.packageManager.packageInstaller.abandonSession(sessionId)
        }
    }

    override fun cleanupOldDownloads(keep: File?) {
        runUpdateCleanupSafely("Clean old update downloads", logWarning) {
            val dir = updatesDir
            if (!dir.exists()) return
            val keepPath = keep?.canonicalPath
            dir.listFiles()?.forEach { file ->
                runUpdateCleanupSafely("Delete cached update file", logWarning) {
                    if (keepPath != null && file.canonicalPath == keepPath) return@runUpdateCleanupSafely
                    if (file.isDirectory) file.deleteRecursively() else file.delete()
                }
            }
        }
    }

    companion object {
        const val UPDATES_DIR_NAME = "updates"
        private const val LOG_TAG = "FrigateUpdate"
        private const val SESSION_ENTRY_NAME = "update.apk"
        private const val STREAM_BUFFER_BYTES = 8 * 1024
        private const val INVALID_SESSION_ID = -1

        internal fun buildCommitPendingIntent(context: Context, sessionId: Int): PendingIntent {
            val callbackIntent = Intent(context, UpdateInstallReceiver::class.java).apply {
                action = UpdateInstallReceiver.ACTION_INSTALL_STATUS
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            return PendingIntent.getBroadcast(context, sessionId, callbackIntent, flags)
        }

        internal fun streamFileAndHash(apkFile: File, out: java.io.OutputStream): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(STREAM_BUFFER_BYTES)
            apkFile.inputStream().use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                    out.write(buffer, 0, read)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}

internal inline fun runUpdateCleanupSafely(
    operation: String,
    logWarning: (String) -> Unit,
    block: () -> Unit,
) {
    try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: IOException) {
        logWarning("$operation failed: ${error.javaClass.simpleName}")
    } catch (error: SecurityException) {
        logWarning("$operation failed: ${error.javaClass.simpleName}")
    } catch (error: IllegalStateException) {
        logWarning("$operation failed: ${error.javaClass.simpleName}")
    } catch (error: IllegalArgumentException) {
        logWarning("$operation failed: ${error.javaClass.simpleName}")
    } catch (error: UnsupportedOperationException) {
        logWarning("$operation failed: ${error.javaClass.simpleName}")
    }
}
