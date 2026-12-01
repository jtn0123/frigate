package com.jtn.frigateviewer.data

import android.graphics.Bitmap
import android.util.AtomicFile
import androidx.core.graphics.scale
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.jtn.frigateviewer.widget.widgetKey
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

@Serializable
internal data class StartupGrid(val owner: String, val updatedAt: Long, val cameras: List<Camera>)

internal val gridKey = stringPreferencesKey("startup_camera_grid")
internal val ServerSettings.pictureOwner get() = widgetKey(baseUrl, username, certificatePin, generation.toString())

internal data class SavedPicture(val jpeg: ByteArray, val takenAt: Long, val offline: Boolean)

/** The grid and its pictures share the settings store's session retirement lock. */
internal class StartupCache(
    private val preferences: DataStore<Preferences>,
    private val lock: Mutex,
    private val io: CoroutineDispatcher,
    private val isCurrent: suspend (ServerSettings, Preferences) -> Boolean,
) {
    var directory: File? = null
    private var files = emptySet<String>()

    suspend fun restore(session: ServerSettings): StartupGrid? = access(null) {
        val p = preferences.data.first()
        if (!isCurrent(session, p)) return@access null
        val grid = p[gridKey]?.let {
            try {
                Json.decodeFromString<StartupGrid>(it)
            } catch (_: SerializationException) {
                null
            }
        }
        val current = grid?.takeIf { it.owner == session.pictureOwner }
        allow(session, current)
        current
    }

    suspend fun save(session: ServerSettings, grid: StartupGrid?) = access(Unit) {
        preferences.edit { p ->
            if (isCurrent(session, p)) {
                if (grid == null) p.remove(gridKey) else p[gridKey] = Json.encodeToString(grid)
                allow(session, grid)
            }
        }
    }

    private fun allow(session: ServerSettings, grid: StartupGrid?) {
        val owner = session.pictureOwner
        files = grid?.cameras.orEmpty().filter { it.enabled }.mapTo(mutableSetOf()) { widgetKey(owner, it.name) }
        directory?.listFiles()?.filter { it.name !in files }?.forEach { it.delete() }
    }

    /** Caller already holds the session retirement lock. */
    suspend fun retire() = withContext(io) {
        files = emptySet()
        directory?.deleteRecursively()
        Unit
    }

    fun pictures(session: ServerSettings) = directory?.let { SessionPictures(session.pictureOwner, this) }

    suspend fun readPicture(key: String): SavedPicture? = access(null) {
        val file = file(key) ?: return@access null
        DataInputStream(file.openRead()).use {
            val time = it.readLong()
            val offline = it.readBoolean()
            if (file.baseFile.length() > MAX_RECORD_BYTES) null else SavedPicture(it.readBytes(), time, offline)
        }
    }

    suspend fun forget(key: String) = access(Unit) { file(key)?.delete() }

    suspend fun savePicture(key: String, bitmap: Bitmap, time: Long, offline: Boolean) = access(Unit) {
        val file = file(key) ?: return@access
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

    private fun file(key: String) = directory?.takeIf { key in files }?.let { AtomicFile(File(it, key)) }

    private suspend fun <T> access(fallback: T, action: suspend () -> T): T = lock.withLock {
        try {
            withContext(io) { action() }
        } catch (_: IOException) {
            fallback
        }
    }

    private companion object {
        const val MAX_RECORD_BYTES = 512_000L
        const val MAX_EDGE = 400
        const val JPEG_QUALITY = 75
    }
}

/** A late frame from an old screen can only address its original session's files. */
internal class SessionPictures(private val owner: String, private val cache: StartupCache) {
    suspend fun read(camera: String) = cache.readPicture(widgetKey(owner, camera))
    suspend fun save(camera: String, bitmap: Bitmap, time: Long, offline: Boolean) =
        cache.savePicture(widgetKey(owner, camera), bitmap, time, offline)

    suspend fun forget(camera: String) = cache.forget(widgetKey(owner, camera))
}
