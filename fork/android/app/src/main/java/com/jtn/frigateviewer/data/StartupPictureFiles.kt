package com.jtn.frigateviewer.data

import android.graphics.Bitmap
import android.util.AtomicFile
import androidx.core.graphics.scale
import com.jtn.frigateviewer.widget.widgetKey
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class SavedPicture(val jpeg: ByteArray, val takenAt: Long, val offline: Boolean)

/** Revocation invalidates queued writes before waiting for any active write to finish. */
internal class StartupPictureFiles(private val io: CoroutineDispatcher) {
    var directory: File? = null
    private val pictureLock = Mutex()

    @Volatile private var files: Set<String>? = null

    suspend fun allow(session: ServerSettings, grid: StartupGrid?) {
        if (session.appLock) {
            retire()
            return
        }
        val owner = session.pictureOwner
        val allowed = grid?.cameras.orEmpty().filter { it.enabled }.mapTo(mutableSetOf()) { widgetKey(owner, it.name) }
        if (files == allowed) return
        files = allowed
        pictureAccess(Unit) { directory?.listFiles()?.filter { it.name !in allowed }?.forEach { it.delete() } }
    }

    /** Caller already holds the session retirement lock. */
    suspend fun retire() {
        files = emptySet()
        pictureAccess(Unit) { directory?.deleteRecursively() }
    }

    fun pictures(session: ServerSettings) = directory?.takeUnless { session.appLock }?.let { SessionPictures(session.pictureOwner, this) }

    suspend fun readPicture(key: String): SavedPicture? = pictureAccess(null) {
        val file = file(key) ?: return@pictureAccess null
        DataInputStream(file.openRead()).use {
            val time = it.readLong()
            val offline = it.readBoolean()
            if (file.baseFile.length() > MAX_RECORD_BYTES) null else SavedPicture(it.readBytes(), time, offline)
        }
    }

    suspend fun forget(key: String) = pictureAccess(Unit) { file(key)?.delete() }

    suspend fun savePicture(key: String, bitmap: Bitmap, time: Long, offline: Boolean) = pictureAccess(Unit) {
        val file = file(key) ?: return@pictureAccess
        val ratio = minOf(1.0, MAX_EDGE.toDouble() / maxOf(bitmap.width, bitmap.height))
        val small = if (ratio == 1.0) {
            bitmap
        } else {
            bitmap.scale(
                (bitmap.width * ratio).toInt().coerceAtLeast(1),
                (bitmap.height * ratio).toInt().coerceAtLeast(1),
            )
        }
        val stream = file.startWrite()
        try {
            DataOutputStream(stream).apply {
                writeLong(time)
                writeBoolean(offline)
            }
            if (!small.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, stream)) throw IOException("Preview encoding failed")
            file.finishWrite(stream)
        } catch (error: IOException) {
            file.failWrite(stream)
            throw error
        } finally {
            if (small !== bitmap) small.recycle()
        }
    }

    private fun file(key: String) = directory?.takeIf { key in files.orEmpty() }?.let { AtomicFile(File(it, key)) }

    private suspend fun <T> pictureAccess(fallback: T, action: () -> T): T = withContext(io) {
        pictureLock.withLock {
            try {
                action()
            } catch (_: IOException) {
                fallback
            }
        }
    }

    private companion object {
        const val MAX_RECORD_BYTES = 512_000L
        const val MAX_EDGE = 400
        const val JPEG_QUALITY = 75
    }
}

/** A late frame from an old screen can only address its original session's files. */
internal class SessionPictures(private val owner: String, private val cache: StartupPictureFiles) {
    suspend fun read(camera: String) = cache.readPicture(widgetKey(owner, camera))
    suspend fun save(camera: String, bitmap: Bitmap, time: Long, offline: Boolean) =
        cache.savePicture(widgetKey(owner, camera), bitmap, time, offline)

    suspend fun forget(camera: String) = cache.forget(widgetKey(owner, camera))
}
