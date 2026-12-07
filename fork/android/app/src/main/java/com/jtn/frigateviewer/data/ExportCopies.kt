package com.jtn.frigateviewer.data

import android.content.Context
import android.database.ContentObserver
import android.os.Build
import android.provider.MediaStore
import androidx.core.net.toUri
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/** The phone copy belongs to one recorder export. Display names can collide or change. */
internal fun FrigateApi.copyKey(id: String): String = url("api/exports/$id").toString()

private val Context.clipIndex by preferencesDataStore(
    name = "saved_clip_uris",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

internal class ExportCopies(private val context: Context) {

    // Record the allocated URI before publishing so a killed worker can find its completed file on retry.
    suspend fun remember(key: String, uri: String) {
        try {
            context.clipIndex.edit { it[stringPreferencesKey(key)] = uri }
        } catch (e: IOException) {
            throw AppIOException(AppIssue.MEDIA_WRITE, e)
        }
    }

    suspend fun published(key: String): String? = withContext(Dispatchers.IO) {
        val uri = try {
            context.clipIndex.data.first()[stringPreferencesKey(key)]
        } catch (_: IOException) {
            null
        }
        uri?.takeIf { isPublished(it) }
    }

    private fun isPublished(uri: String): Boolean {
        val columns = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            arrayOf(MediaStore.MediaColumns.IS_PENDING, MediaStore.MediaColumns.IS_TRASHED)
        } else {
            arrayOf(MediaStore.MediaColumns.IS_PENDING)
        }
        return try {
            context.contentResolver.query(uri.toUri(), columns, null, null, null)?.use { row ->
                row.moveToFirst() && columns.indices.all { row.getInt(it) == 0 }
            } == true
        } catch (_: SecurityException) {
            // MediaStore no longer grants this app access to the old row.
            false
        } catch (_: IllegalArgumentException) {
            // The URI's volume or authority is no longer available.
            false
        }
    }

    fun changes() = callbackFlow {
        val observer = object : ContentObserver(null) {
            override fun onChange(selfChange: Boolean) {
                trySend(Unit)
            }
        }
        context.contentResolver.registerContentObserver(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, observer)
        trySend(Unit)
        awaitClose { context.contentResolver.unregisterContentObserver(observer) }
    }.conflate()
}
