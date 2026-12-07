package com.jtn.frigateviewer.data

/**
 * A review item's clip to save: [camera]'s recordings from [start] to [end]
 * (epoch seconds), saved as "[name].mp4". An [existingExportId] downloads that saved export directly.
 */
data class ClipRequest(
    val itemId: String,
    val camera: String,
    val start: Long,
    val end: Long,
    val name: String,
    val existingExportId: String? = null,
    val cameraLabel: String = camera,
    val sharing: Boolean = false,
)

/** Whole seconds are what the server puts in the export job. */
data class ClipRange(val start: Long, val end: Long) {
    val valid get() = start >= 0 && start < end && end - start <= MAX_DURATION_SECONDS

    companion object {
        const val MAX_DURATION_SECONDS = 3_600L
    }
}

/**
 * Saves [request]'s clip to [media] and returns where: has Frigate export it,
 * unless [exportId] says it already started (as before the work was stopped
 * and started again), waits for it, and downloads it. [onPosting] is told
 * before the export is asked for, and [onNotSent] once it is certain that the
 * recorder did not accept it. [onStarted] is told the new export's ID, and [onDownloading] when
 * the download begins.
 */
suspend fun FrigateApi.saveClip(
    media: MediaFiles,
    request: ClipRequest,
    exportId: String? = null,
    onPosting: suspend () -> Unit = {},
    onNotSent: suspend () -> Unit = {},
    onStarted: suspend (String) -> Unit = {},
    onDownloading: suspend () -> Unit = {},
): String {
    val existing = request.existingExportId
    if (existing != null) media.savedExport(copyKey(existing))?.let { return it }
    val info = if (existing != null) {
        request.readExport { finishedExport(existing, missing = ExportIssue.UNAVAILABLE) }
    } else {
        val id = exportId ?: startClipExport(request, onPosting, onNotSent).also { onStarted(it) }
        awaitExport(id, resuming = exportId != null)
    }
    onDownloading()
    val name = if (existing != null) info.fileName else "${request.name}.mp4"
    return media.saveExport(copyKey(info.id), name) { out ->
        request.readExport { downloadExport(info, out) }
    }
}

private inline fun <T> ClipRequest.readExport(read: () -> T): T = try {
    read()
} catch (e: HttpException) {
    if (e.code != java.net.HttpURLConnection.HTTP_NOT_FOUND && e.code != java.net.HttpURLConnection.HTTP_GONE) throw e
    throw ExportExpired(if (existingExportId == null) ExportIssue.STOPPED else ExportIssue.UNAVAILABLE)
}

private suspend fun FrigateApi.startClipExport(
    request: ClipRequest,
    onPosting: suspend () -> Unit,
    onNotSent: suspend () -> Unit,
): String {
    onPosting()
    return try {
        startExport(request.camera, request.start, request.end, request.name)
    } catch (e: java.io.IOException) {
        // Only the recorder's explicit pre-enqueue rejection makes this 503 safe to repeat.
        val queueRejected = e is HttpException && e.code == java.net.HttpURLConnection.HTTP_UNAVAILABLE &&
            e.reason == "Export queue is full. Try again once current exports finish."
        if (queueRejected || e.neverSent()) onNotSent()
        throw e
    }
}

/** Whether [this] failed before the request could reach the server, so asking again cannot duplicate it. */
internal fun Throwable.neverSent(): Boolean = generateSequence(this) { it.cause }.any {
    it is java.net.ConnectException || it is java.net.UnknownHostException || it is java.net.NoRouteToHostException
}

/** Frigate dates exports by recording start. A retained job confirms the end of the requested clip. */
internal suspend fun FrigateApi.recoverExport(request: ClipRequest): String? {
    val list = url("api/exports").newBuilder().addQueryParameter("cameras", request.camera)
        .addQueryParameter("start_date", request.start.toString()).addQueryParameter("end_date", request.start.toString()).build()
    val candidates = getJson<List<ExportInfo>>(list).filter {
        it.camera == request.camera && it.name == request.name && it.date == request.start.toDouble()
    }
    return candidates.singleOrNull { candidate ->
        val job = exportJob(candidate.id)
        job?.start == request.start.toDouble() && job.end == request.end.toDouble()
    }?.id
}
