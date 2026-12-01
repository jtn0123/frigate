package com.jtn.frigateviewer.widget

import android.graphics.Bitmap
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.ServerSettings
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap

internal suspend fun FrigateApi.widgetContents(
    choices: List<WidgetChoice>,
    settings: ServerSettings,
    timeoutMs: Long = UPDATE_TIMEOUT_MS,
): List<WidgetContent> {
    val completed = ConcurrentHashMap<String, WidgetContent>()
    widgetContents(choices, settings, timeoutMs) { camera, frame -> completed[camera] = frame }
    return choices.map { completed.getValue(it.camera) }
}

internal fun jpegBytes(width: Int = 16, height: Int = 9): ByteArray = ByteArrayOutputStream().also {
    Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
        compress(Bitmap.CompressFormat.JPEG, 80, it)
        recycle()
    }
}.toByteArray()
