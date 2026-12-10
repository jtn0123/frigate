package com.jtn.frigateviewer.update

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import java.io.File
import java.io.IOException

/** Abstracts Android's [PackageInstaller] and cache directory cleanup for unit tests. */
interface ApkInstaller {
    val updatesDir: File

    fun canRequestPackageInstalls(): Boolean

    fun install(apkFile: File): Int

    fun abandonSession(sessionId: Int)

    fun cleanupOldDownloads()
}

/** Streams a verified APK into a [PackageInstaller.Session] and commits it for user confirmation. */
class AndroidApkInstaller(private val context: Context) : ApkInstaller {
    override val updatesDir: File
        get() = File(context.cacheDir, UPDATES_DIR_NAME)

    override fun canRequestPackageInstalls(): Boolean = context.packageManager.canRequestPackageInstalls()

    override fun install(apkFile: File): Int {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
            }
        }
        val sessionId = installer.createSession(params)
        val session = installer.openSession(sessionId)
        try {
            session.openWrite(SESSION_ENTRY_NAME, 0L, apkFile.length()).use { out ->
                apkFile.inputStream().use { input -> input.copyTo(out, STREAM_BUFFER_BYTES) }
                session.fsync(out)
            }
            val callbackIntent = Intent(context, UpdateInstallReceiver::class.java).apply {
                action = UpdateInstallReceiver.ACTION_INSTALL_STATUS
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            val pendingIntent = PendingIntent.getBroadcast(context, sessionId, callbackIntent, flags)
            session.commit(pendingIntent.intentSender)
            return sessionId
        } catch (error: IOException) {
            session.abandon()
            throw error
        } catch (error: SecurityException) {
            session.abandon()
            throw error
        } finally {
            session.close()
        }
    }

    override fun abandonSession(sessionId: Int) {
        try {
            context.packageManager.packageInstaller.abandonSession(sessionId)
        } catch (_: SecurityException) {
            // Session already ended or owned by the system after commit.
        }
    }

    override fun cleanupOldDownloads() {
        val dir = updatesDir
        if (!dir.exists()) return
        dir.listFiles()?.forEach { file ->
            if (file.isDirectory) file.deleteRecursively() else file.delete()
        }
    }

    companion object {
        const val UPDATES_DIR_NAME = "updates"
        private const val SESSION_ENTRY_NAME = "update.apk"
        private const val STREAM_BUFFER_BYTES = 8 * 1024
    }
}
