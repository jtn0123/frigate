package com.jtn.frigateviewer.ui

import android.content.Context
import androidx.core.content.edit
import com.jtn.frigateviewer.data.ServerSettings
import kotlinx.serialization.json.Json

/** Ordered camera IDs, scoped to the signed-in server and account. */
internal class LiveGridPreferences(context: Context, settings: ServerSettings) {
    private val prefs = context.getSharedPreferences("live_grid", Context.MODE_PRIVATE)
    private val key = Json.encodeToString(listOf(settings.baseUrl.trimEnd('/'), settings.username))

    fun load(): List<String> = prefs.getString(key, null)?.let { Json.decodeFromString<List<String>>(it) }.orEmpty()

    fun save(names: List<String>) {
        prefs.edit { putString(key, Json.encodeToString(names)) }
    }
}
