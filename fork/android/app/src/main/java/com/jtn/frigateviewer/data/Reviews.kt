package com.jtn.frigateviewer.data

import com.jtn.frigateviewer.data.FrigateApi.Companion.JSON
import com.jtn.frigateviewer.data.FrigateApi.Companion.REVIEW_LIMIT
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * The review items of the last [hours], newest first. `/api/review` lists alerts
 * before detections (so its limit keeps alerts), which this undoes for the day lists.
 * With [after] (epoch seconds), only items still going on or ended after it.
 * With [reviewed] set, only the items the user has (true) or has not (false) reviewed.
 */
suspend fun FrigateApi.reviews(
    severity: Severity = Severity.ALL,
    camera: String? = null,
    hours: Int = 24,
    limit: Int = REVIEW_LIMIT,
    after: Long? = null,
    reviewed: Boolean? = null,
): List<ReviewItem> {
    val since = after ?: (Instant.now().minus(hours.toLong(), ChronoUnit.HOURS).epochSecond)
    return reviewPage(severity, camera, limit, since, reviewed).items
}

internal data class ReviewPage(val items: List<ReviewItem>, val serverOffsetMs: Long?)

/** Omitting [after] lets Frigate select its own 24-hour window, even on the first request. */
internal suspend fun FrigateApi.reviewPage(
    severity: Severity = Severity.ALL,
    camera: String? = null,
    limit: Int,
    after: Long? = null,
    reviewed: Boolean? = null,
    labels: Set<String> = emptySet(),
): ReviewPage {
    val url = base.newBuilder().addPathSegments("api/review")
        .addQueryParameter("limit", limit.toString())
        .apply { after?.let { addQueryParameter("after", it.toString()) } }
        .apply { severity.apiValue?.let { addQueryParameter("severity", it) } }
        .apply { camera?.let { addQueryParameter("cameras", it) } }
        .apply { if (labels.isNotEmpty()) addQueryParameter("labels", labels.joinToString(",")) }
        .apply { reviewed?.let { addQueryParameter("reviewed", if (it) "1" else "0") } }
        .build()
    return call(Request.Builder().url(url).build()) { response ->
        val offset = response.headers.getDate("Date")?.time?.minus(response.receivedResponseAtMillis)
        ReviewPage(json.decodeFromString<List<ReviewItem>>(response.body.string()).sortedByDescending { it.startTime }, offset)
    }
}

/** How much motion [camera] saw in each [scaleSeconds] slice between [after] and [before] (epoch seconds). */
suspend fun FrigateApi.motionActivity(camera: String, after: Long, before: Long, scaleSeconds: Int): List<MotionBucket> {
    val url = base.newBuilder().addPathSegments("api/review/activity/motion")
        .addQueryParameter("cameras", camera)
        .addQueryParameter("after", after.toString())
        .addQueryParameter("before", before.toString())
        .addQueryParameter("scale", scaleSeconds.toString())
        .build()
    return getJson(url)
}

/** Marks [ids] reviewed, or unreviewed again with [reviewed] false. */
suspend fun FrigateApi.markReviewed(ids: List<String>, reviewed: Boolean = true) {
    if (ids.isEmpty()) return
    val body = buildJsonObject {
        put("ids", buildJsonArray { ids.forEach { add(it) } })
        put("reviewed", reviewed)
    }.toString().toRequestBody(JSON)
    call(Request.Builder().url(url("api/reviews/viewed")).post(body).build()) { }
}
