package com.jtn.frigateviewer.data

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

private const val SAVED_CLIP_LIMIT = 100

/** The newest exports, newest first; Frigate's Exports page lists them all. */
internal suspend fun FrigateApi.exports(): List<ExportInfo> =
    getJson(url("api/exports").newBuilder().addQueryParameter("limit", SAVED_CLIP_LIMIT.toString()).build())

/** Failed jobs lose their database row. Check jobs that vanished while this screen was following them. */
internal suspend fun FrigateApi.savedExports(previous: List<ExportInfo>): List<ExportInfo> {
    val current = exports()
    val ids = current.mapTo(mutableSetOf()) { it.id }
    val failures = previous.filter { it.id !in ids && it.inProgress }.mapNotNull { missing ->
        if (exportJob(missing.id)?.failed == true) missing.copy(inProgress = false, videoPath = "", failedJob = true) else null
    }
    return (current + failures + previous.filter { it.failedJob && it.id !in ids }).sortedByDescending { it.date }
}

internal suspend fun FrigateApi.deleteExport(id: String) {
    val body = buildJsonObject { put("ids", JsonArray(listOf(JsonPrimitive(id)))) }.toString().toRequestBody(FrigateApi.JSON)
    call(Request.Builder().url(url("api/exports/delete")).post(body).build()) {}
}

/** Both playback and download use the authenticated server and its configured base path. */
internal fun FrigateApi.exportUrl(info: ExportInfo) = url(info.videoPath.removePrefix("/media/frigate/").trimStart('/'))
