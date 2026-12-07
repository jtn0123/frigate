package com.jtn.frigateviewer.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteFullException
import android.net.Uri
import android.provider.MediaStore
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.io.OutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Where clips and snapshots go on the phone; an interface so tests need no media store. */
interface MediaFiles {
    /** Saves a video to Movies/Frigate, where the gallery finds it, and returns its `content://` URI. */
    suspend fun saveVideo(name: String, write: suspend (OutputStream) -> Unit): String

    /** Reuses the published copy for this recorder and export when available. */
    suspend fun saveExport(key: String, name: String, write: suspend (OutputStream) -> Unit): String = saveVideo(name, write)

    /** Returns the published MediaStore URI for [key], or null if missing, pending, or trashed. */
    suspend fun savedExport(key: String): String? = null

    /** Emits whenever MediaStore external videos change so screens can refresh saved copies. */
    fun exportChanges(): Flow<Unit> = emptyFlow()

    /** Saves the selected JPEG to Pictures/Frigate. */
    suspend fun savePicture(name: String, write: suspend (OutputStream) -> Unit): String

    /** Puts [bytes] where other apps can be handed them to share, and returns its `content://` URI. */
    suspend fun shareable(name: String, bytes: ByteArray): String

    /** Deletes what the app cached from the server: event thumbnails, and the snapshot last shared. */
    suspend fun clearCaches() {}
}

class AndroidMediaFiles(private val context: Context) : MediaFiles {
    private val copies = ExportCopies(context)

    override fun exportChanges() = copies.changes()

    override suspend fun savedExport(key: String) = copies.published(key)

    override suspend fun saveExport(key: String, name: String, write: suspend (OutputStream) -> Unit): String =
        exportLocks[Math.floorMod(key.hashCode(), exportLocks.size)].withLock {
            copies.published(key) ?: save(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, name, "video/mp4", "Movies/Frigate", write, key)
        }

    override suspend fun saveVideo(name: String, write: suspend (OutputStream) -> Unit): String =
        save(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, name, "video/mp4", "Movies/Frigate", write)

    override suspend fun savePicture(name: String, write: suspend (OutputStream) -> Unit): String =
        save(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, name, "image/jpeg", "Pictures/Frigate", write)

    private suspend fun save(
        collection: Uri,
        name: String,
        type: String,
        directory: String,
        write: suspend (OutputStream) -> Unit,
        copyKey: String? = null,
    ): String = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, type)
            put(MediaStore.MediaColumns.RELATIVE_PATH, directory)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri =
            mediaOperation(AppIssue.MEDIA_CREATE) { resolver.insert(collection, values) } ?: throw AppIOException(AppIssue.MEDIA_CREATE)
        var published = false
        try {
            copyKey?.let { copies.remember(it, uri.toString()) }
            val stream =
                mediaOperation(AppIssue.MEDIA_WRITE) { resolver.openOutputStream(uri) } ?: throw AppIOException(AppIssue.MEDIA_WRITE)
            MediaOutput(stream).use { write(it) }
            ensureActive()
            val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            val updated = mediaOperation(AppIssue.MEDIA_PUBLISH) { resolver.update(uri, done, null, null) }
            if (updated != 1) {
                throw AppIOException(AppIssue.MEDIA_PUBLISH)
            }
            published = true
            uri.toString()
        } finally {
            if (!published) resolver.delete(uri, null, null)
        }
    }

    override suspend fun shareable(name: String, bytes: ByteArray): String = withContext(Dispatchers.IO) {
        // Only the latest share is kept; the cache is cleared rather than growing.
        val dir = File(context.cacheDir, SHARED_DIR).apply {
            deleteRecursively()
            mkdirs()
        }
        val file = File(dir, name).apply { writeBytes(bytes) }
        FileProvider.getUriForFile(context, "${context.packageName}.files", file).toString()
    }

    override suspend fun clearCaches() {
        withContext(Dispatchers.IO) {
            listOf(SHARED_DIR, IMAGE_CACHE_DIR).forEach { File(context.cacheDir, it).deleteRecursively() }
        }
    }

    private companion object {
        // A Review save and a Saved clips download can reach the same export from different workers.
        const val EXPORT_LOCK_COUNT = 32
        val exportLocks = Array(EXPORT_LOCK_COUNT) { Mutex() }
        const val SHARED_DIR = "shared"

        /** Where Coil keeps its disk cache by default; the app turns it off, but earlier versions used it. */
        const val IMAGE_CACHE_DIR = "image_cache"
    }
}

/** Classify only the local writes. Reading a download can fail inside the same save. */
internal class MediaOutput(private val stream: OutputStream) : OutputStream() {
    override fun write(b: Int) = mediaOperation(AppIssue.MEDIA_WRITE) { stream.write(b) }

    override fun write(b: ByteArray, off: Int, len: Int) = mediaOperation(AppIssue.MEDIA_WRITE) { stream.write(b, off, len) }

    override fun flush() = mediaOperation(AppIssue.MEDIA_WRITE) { stream.flush() }

    override fun close() = mediaOperation(AppIssue.MEDIA_WRITE) { stream.close() }
}

private inline fun <T> mediaOperation(issue: AppIssue, block: () -> T): T = try {
    block()
} catch (e: IOException) {
    throw AppIOException(issue, e)
} catch (e: SQLiteFullException) {
    throw AppIOException(issue, e)
}
