package com.jtn.frigateviewer.ui

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.ReviewItem
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.Severity
import com.jtn.frigateviewer.data.map
import com.jtn.frigateviewer.data.markReviewed
import java.util.concurrent.TimeUnit
import kotlin.math.ceil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Review items from the last 24 hours. A full refresh pages through the day and the
 * filters apply locally, so switching them is instant. It holds no Android
 * types, so it is unit tested on the JVM.
 * [refresh] fetches the whole list and [refreshRecent] only what changed
 * lately; [ReviewFetches] says how the two keep it right.
 */
class ReviewStore(
    private val scope: CoroutineScope,
    private val limit: Int = FrigateApi.REVIEW_LIMIT,
    internal var clock: () -> Long = System::currentTimeMillis,
    private val recentLimit: Int = RECENT_LIMIT,
    internal val elapsed: () -> Long = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) },
    private val onMark: (Set<String>, Boolean) -> Unit = { _, _ -> },
    private val onSessionLost: (UiText?) -> Unit,
) {
    var reviews by mutableStateOf<Remote<List<ReviewItem>>>(Remote.Loading)
        private set
    internal var objectAttributes by mutableStateOf(emptySet<String>())
    var severity by mutableStateOf(Severity.ALERT)
    var cameraFilter by mutableStateOf<String?>(null)

    /** A one-time notice for the user, cleared with [messageShown]. */
    var message by mutableStateOf<ReviewNotice?>(null)
        private set

    private val all: List<ReviewItem>
        get() = (reviews as? Remote.Ready)?.value.orEmpty()

    internal val calendar = ReviewCalendar(scope, limit, recentLimit, { clock() }, elapsed, onSessionLost) { marking }
    internal val recordingDays = ReviewRecordingDays(scope, elapsed, onSessionLost)
    internal val listFetches get() = if (!calendar.bounded) fetches else calendar.history
    val listReviews get() = if (!calendar.bounded) reviews else calendar.historical
    private val dayRows get() = (listReviews as? Remote.Ready)?.value.orEmpty()

    val filtered by derivedStateOf {
        dayRows.filter { item ->
            (severity.apiValue == null || item.severity == severity.apiValue) &&
                (cameraFilter == null || item.camera == cameraFilter)
        }
    }

    val unreviewedAlerts by derivedStateOf { all.count { it.isAlert && !it.reviewed } }

    /** Only part of the day is available, so counts are lower bounds. */
    val capped get() = fetches.capped

    /** Each camera's items, newest first, worked out once per change of the list rather than once per reader. */
    private val byCamera by derivedStateOf { all.groupBy { it.camera } }

    /**
     * What the Review tab counts, worked out once per change of the list or the filters
     * rather than each time the tab is drawn again, as when its relative times move on.
     */
    val counts by derivedStateOf {
        val inScope = cameraFilter?.let { camera -> dayRows.filter { it.camera == camera } } ?: dayRows
        ReviewCounts.of(inScope, filtered)
    }

    /** Unreviewed alerts on the chosen camera (or all cameras) in the active day. */
    internal val unreviewedScopeAlerts by derivedStateOf {
        val inScope = cameraFilter?.let { camera -> dayRows.filter { it.camera == camera } } ?: dayRows
        inScope.count { it.isAlert && !it.reviewed }
    }

    /** Unreviewed alerts across all cameras in the active day. */
    internal val unreviewedDayAlerts by derivedStateOf { dayRows.count { it.isAlert && !it.reviewed } }

    /**
     * What each camera's tile shows. A change to one camera's items leaves the
     * others' summaries equal, so their tiles are not drawn again.
     */
    val summaries by derivedStateOf { byCamera.mapValues { (_, items) -> CameraSummary.of(items) } }

    fun byId(id: String): ReviewItem? =
        (calendar.historical as? Remote.Ready)?.value?.firstOrNull { it.id == id } ?: all.firstOrNull { it.id == id }

    fun forCamera(camera: String): List<ReviewItem> = byCamera[camera].orEmpty()

    /** Marks sent to the server and not yet answered: a fetch meanwhile may still have the old state. */
    private val writes = ReviewMarkWrites(scope)
    private val marking get() = writes.pending
    internal val pendingMarks: Set<String> get() = marking.keys

    // A live update can arrive after the server sampled an in-flight full response.
    private val marksDuringRefresh = mutableMapOf<String, Boolean>()
    private val pushedDuringRefresh = mutableMapOf<String, ReviewItem>()

    private var expiryDuringRefresh: Double? = null
    private var lastLiveAt by mutableStateOf<Long?>(null)

    internal val fetches = ReviewFetches(
        scope,
        limit = limit,
        recentLimit = recentLimit,
        clock = { clock() },
        elapsed = elapsed,
        onSessionLost = onSessionLost,
        held = { reviews },
        show = { result, finished ->
            if (result is Remote.Failed) calendar.denied(result)
            val cutoff = serverNow / 1000.0 - REVIEW_DAY_SECONDS
            reviews = result.map { list ->
                val current = expiryDuringRefresh?.let { list.activeAfter(it) } ?: list
                current.withPushes(pushedDuringRefresh) {
                    it.endTime == null || it.endTime > cutoff
                }.withMarks(marksDuringRefresh).withMarks(marking)
            }
            if (finished) {
                expiryDuringRefresh = null
                pushedDuringRefresh.clear()
                marksDuringRefresh.clear()
            }
        },
    )

    init {
        calendar.history.status.outageSignal = { fetches.status.outageSignal() }
    }

    private val serverNow: Long get() = fetches.serverNow()

    val pageLimitNotice get() = fetches.limitNotice

    val cachedAt get() = fetches.status.cachedAt

    internal val listCachedAt: Long?
        get() = if (!calendar.bounded) {
            fetches.status.cachedAt?.let { fetched -> lastLiveAt?.let { maxOf(fetched, it) } ?: fetched }
        } else {
            calendar.history.status.cachedAt
        }

    /** Most recent successful sync or live push for the active list, even before a list fetch fails. */
    internal val lastSyncedAt: Long?
        get() = if (!calendar.bounded) {
            listOfNotNull(fetches.lastSucceededAt, lastLiveAt).maxOrNull()
        } else {
            calendar.history.lastSucceededAt
        }

    /** Only a complete, current list can confirm an empty camera. */
    val activityNotice: UiText? get() = activityNotice(reviews, fetches, serverUnreachable = false)
    internal val listNotice get() = activityNotice(listReviews, listFetches, serverUnreachable = false)

    internal val nextExpiryElapsed: Long?
        get() {
            val now = elapsed()
            val offset = fetches.serverNow(now) - now
            return all.asSequence().mapNotNull { it.endTime }
                .map { ceil((it + REVIEW_DAY_SECONDS) * 1000).toLong() - offset }
                .filter { it > now }.minOrNull()
        }

    /** Frigate includes ongoing items and those whose end is inside the window. */
    fun expire() {
        val cutoff = serverNow / 1000.0 - REVIEW_DAY_SECONDS
        if (refreshing) expiryDuringRefresh = cutoff
        reviews = reviews.map { it.activeAfter(cutoff) }
    }

    val refreshing: Boolean get() = fetches.refreshing

    /** Forgets the list and its filters and stops a refresh still running, for a new session. */
    fun reset(defaultSeverity: Severity = Severity.ALERT) {
        fetches.reset()
        recordingDays.clear()
        calendar.reset()
        expiryDuringRefresh = null
        lastLiveAt = null
        writes.clear()
        message = null
        marksDuringRefresh.clear()
        pushedDuringRefresh.clear()
        reviews = Remote.Loading
        // Another server may not have the camera, and a new sign-in starts from the defaults.
        objectAttributes = emptySet()
        severity = defaultSeverity
        cameraFilter = null
    }

    /** Fetches the whole list; null when a whole fetch is already running. */
    fun refresh(api: FrigateApi): Job? = fetches.refresh(api)

    /** Catches up with what changed lately; see [ReviewFetches.refreshRecent]. */
    fun refreshRecent(api: FrigateApi): Job? = fetches.refreshRecent(api)

    /**
     * Adds or updates an item the server just reported. An update keeps the
     * reviewed state shown here, since the feed's copy does not carry it.
     */
    fun upsert(item: ReviewItem) {
        if (reviews is Remote.Ready) lastLiveAt = clock()
        calendar.upsert(item)
        if (refreshing) pushedDuringRefresh[item.id] = item
        reviews = reviews.map { list ->
            val old = list.firstOrNull { it.id == item.id }
            if (item.endTime != null && item.endTime <= serverNow / 1000.0 - REVIEW_DAY_SECONDS) {
                list.filterNot { it.id == item.id }
            } else if (old == null) {
                (listOf(item) + list).sortedByDescending { it.startTime }
            } else {
                list.map { if (it.id == item.id) item.copy(reviewed = old.reviewed) else it }
            }
        }
    }

    /**
     * Marks [items] reviewed here at once and on the server in the background;
     * null when none needed it. If the server refuses, they are shown as
     * unreviewed again and [message] says so.
     */
    fun markReviewed(api: FrigateApi, items: List<ReviewItem>, undoable: Boolean = false, reviewed: Boolean = true): Job? {
        val ids = items.filter { (marking[it.id] ?: it.reviewed) != reviewed }.map { it.id }.toSet()
        if (ids.isEmpty()) return null
        return mark(api, ids, reviewed = reviewed, undoable = undoable)
    }

    /** Puts back what [notice] marked, here at once and on the server in the background. */
    fun undo(api: FrigateApi, notice: ReviewNotice): Job? =
        if (notice.undoIds.isEmpty()) null else mark(api, notice.undoIds, reviewed = false, undoable = false)

    private fun mark(api: FrigateApi, ids: Set<String>, reviewed: Boolean, undoable: Boolean): Job {
        message?.let { previous ->
            if (previous.undoIds.any { it in ids }) {
                val remaining = previous.undoIds - ids
                message = remaining.takeIf { it.isNotEmpty() }?.let { ReviewNotice(markedReviewed(it.size), it) }
            }
        }
        onMark(ids, reviewed)
        calendar.mark(ids, reviewed)
        reviews = reviews.map { it.withReviewed(ids, reviewed) }
        return writes.enqueue(ids, reviewed, send = { changed ->
            loadRemote(onSessionLost) { api.markReviewed(changed.toList(), reviewed) }
        }) { changed, failure ->
            val confirmed = if (failure == null) reviewed else !reviewed
            changed.forEach {
                if (refreshing) marksDuringRefresh[it] = confirmed
                calendar.confirm(it, confirmed)
            }
            if (failure == null) {
                if (undoable && changed.isNotEmpty()) message = ReviewNotice(markedReviewed(changed.size), undoIds = changed)
            } else {
                onMark(changed, !reviewed)
                calendar.mark(changed, !reviewed)
                reviews = reviews.map { it.withReviewed(changed, !reviewed) }
                if (changed.isNotEmpty()) message = ReviewNotice(markFailed(changed.size, reviewed, failure.text))
            }
        }
    }

    fun messageShown() {
        message = null
    }
}

