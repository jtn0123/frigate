package com.jtn.frigateviewer.widget

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.AtomicFile
import androidx.core.graphics.scale
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.StorageState
import com.jtn.frigateviewer.data.isIncompleteJpeg
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlin.math.min
import kotlin.math.sqrt

internal const val MAX_FRAME_WIDTH = 960
internal const val FRAME_HEIGHT = 360
private const val MAX_BITMAP_BYTES = 700_000
private const val JPEG_QUALITY = 85
private const val MAX_RECORD_BYTES = 1_000_000L
private const val MAX_PICTURES = 32

internal data class WidgetPicture(val bitmap: Bitmap, val fetchedAt: Long, val offline: Boolean)

/** Inspect the header before allocating pixels, including for servers that ignore height. */
internal fun decodeFrame(bytes: ByteArray): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outMimeType != "image/jpeg" || bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    val ratio = min(1.0, min(MAX_FRAME_WIDTH.toDouble() / bounds.outWidth, FRAME_HEIGHT.toDouble() / bounds.outHeight))
    val width = (bounds.outWidth * ratio).toInt().coerceAtLeast(1)
    val height = (bounds.outHeight * ratio).toInt().coerceAtLeast(1)
    val options = BitmapFactory.Options().apply {
        inPreferredConfig = Bitmap.Config.RGB_565
        inSampleSize = Integer.highestOneBit((1 / ratio).toInt())
    }
    val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
    val scaled = if (decoded.width == width && decoded.height == height) decoded else decoded.scale(width, height)
    if (scaled !== decoded) decoded.recycle()
    return fitBitmapBudget(scaled)
}

/** Some decoders allocate four bytes per pixel even when RGB_565 was requested. */
internal fun fitBitmapBudget(bitmap: Bitmap): Bitmap {
    var frame = bitmap
    while (frame.allocationByteCount > MAX_BITMAP_BYTES) {
        val ratio = sqrt(MAX_BITMAP_BYTES.toDouble() / frame.allocationByteCount)
        val smaller = frame.scale((frame.width * ratio).toInt().coerceAtLeast(1), (frame.height * ratio).toInt().coerceAtLeast(1))
        frame.recycle()
        frame = smaller
    }
    return frame
}

internal fun widgetKey(vararg parts: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
    parts.forEach { part ->
        digest.update("${part.length}:".toByteArray())
        digest.update(part.toByteArray())
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

internal val ServerSettings.widgetOwner: String?
    get() = when {
        storage == StorageState.TEMPORARY -> null
        !canResume -> "signed-out"
        appLock -> "locked"
        else -> widgetKey(baseUrl, username, certificatePin, generation.toString())
    }

/** Callers serialize cache reads, writes and invalidations with launcher publications. */
internal class WidgetPictures(context: Context) {
    val access = WidgetCameraAccess(context)
    private val dir = File(context.noBackupFilesDir, "widget-pictures")

    private fun record(owner: String, camera: String) = AtomicFile(File(dir, widgetKey(owner, camera)))

    fun read(owner: String, camera: String): WidgetPicture? {
        val file = record(owner, camera)
        return try {
            DataInputStream(file.openRead()).use { input ->
                val time = input.readLong()
                val offline = input.readBoolean()
                val bytes = if (file.baseFile.length() <= MAX_RECORD_BYTES) input.readBytes() else byteArrayOf()
                if (bytes.isIncompleteJpeg()) null else decodeFrame(bytes)?.let { WidgetPicture(it, time, offline) }
            }
        } catch (_: IOException) {
            null
        }.also { if (it == null) file.delete() }
    }

    fun save(owner: String, camera: String, picture: WidgetPicture) {
        val file = record(owner, camera)
        val stream = file.startWrite()
        try {
            DataOutputStream(stream).apply {
                writeLong(picture.fetchedAt)
                writeBoolean(picture.offline)
            }
            if (!picture.bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, stream)) throw IOException("Thumbnail encoding failed")
            file.finishWrite(stream)
        } catch (e: IOException) {
            file.failWrite(stream)
            throw e
        }
        dir.listFiles().orEmpty().sortedByDescending { it.lastModified() }.drop(MAX_PICTURES).forEach { it.delete() }
    }

    fun visible(owner: String, camera: String): WidgetPicture? = if (access.refusal(owner, camera) == null) read(owner, camera) else null

    fun remove(owner: String, camera: String) {
        record(owner, camera).delete()
        access.release(owner, camera)
    }

    fun clear() {
        dir.deleteRecursively()
        access.clear()
    }
}
