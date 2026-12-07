package com.jtn.frigateviewer.data

import com.jtn.frigateviewer.data.FrigateApi.Companion.JSON
import com.jtn.frigateviewer.data.FrigateApi.Companion.REVIEW_LIMIT
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * The review items of the last [hours], newest first. `/api/review` lists alerts
 * before detections, so a full mixed response needs a second read for detections.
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
    return newestReviews(reviewUrl(severity, camera, since, reviewed), limit).items
}

internal data class ReviewPage(
    val items: List<ReviewItem>,
    val serverOffsetMs: Long?,
    val unreadBefore: Map<String, Double> = emptyMap(),
    val continuation: ReviewContinuation? = null,
)

/** Omitting [after] lets Frigate select its own 24-hour window, even on the first request. */
internal suspend fun FrigateApi.reviewPage(
    limit: Int,
    after: Long? = null,
    severity: Severity = Severity.ALL,
    camera: String? = null,
    labels: Set<String> = emptySet(),
    quickRead: Boolean = false,
): ReviewPage = readReviewPage(reviewUrl(severity, camera, after, labels = labels), limit, quickRead = quickRead)

/** Publish each page as it arrives. The mixed endpoint fills alerts before detections. */
internal suspend fun FrigateApi.reviewDay(
    limit: Int,
    window: DayWindow?,
    rollingAfter: () -> Long,
    onPartial: suspend (ReviewPage) -> Unit,
): ReviewPage {
    val url = dayUrl(window)
    val first = readReviewPage(url, limit)
    if (first.items.size < limit) return first
    val cursors = mutableListOf<ReviewCursor>()
    val alerts = first.items.filter { it.isAlert }
    if (alerts.size == limit) cursors += ReviewCursor(Severity.ALERT, alerts)
    cursors += ReviewCursor(Severity.DETECTION, first.items.filterNot { it.isAlert })
    onPartial(first)
    return readDayPages(url, first, ReviewContinuation(cursors, emptyList()), DAY_PAGE_LIMIT - 1, limit, rollingAfter, onPartial)
}

internal data class ReviewContinuation(val pending: List<ReviewCursor>, val refused: List<ReviewCursor>)

private fun FrigateApi.dayUrl(window: DayWindow?) = reviewUrl(after = window?.after).newBuilder().apply {
    window?.let { addQueryParameter("before", it.before.toString()) }
}.build()

internal suspend fun FrigateApi.olderReviews(
    window: DayWindow?,
    continuation: ReviewContinuation,
    limit: Int,
    rollingAfter: () -> Long,
): ReviewPage = readDayPages(dayUrl(window), ReviewPage(emptyList(), null), continuation, DAY_PAGE_LIMIT, limit, rollingAfter) {}

private suspend fun FrigateApi.readDayPages(
    url: HttpUrl,
    first: ReviewPage,
    continuation: ReviewContinuation,
    budget: Int,
    limit: Int,
    rollingAfter: () -> Long,
    onPartial: suspend (ReviewPage) -> Unit,
): ReviewPage {
    val byId = first.items.associateByTo(mutableMapOf()) { it.id }
    val cursors = continuation.pending.toMutableList()
    val refused = continuation.refused.toMutableList()
    var page = first
    repeat(budget) { index ->
        // Follow whichever severity can still have the newest unread item.
        val cursor = cursors.maxBy { it.before ?: Double.POSITIVE_INFINITY }
        val requested = limit + cursor.overlap
        // A before-only query has no lower bound. Keep the rolling day on cursor pages.
        val base = if (url.queryParameter("after") == null && cursor.before != null) {
            url.newBuilder().setQueryParameter("after", rollingAfter().toString()).build()
        } else {
            url
        }
        val older = readReviewPage(cursor.url(base), requested).items
        cursors.remove(cursor)
        if (cursor.accepts(older)) {
            older.associateByTo(byId) { it.id }
            if (older.size == requested) cursors += ReviewCursor(cursor.severity, older)
        } else {
            refused += cursor
        }
        page = withContext(Dispatchers.Default) {
            first.copy(
                items = byId.values.sortedByDescending { it.startTime },
                unreadBefore = (cursors + refused).associate { it.severity.apiValue!! to (it.before ?: Double.POSITIVE_INFINITY) },
            )
        }
        if (cursors.isEmpty()) return page
        if (index + 1 < budget) onPartial(page)
    }
    return page.copy(continuation = ReviewContinuation(cursors, refused))
}

internal const val DAY_PAGE_LIMIT = 8

/** Repeat the boundary timestamp, making room for all ties already seen plus a new page. */
internal class ReviewCursor(val severity: Severity, rows: List<ReviewItem>) {
    private val oldest = rows.lastOrNull()?.startTime
    val before = oldest?.let(Math::nextUp)
    val overlap = rows.count { it.startTime == oldest }

    fun url(base: HttpUrl): HttpUrl = base.newBuilder().setQueryParameter("severity", severity.apiValue)
        .apply { before?.let { setQueryParameter("before", it.toString()) } }.build()

    fun accepts(page: List<ReviewItem>) = page.all { it.severity == severity.apiValue && (before == null || it.startTime < before) }
}

/** The mixed response already holds the newest alerts. At the limit detections need their own page. */
internal suspend fun FrigateApi.newestReviews(url: HttpUrl, limit: Int): ReviewPage {
    val page = readReviewPage(url, limit)
    if (url.queryParameter("severity") != null || page.items.size < limit || page.items.none { it.isAlert }) return page
    val detections = readReviewPage(url.newBuilder().setQueryParameter("severity", Severity.DETECTION.apiValue).build(), limit)
    val merged = (page.items.filter { it.isAlert } + detections.items).distinctBy { it.id }.sortedByDescending { it.startTime }
    return page.copy(items = merged.take(limit))
}

private fun FrigateApi.reviewUrl(
    severity: Severity = Severity.ALL,
    camera: String? = null,
    after: Long? = null,
    reviewed: Boolean? = null,
    labels: Set<String> = emptySet(),
) =
    url("api/review").newBuilder()
        .apply { after?.let { addQueryParameter("after", it.toString()) } }
        .apply { severity.apiValue?.let { addQueryParameter("severity", it) } }
        .apply { camera?.let { addQueryParameter("cameras", it) } }
        .apply { if (labels.isNotEmpty()) addQueryParameter("labels", labels.joinToString(",")) }
        .apply { reviewed?.let { addQueryParameter("reviewed", if (it) "1" else "0") } }
        .build()

private suspend fun FrigateApi.readReviewPage(base: HttpUrl, limit: Int, quickRead: Boolean = false): ReviewPage {
    val url = base.newBuilder().setQueryParameter("limit", limit.toString()).build()
    return call(Request.Builder().url(url).build(), quickRead = quickRead) { response ->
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
