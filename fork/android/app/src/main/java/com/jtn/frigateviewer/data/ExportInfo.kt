package com.jtn.frigateviewer.data

import com.jtn.frigateviewer.AppPattern
import java.io.IOException
import java.io.OutputStream
import java.net.HttpURLConnection.HTTP_NOT_FOUND
import kotlinx.coroutines.delay
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink

/** One entry in Frigate's Exports, from `/api/exports`. */
@Serializable
data class ExportInfo(
    val id: String,
    val name: String = "",
    val camera: String = "",
    val date: Double? = null,
    @SerialName("in_progress") val inProgress: Boolean = false,
    @SerialName("video_path") val videoPath: String = "",
    @Transient val failedJob: Boolean = false,
) {
    internal val downloadKey get() = "export/$id"
    internal val fileName get() = name.replace(AppPattern.UNSAFE_FILENAME.regex, "_").trim(' ', '.').take(120).ifEmpty { "clip" } + ".mp4"
    internal val status get() = when {
        inProgress -> ExportStatus.PREPARING
        videoPath.isBlank() -> ExportStatus.FAILED
        else -> ExportStatus.READY
    }
}

internal enum class ExportStatus { PREPARING, READY, FAILED }

/** The reply to starting an export; only what the app reads. */
@Serializable
private data class StartedExport(@SerialName("export_id") val exportId: String? = null)

/**
 * Asks Frigate to cut [camera]'s recordings from [start] to [end] (epoch
 * seconds) into one MP4, which also appears in its Exports page. Returns the
 * export's ID, to wait for with [awaitExport].
 */
suspend fun FrigateApi.startExport(camera: String, start: Long, end: Long, name: String): String {
    val body = buildJsonObject {
        put("source", "recordings")
        put("name", name)
    }.toString().toByteArray()
    // Once sent, a lost response cannot tell us whether Frigate queued the export.
    val once = object : RequestBody() {
        override fun contentType() = FrigateApi.JSON
        override fun contentLength() = body.size.toLong()
        override fun isOneShot() = true
        override fun writeTo(sink: BufferedSink) {
            sink.write(body)
        }
    }
    val request = Request.Builder().url(url("api/export/$camera/start/$start/end/$end")).post(once).build()
    val id = call(request) { frigateJson.decodeFromString<StartedExport>(it.body.string()).exportId }
    return id ?: throw ExportException(ExportIssue.NOT_STARTED)
}

/** Export [id] as Frigate has it now, from `/api/exports/<id>`; null when there is none. */
internal suspend fun FrigateApi.exportInfo(id: String): ExportInfo? = orNullIfNotFound { getJson<ExportInfo>(url("api/exports/$id")) }

/** Where export job [id] is, from `/api/jobs/export/<id>`; only what the app reads. */
@Serializable
internal data class ExportJob(
    val status: String = "",
    @SerialName("error_message") val errorMessage: String? = null,
    @SerialName("request_start_time") val start: Double? = null,
    @SerialName("request_end_time") val end: Double? = null,
) {
    val failed: Boolean get() = status == "failed" || status == "cancelled"
    val waiting: Boolean get() = status == "queued" || status == "running"
    val succeeded: Boolean get() = status == "success"
}

/**
 * Export job [id], or null when the server does not know it: an older server
 * without the route, or a job dropped a few seconds after it finished.
 */
internal suspend fun FrigateApi.exportJob(id: String): ExportJob? = orNullIfNotFound { getJson<ExportJob>(url("api/jobs/export/$id")) }

private suspend fun <T> orNullIfNotFound(read: suspend () -> T): T? = try {
    read()
} catch (e: HttpException) {
    if (e.code != HTTP_NOT_FOUND) throw e
    null
}

private fun ExportInfo.isDone() = !inProgress && videoPath.isNotEmpty()

private suspend fun FrigateApi.requireExport(id: String): ExportInfo = exportInfo(id) ?: throw ExportExpired()

/**
 * Waits for export [id] to finish, checking its job every [intervalMs], and
 * returns where to download it, read once the job is done. A job that fails,
 * or vanishes without leaving a finished export, ends the wait at once instead
 * of after [timeoutMs]. A server without job status is waited on through its
 * single-export endpoint instead. [clock] tells the time; tests pass virtual time.
 */
suspend fun FrigateApi.awaitExport(
    id: String,
    intervalMs: Long = EXPORT_POLL_MS,
    timeoutMs: Long = EXPORT_TIMEOUT_MS,
    clock: () -> Long = System::currentTimeMillis,
    resuming: Boolean = false,
): ExportInfo {
    val deadline = clock() + timeoutMs
    var jobSeen = false
    while (clock() < deadline) {
        val job = exportJob(id)
        when {
            job == null && !jobSeen -> {
                val info = if (resuming) requireExport(id) else exportInfo(id)
                if (info != null && info.isDone()) return info
            }
            // A finished job is dropped a few seconds after it ends, so its export says how it went.
            job == null || job.succeeded -> return finishedExport(id)
            job.failed -> throw ExportException(ExportIssue.FAILED, job.errorMessage?.displayReason())
        }
        jobSeen = jobSeen || job != null
        delay(intervalMs)
    }
    throw ExportException(ExportIssue.TIMED_OUT)
}

/** Export [id], read once its job has ended; one that is not there, or not finished, did not work. */
internal suspend fun FrigateApi.finishedExport(id: String, missing: ExportIssue = ExportIssue.STOPPED): ExportInfo {
    val info = exportInfo(id) ?: throw ExportExpired(missing)
    return info.takeIf { it.isDone() } ?: throw ExportException(ExportIssue.STOPPED)
}

enum class ExportIssue { NOT_STARTED, STOPPED, TIMED_OUT, FAILED, UNCONFIRMED, UNAVAILABLE }

internal open class ExportException(issue: ExportIssue, reason: String? = null) : IOException(issue.name) {
    val failure = Failure.Export(issue, reason)
}

internal class ExportExpired(issue: ExportIssue = ExportIssue.STOPPED) : ExportException(issue)

/** Copies a finished export into [out]. Frigate serves exports from `/exports/`, not their path on disk. */
suspend fun FrigateApi.downloadExport(info: ExportInfo, out: OutputStream) {
    call(Request.Builder().url(exportUrl(info)).build()) { response -> response.body.byteStream().use { it.copyTo(out) } }
}

/**
 * A JPEG of [item]: the snapshot of its first tracked object, or else the
 * recorded frame from when it began.
 */
suspend fun FrigateApi.reviewSnapshot(item: ReviewItem): ByteArray {
    val event = item.data.detections.firstOrNull()
    val path = if (event != null) {
        "api/events/$event/snapshot.jpg"
    } else {
        "api/${item.camera}/recordings/${item.startTime + 1}/snapshot.jpg"
    }
    return call(Request.Builder().url(url(path)).build()) { it.body.bytes() }
}

internal const val EXPORT_POLL_MS = 2_000L
internal const val EXPORT_TIMEOUT_MS = 10 * 60_000L
