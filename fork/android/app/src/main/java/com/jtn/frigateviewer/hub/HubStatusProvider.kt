package com.jtn.frigateviewer.hub

import android.content.ContentProvider
import android.content.ContentValues
import android.content.res.Resources
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.text.format.DateFormat
import com.jtn.frigateviewer.container
import kotlinx.coroutines.runBlocking

/**
 * Tells the Hub about new alerts, in one row: `level`, `text` and `as_of_ms`. Read-only, and only
 * for the Hub ([HubApp]). It asks the server on the binder thread the Hub's query runs on.
 */
class HubStatusProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        val app = checkNotNull(context)
        if (!HubApp.isHub(app.packageManager, callingPackage)) throw SecurityException("Only the Hub may read this")
        return runBlocking { app.container.hubStatus(DateFormat.is24HourFormat(app)) }.row(app.resources)
    }

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri = readOnly()

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = readOnly()

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = readOnly()

    private fun readOnly(): Nothing = throw UnsupportedOperationException("Read-only")
}

/** This status as the one row the Hub reads, true as of [now]. */
internal fun HubStatus.row(resources: Resources, now: Long = System.currentTimeMillis()): Cursor =
    MatrixCursor(arrayOf("level", "text", "as_of_ms"), 1).apply {
        addRow(arrayOf<Any?>(level.name.lowercase(), text.resolve(resources), now))
    }