internal fun ReviewStore.needsPoll(feedConnected: Boolean) = !feedConnected || activityNotice != null

/** While visible, wake at the exact next event expiry, including when a push changes its end time. */
internal suspend fun ReviewStore.followExpiry() {
    snapshotFlow { nextExpiryElapsed }.collectLatest { at ->
        if (at != null) {
            delay((at - elapsed()).coerceAtLeast(0))
            expire()
        }
    }
}

/**
 * Marks [item] reviewed because it was opened, when [settings] ask for that:
 * only with review tracking and "mark reviewed when opened" both on, so
 * turning tracking off leaves the server alone.
 */
fun ReviewStore.opened(api: FrigateApi, item: ReviewItem, settings: ServerSettings): Job? =
    if (settings.trackReviews && settings.markReviewedOnOpen) markReviewed(api, listOf(item)) else null

/** "Could not mark this item reviewed (why)", or "2 items" for more than one. */
private fun markFailed(count: Int, reviewed: Boolean, why: UiText): UiText = when {
    count == 1 && reviewed -> uiText(R.string.review_mark_one_failed, why)
    count == 1 -> uiText(R.string.review_unmark_one_failed, why)
    reviewed -> uiText(R.string.review_mark_failed, uiPlural(R.plurals.items_count, count), why)
    else -> uiText(R.string.review_unmark_failed, uiPlural(R.plurals.items_count, count), why)
}

