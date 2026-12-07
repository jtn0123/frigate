package com.jtn.frigateviewer.data

import java.io.EOFException
import java.io.IOException
import okhttp3.Request
import okhttp3.ResponseBody

/* Addresses of the server's pictures and video, for the players and image loader. */

/** Review thumbnails are served from the clips directory nginx exposes. */
fun FrigateApi.thumbnailUrl(item: ReviewItem): String =
    url(item.thumbPath.removePrefix("/media/frigate/").trimStart('/')).toString()

/** HLS playlist of recordings for a time range (epoch seconds). */
fun FrigateApi.vodUrl(camera: String, start: Long, end: Long): String =
    url("vod/$camera/start/$start/end/$end/index.m3u8").toString()

fun FrigateApi.reviewVodUrl(item: ReviewItem, paddingSeconds: Long = 5): String {
    val end = item.endTime ?: (System.currentTimeMillis() / 1000.0)
    return vodUrl(item.camera, item.startTime.toLong() - paddingSeconds, end.toLong() + paddingSeconds)
}

/**
 * go2rtc's MSE WebSocket, proxied and authenticated by Frigate's nginx at
 * the same path the web UI and the Home Assistant card use.
 */
fun FrigateApi.liveUrl(stream: String): String {
    val url = base.newBuilder().addPathSegments("live/mse/api/ws").addQueryParameter("src", stream).build()
    return url.toString().replaceFirst("http", "ws")
}

/** The server can send a saved preview when its camera stops producing frames. */
class SnapshotReply(val bytes: ByteArray, val offline: Boolean, val placeholder: Boolean)

internal class SnapshotLoginRedirect : IOException()
internal class SnapshotTooLargeException : IOException("Snapshot too large")

/** Bound even chunked responses and responses transparently decompressed by OkHttp. */
private const val MAX_SNAPSHOT_BYTES = 8L * 1024 * 1024

suspend fun FrigateApi.snapshot(
    camera: String,
    height: Int,
    includePlaceholder: Boolean = true,
    quickRead: Boolean = false,
): SnapshotReply {
    val address = base.newBuilder().addPathSegment("api").addPathSegment(camera).addPathSegment("latest.jpg")
        .addQueryParameter("height", height.toString())
        .addQueryParameter("cache", System.currentTimeMillis().toString())
        .build()
    return call(Request.Builder().url(address).build(), quickRead = quickRead) { response ->
        if (response.priorResponse != null &&
            (response.body.contentType()?.subtype == "html" || "login" in response.request.url.pathSegments)
        ) {
            throw SnapshotLoginRedirect()
        }
        val placeholder = response.header("X-Frigate-Placeholder") != null
        val offline = placeholder || response.header("X-Frigate-Offline") != null
        val bytes = if (placeholder && !includePlaceholder) byteArrayOf() else response.body.snapshotBytes()
        SnapshotReply(bytes, offline, placeholder)
    }
}

internal fun ResponseBody.snapshotBytes(): ByteArray {
    val source = source()
    if (source.request(MAX_SNAPSHOT_BYTES + 1)) throw SnapshotTooLargeException()
    val bytes = source.readByteArray()
    if (bytes.isIncompleteJpeg()) throw EOFException("Incomplete snapshot")
    return bytes
}

private const val JPEG_MARKER: Byte = -1
private const val JPEG_START: Byte = -40
private const val JPEG_END: Byte = -39

/** A decoder may return pixels for a partial JPEG. Require the end marker, allowing padding after it. */
internal fun ByteArray.isIncompleteJpeg(): Boolean {
    if (size < 2 || this[0] != JPEG_MARKER || this[1] != JPEG_START) return false
    for (i in lastIndex downTo 1) {
        if (this[i] == JPEG_END && this[i - 1] == JPEG_MARKER) return false
    }
    return true
}
