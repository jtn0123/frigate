package com.jtn.frigateviewer.data

import java.io.IOException
import okhttp3.Request

/** A full resolution recorded frame, or a smaller copy for a grid tile. */
internal fun FrigateApi.recordingFrameUrl(camera: String, time: Double, height: Int? = null): String =
    base.newBuilder().addPathSegment("api").addPathSegment(camera).addPathSegment("recordings")
        .addPathSegment(time.toBigDecimal().toPlainString()).addPathSegment("snapshot.jpg")
        .apply { height?.let { addQueryParameter("height", it.toString()) } }.build().toString()

internal suspend fun FrigateApi.recordingFrame(camera: String, time: Double): ByteArray =
    call(Request.Builder().url(recordingFrameUrl(camera, time)).build()) {
        val bytes = it.body.snapshotBytes()
        if (bytes.size < 2 || bytes[0] != JPEG_PREFIX || bytes[1] != JPEG_SOI) throw IOException("Invalid recording frame")
        bytes
    }

private const val JPEG_PREFIX: Byte = -1
private const val JPEG_SOI: Byte = -40