/** "Marked reviewed" for one item, or "Marked 2 items reviewed". */
private fun markedReviewed(count: Int): UiText =
    if (count == 1) uiText(R.string.review_marked_one) else uiText(R.string.review_marked, uiPlural(R.plurals.items_count, count))

internal fun List<ReviewItem>.withReviewed(ids: Set<String>, reviewed: Boolean) =
    map { if (it.id in ids) it.copy(reviewed = reviewed) else it }

private fun List<ReviewItem>.activeAfter(cutoff: Double) = filter { it.endTime == null || it.endTime > cutoff }

/** Merge pushes received during a full read, preserving the server's per-user reviewed state. */
internal fun List<ReviewItem>.withPushes(pushed: Map<String, ReviewItem>, inWindow: (ReviewItem) -> Boolean): List<ReviewItem> {
    if (pushed.isEmpty()) return this
    val byId = associateByTo(mutableMapOf()) { it.id }
    for ((id, item) in pushed) {
        if (inWindow(item)) {
            byId[id] = item.copy(reviewed = byId[id]?.reviewed ?: item.reviewed)
        } else {
            byId.remove(id)
        }
    }
    return byId.values.sortedByDescending { it.startTime }
}

/** These items with each mark still on its way to the server shown as sent, not as the server last had it. */
internal fun List<ReviewItem>.withMarks(marking: Map<String, Boolean>): List<ReviewItem> = if (marking.isEmpty()) {
    this
} else {
    map { item -> marking[item.id]?.takeIf { it != item.reviewed }?.let { item.copy(reviewed = it) } ?: item }
}

