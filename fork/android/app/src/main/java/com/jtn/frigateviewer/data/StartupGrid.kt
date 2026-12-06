package com.jtn.frigateviewer.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.jtn.frigateviewer.widget.widgetKey
import java.io.IOException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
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

/** The settings lock serializes roster changes. Picture IO uses a separate lock. */
internal class StartupCache(
    private val preferences: DataStore<Preferences>,
    private val lock: Mutex,
    private val io: CoroutineDispatcher,
    private val current: suspend (Preferences) -> ServerSettings,
) {
    val frames = StartupPictureFiles(io)

    suspend fun sweepUnavailable(settings: Flow<ServerSettings>) = lock.withLock {
        val current = settings.first()
        if (!current.canResume || current.appLock) frames.retire()
    }

    suspend fun restore(session: ServerSettings): StartupGrid? = access(null) {
        val p = preferences.data.first()
        val stored = current(p)
        if (!stored.canResume || !session.sameSession(stored)) return@access null
        restoreAccess(stored, p)
    }

    suspend fun restoreAccess(session: ServerSettings, p: Preferences): StartupGrid? {
        val current = gridFor(session, p)
        frames.allow(session, current)
        return current
    }

    /** The last confirmed label for this account, without reading or changing picture files. */
    suspend fun cameraLabel(session: ServerSettings, camera: String): String? = access(null) {
        gridFor(session, preferences.data.first())?.cameras?.find { it.name == camera }?.label
    }

    private fun gridFor(session: ServerSettings, p: Preferences): StartupGrid? {
        val grid = p[gridKey]?.let {
            try {
                Json.decodeFromString<StartupGrid>(it)
            } catch (_: SerializationException) {
                null
            }
        }
        return grid?.takeIf { it.owner == session.pictureOwner }
    }

    suspend fun save(session: ServerSettings, grid: StartupGrid?) = access(Unit) {
        preferences.edit { p ->
            val stored = current(p)
            if (stored.canResume && session.sameSession(stored)) {
                if (grid == null) p.remove(gridKey) else p[gridKey] = Json.encodeToString(grid)
                frames.allow(stored, grid)
            }
        }
    }

    private suspend fun <T> access(fallback: T, action: suspend () -> T): T = lock.withLock {
        try {
            withContext(io) { action() }
        } catch (_: IOException) {
            fallback
        }
    }
}
