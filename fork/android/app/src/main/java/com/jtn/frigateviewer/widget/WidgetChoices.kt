package com.jtn.frigateviewer.widget

import android.content.Context
import androidx.core.content.edit

/** The chosen cameras survive launcher and process restarts; revisions reject superseded fetches. */
class WidgetChoices(private val context: Context) {
    private val prefs = context.getSharedPreferences("widgets", Context.MODE_PRIVATE)
    internal val owner get() = prefs.getString("owner", null)
    internal val epoch get() = prefs.getLong("epoch", 0)
    internal fun revision(id: Int) = prefs.getLong("revision_$id", 0)

    internal val awaitingStorage get() = prefs.getBoolean("awaiting_storage", false)

    /** An unknown owner hides every widget and retires outstanding work, preserving the last verified owner's files. */
    internal fun updateOwner(next: String?): Boolean {
        val paused = next == null
        if (paused == awaitingStorage && (paused || next == owner)) return false
        if (next != null && next != owner) WidgetPictures(context).clear()
        lastDisplay.clear()
        prefs.edit {
            putBoolean("awaiting_storage", paused)
            if (next != null) putString("owner", next)
            putLong("epoch", epoch + 1)
            prefs.all.keys.filter { it.startsWith("updated_") || it.startsWith("attempt_") }.forEach(::remove)
        }
        return true
    }

    internal fun attemptedRecently(id: Int, now: Long = System.currentTimeMillis()): Boolean =
        prefs.contains("attempt_$id") && now - prefs.getLong("attempt_$id", 0) in 0 until CameraWidget.FRESH_MS

    internal fun markAttempt(id: Int, now: Long = System.currentTimeMillis()) = prefs.edit { putLong("attempt_$id", now) }

    internal fun hasPublished(id: Int) = prefs.contains("updated_$id")

    fun updatedWithin(id: Int, ms: Long, now: Long = System.currentTimeMillis()): Boolean =
        prefs.contains("updated_$id") && now - prefs.getLong("updated_$id", 0) in 0 until ms

    fun markUpdated(id: Int, now: Long = System.currentTimeMillis()) {
        prefs.edit { putLong("updated_$id", now) }
    }

    operator fun get(id: Int): WidgetChoice? {
        val camera = prefs.getString("camera_$id", null) ?: return null
        return WidgetChoice(camera, prefs.getString("label_$id", null) ?: camera)
    }

    operator fun set(id: Int, choice: WidgetChoice) = synchronized(lock) {
        forget(intArrayOf(id))
        prefs.edit { putString("camera_$id", choice.camera).putString("label_$id", choice.label) }
    }

    internal fun invalidate(id: Int) {
        lastDisplay.remove(id)
        prefs.edit {
            remove("updated_$id")
            putLong("revision_$id", revision(id) + 1)
        }
    }

    fun forget(ids: IntArray) = synchronized(lock) {
        ids.forEach { id ->
            val camera = get(id)?.camera
            invalidate(id)
            prefs.edit {
                remove("camera_$id")
                remove("label_$id")
                remove("boot_$id")
                remove("attempt_$id")
            }
            if (camera != null && prefs.all.none { (key, value) -> key.startsWith("camera_") && value == camera }) {
                owner?.let { WidgetPictures(context).remove(it, camera) }
            }
        }
    }

    internal companion object {
        val lock = Any()

        // Only presentation metadata. Each replay reads the current owner's permitted picture from disk.
        val lastDisplay = mutableMapOf<Int, WidgetContent>()
    }
}