/** What a camera's tile shows of its last 24 hours. */
@Immutable
data class CameraSummary(val unreviewedAlerts: Int, val latest: ReviewItem?) {
    companion object {
        val NONE = CameraSummary(0, null)

        fun of(items: List<ReviewItem>) = CameraSummary(items.count { it.isAlert && !it.reviewed }, items.maxByOrNull { it.startTime })
    }
}

/** Each severity's items on the chosen camera, and the unreviewed counts among them and those shown. */
@Immutable
data class ReviewCounts(
    val alerts: Int,
    val detections: Int,
    val all: Int,
    val unreviewed: Int,
    val unreviewedAlerts: Int = alerts,
    val unreviewedDetections: Int = detections,
) {
    val unreviewedAll: Int get() = unreviewedAlerts + unreviewedDetections

    companion object {
        fun of(inScope: List<ReviewItem>, shown: List<ReviewItem>): ReviewCounts {
            val alerts = inScope.count { it.isAlert }
            val unreviewedAlerts = inScope.count { it.isAlert && !it.reviewed }
            val unreviewedDetections = inScope.count { !it.isAlert && !it.reviewed }
            return ReviewCounts(
                alerts = alerts,
                detections = inScope.size - alerts,
                all = inScope.size,
                unreviewed = shown.count { !it.reviewed },
                unreviewedAlerts = unreviewedAlerts,
                unreviewedDetections = unreviewedDetections,
            )
        }
    }
}

/** Something to tell the user about marking; with [undoIds], an Undo puts those items back. */
data class ReviewNotice(val text: UiText, val undoIds: Set<String> = emptySet())

/** The items just older and just newer than [item] in [list], which is newest first. */
fun adjacentReviews(list: List<ReviewItem>, item: ReviewItem): Pair<ReviewItem?, ReviewItem?> {
    val index = list.indexOfFirst { it.id == item.id }
    if (index < 0) return null to null
    return list.getOrNull(index + 1) to list.getOrNull(index - 1)
}

internal fun activityNotice(rows: Remote<List<ReviewItem>>, source: ReviewFetches, serverUnreachable: Boolean): UiText? = when {
    rows is Remote.Loading || (source.refreshing && rows !is Remote.Ready) -> uiText(R.string.status_activity_loading)
    rows is Remote.Failed -> uiText(if (serverUnreachable) R.string.status_cant_reach else R.string.status_activity_failed)
    source.status.cachedAt != null -> uiText(
        if (serverUnreachable) R.string.status_cant_reach else R.string.status_update_failed,
    )
    else -> null
}
