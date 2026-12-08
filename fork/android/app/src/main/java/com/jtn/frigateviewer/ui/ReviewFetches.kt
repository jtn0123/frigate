package com.jtn.frigateviewer.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.DayWindow
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.ReviewContinuation
import com.jtn.frigateviewer.data.ReviewItem
import com.jtn.frigateviewer.data.ReviewPage
import com.jtn.frigateviewer.data.Severity
import com.jtn.frigateviewer.data.map
import com.jtn.frigateviewer.data.olderReviews
import com.jtn.frigateviewer.data.reviewDay
import com.jtn.frigateviewer.data.reviewPage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Fetching a [ReviewStore]'s list, read with [held] and replaced with [show].
 *
 * Two ways: [refresh] takes the whole list, and [refreshRecent] only what
 * changed lately, which is all a reconnect needs on a flaky network. A recent
 * fetch asks for items still going on or ended after the newest one held,
 * less [OVERLAP_SECONDS], with a limit of [recentLimit]. The response Date
 * aligns local expiry with the server clock. Throttling uses elapsed time. That brings every new item and
 * every change to one still going on, which are put in by ID with the
 * server's copy winning; the rest are kept as they are, and items that ended
 * more than 24 hours ago are dropped.
 *
 * What a recent fetch cannot see is an older item deleted on the server, or
 * marked reviewed or unreviewed elsewhere. Those wait for the next whole
 * fetch, which replaces the list: pull to refresh and a new session always
 * take one, and a recent fetch becomes one when the last whole one is
 * [FULL_EVERY_MS] old, when nothing is held yet, or when its answer is a full
 * page (more may have changed than it holds).
 */
internal class ReviewFetches(
    private val scope: CoroutineScope,
    private val limit: Int,
    private val recentLimit: Int,
    private val clock: () -> Long,
    private val elapsed: () -> Long,
    private val onSessionLost: (UiText?) -> Unit,
    private val window: () -> DayWindow? = { null },
    private val held: () -> Remote<List<ReviewItem>>,
    private val show: (Remote<List<ReviewItem>>, finished: Boolean) -> Unit,
) {
    val status = RefreshStatus(clock)
    internal var onUnreachableFailure: () -> Unit = {}
    private val paging = ReviewPaging()
    val capped get() = paging.capped
    val pageLimitReached get() = paging.continuation != null
    val limitNotice get() = if (capped) uiText(R.string.rev_partial_day) else null

    // A wall-clock correction cannot change elapsed time or advance yesterday's items into expiry.
    private var epochAtBoot by mutableStateOf<Long?>(null)
    private var clockGeneration = 0

    fun serverNow(atElapsed: Long = elapsed(), fallback: Long? = null) = epochAtBoot?.let { it + atElapsed } ?: fallback ?: clock()

    /** Re-sample Date without replacing the held list. Ignore dates from requests predating the correction. */
    suspend fun recheckClock(api: FrigateApi) {
        clockGeneration++
        read { api.reviewPage(limit = 1) }
    }

    private suspend fun read(fetch: suspend () -> ReviewPage): Remote<ReviewPage> {
        val started = clockGeneration
        return loadRemote(onSessionLost, fetch).map { page ->
            observeDate(page, started)
            page
        }
    }

    private fun observeDate(page: ReviewPage, started: Int) {
        val offset = page.serverOffsetMs
        if (started == clockGeneration && offset != null && offset in -MAX_CLOCK_SKEW_MS..MAX_CLOCK_SKEW_MS) {
            epochAtBoot = clock() + offset - elapsed()
        }
    }

    /** A whole fetch is running. */
    var refreshing by mutableStateOf(false)
        private set

    /** Why the last [showOlder] read failed while keeping the loaded rows; null otherwise. */
    var olderFailure by mutableStateOf<Failure?>(null)
        private set

    /** When the last failed refresh finished while keeping cached rows; null while current. */
    var lastFailedAt by mutableStateOf<Long?>(null)
        private set

    /** When the last successful fetch completed; kept even when current for shared outage ages. */
    var lastSucceededAt by mutableStateOf<Long?>(null)
        private set

    /** The running whole fetch, cancelled by [reset]. */
    private var running: Job? = null

    /** The waiting or running recent fetch. */
    private var catchingUp: Job? = null

    /** Another [refreshRecent] came while one was already asking, so it asks once more after. */
    private var again = false

    /** One immediate catch-up fetch is allowed after a review load first fails; later retries follow [MIN_GAP_MS]. */
    private var immediateRecovery = false

    /** When the last fetch of either kind started, and the last whole one that worked, by [elapsed]. */
    private var lastFetchAt: Long? = null
    private var lastFullAt: Long? = null

    /** Counts [reset]s, so a fetch from before one leaves the new session's list and flag alone. */
    private var generation = 0

    fun reset() {
        generation++
        running?.cancel()
        running = null
        catchingUp?.cancel()
        catchingUp = null
        again = false
        immediateRecovery = false
        lastFetchAt = null
        lastFullAt = null
        clockGeneration++
        epochAtBoot = null
        paging.reset()
        status.reset()
        olderFailure = null
        lastFailedAt = null
        lastSucceededAt = null
        refreshing = false
    }

    private fun finishRows(
        previous: Remote<List<ReviewItem>>,
        rows: Remote<List<ReviewItem>>,
        startedNetworkGeneration: Int = status.networkGeneration(),
    ) {
        val wasFailed = status.failedResult != null
        val next = status.finish(previous, rows, startedNetworkGeneration)
        if (rows is Remote.Ready) {
            lastSucceededAt = clock()
            immediateRecovery = false
        } else if (rows is Remote.Failed && !wasFailed) {
            immediateRecovery = true
        }
        if (next is Remote.Failed) paging.reset()
        olderFailure = null
        lastFailedAt = if (status.cachedAt != null) clock() else null
        show(next, true)
        if (rows is Remote.Failed && rows.failure.isUnreachable) onUnreachableFailure()
    }

    /** A bounded batch starting at the saved per-severity boundaries. A failed read can retry the same batch. */
    fun showOlder(api: FrigateApi): Job? {
        val next = paging.continuation ?: return null
        if (refreshing || held() !is Remote.Ready) return null
        catchingUp?.cancel()
        catchingUp = null
        refreshing = true
        val started = generation
        return scope.launch {
            try {
                val startedNetwork = status.networkGeneration()
                val result = read { api.olderReviews(window(), next, limit) { serverNow() / 1000 - REVIEW_DAY_SECONDS } }
                if (started != generation) return@launch
                val previous = held()
                val rows = result.map { page -> paging.olderRows(page, previous, next) }
                if (rows is Remote.Failed && rows.failure.canKeepCached && previous is Remote.Ready) {
                    val wasFailed = status.failedResult != null
                    olderFailure = rows.failure
                    status.updateCachedFailure(rows.failure, startedNetwork)
                    if (!wasFailed) immediateRecovery = true
                    if (status.cachedAt != null) lastFailedAt = clock()
                    if (rows.failure.isUnreachable) onUnreachableFailure()
                } else {
                    finishRows(previous, rows, startedNetwork)
                }
            } finally {
                if (started == generation) refreshing = false
            }
        }.also { running = it }
    }

    /** Fetches the whole list; null when a whole fetch is already running. */
    fun refresh(api: FrigateApi): Job? {
        if (refreshing) return null
        // Its answer would be older than this one's.
        catchingUp?.cancel()
        catchingUp = null
        again = false
        refreshing = true
        val started = generation
        return scope.launch { fetchAll(api, started) }.also { running = it }
    }

    /** The active catch-up job, if one is running or waiting. */
    internal val pendingCatchUp: Job? get() = catchingUp?.takeIf { it.isActive }

    /**
     * Catches up with what changed lately, after the live feed reconnects,
     * the route to the server changes, or the fallback poll. Calls closer
     * than [MIN_GAP_MS] apart are folded into one, run when the gap is up, so
     * a run of reconnects asks once; one that comes while a fetch is asking
     * asks once more after it, since something may have changed after it
     * was sent. After a review load first fails, one recovery call bypasses
     * [MIN_GAP_MS] so recovery is immediate, then normal throttling resumes
     * until a fetch succeeds. Null when one is already waiting or asking.
     */
    fun refreshRecent(api: FrigateApi): Job? {
        if (catchingUp?.isActive == true) {
            again = true
            return null
        }
        val started = generation
        return scope.launch {
            val bypassGap = immediateRecovery
            immediateRecovery = false
            var wait = if (bypassGap) 0L else lastFetchAt?.let { it + MIN_GAP_MS - elapsed() } ?: 0
            do {
                if (wait > 0) delay(wait)
                // Asked for before this point, so covered by this fetch.
                again = false
                catchUp(api, started)
                wait = MIN_GAP_MS
            } while (again && started == generation)
        }.also { catchingUp = it }
    }

    private suspend fun catchUp(api: FrigateApi, started: Int) {
        running?.join()
        val list = (held() as? Remote.Ready)?.value
        val newest = list?.maxOfOrNull { it.startTime }
        val fullDue = lastFullAt.let { it == null || elapsed() - it >= FULL_EVERY_MS }
        val whole = newest == null || fullDue
        val startedNetwork = status.networkGeneration()
        val fresh = if (whole) {
            null
        } else {
            lastFetchAt = elapsed()
            read { api.reviewPage(recentLimit, newest.toLong() - OVERLAP_SECONDS, quickRead = true) }.map { it.items }
        }
        when {
            started != generation -> Unit
            whole || (fresh is Remote.Ready && fresh.value.size >= recentLimit) -> {
                // Nothing to catch up from, the last whole list is old, or more changed than one page holds.
                if (!refreshing) {
                    refreshing = true
                    fetchAll(api, started, keepExpanded = paging.expanded)
                }
            }
            // A failure keeps the list as it is; the next catch-up or poll tries again.
            fresh is Remote.Ready -> {
                olderFailure = null
                lastFailedAt = null
                lastSucceededAt = clock()
                immediateRecovery = false
                show(
                    status.finish(
                        held(),
                        held().map {
                            merge(
                                it,
                                fresh.value,
                                serverNow() / 1000.0 - REVIEW_DAY_SECONDS,
                            )
                        },
                        startedNetwork,
                    ),
                    true,
                )
            }
            fresh is Remote.Failed -> finishRows(held(), fresh, startedNetwork)
        }
    }

    /** Runs a whole fetch; [refreshing] is already set. */
    private suspend fun fetchAll(api: FrigateApi, started: Int, keepExpanded: Boolean = false) {
        try {
            val startedNetwork = status.networkGeneration()
            val at = elapsed()
            lastFetchAt = at
            val hadCompleteDay = held() is Remote.Ready && !capped
            val initialClock = clockGeneration
            val result = read {
                api.reviewDay(limit, window(), rollingAfter = { serverNow() / 1000 - REVIEW_DAY_SECONDS }) { page ->
                    if (generation == started) {
                        observeDate(page, initialClock)
                        if (!hadCompleteDay) paging.capped = true
                        val previous = held()
                        val next = Remote.Ready(page.withCached((previous as? Remote.Ready)?.value.orEmpty()))
                        // Older cached rows keep their last successful timestamp until the refresh finishes.
                        if (previous !is Remote.Ready) lastSucceededAt = clock()
                        show(if (previous is Remote.Ready) next else status.finish(previous, next, startedNetwork), false)
                    }
                }
            }
            if (started != generation) return
            val previous = held()
            val rows = result.map { page ->
                lastFullAt = at
                val cutoff = if (keepExpanded) serverNow() / 1000.0 - REVIEW_DAY_SECONDS else Double.NEGATIVE_INFINITY
                paging.refreshedRows(page, previous, keepExpanded, cutoff)
            }
            finishRows(previous, rows, startedNetwork)
        } finally {
            if (started == generation) refreshing = false
        }
    }
}

/** The page boundaries belong to the rows on screen and are discarded with them. */
private class ReviewPaging {
    var capped by mutableStateOf(false)
    var continuation by mutableStateOf<ReviewContinuation?>(null)
        private set
    var expanded = false
        private set
    private var headBoundary = emptyMap<String, Double>()

    fun reset() {
        expanded = false
        headBoundary = emptyMap()
        capped = false
        continuation = null
    }

    fun olderRows(page: ReviewPage, previous: Remote<List<ReviewItem>>, next: ReviewContinuation): List<ReviewItem> {
        expanded = true
        continuation = page.continuation
        capped = page.unreadBefore.isNotEmpty()
        val retained = (previous as? Remote.Ready)?.value.orEmpty().filter { row ->
            val cursor = next.pending.firstOrNull { it.severity.apiValue == row.severity }
            cursor == null || row.startTime >= (cursor.before ?: Double.POSITIVE_INFINITY) ||
                row.startTime < (page.unreadBefore[row.severity] ?: Double.NEGATIVE_INFINITY)
        }
        return page.withCached(retained)
    }

    fun refreshedRows(page: ReviewPage, previous: Remote<List<ReviewItem>>, keepExpanded: Boolean, cutoff: Double): List<ReviewItem> {
        // The same head joins the existing tail exactly, including its next Show older cursor.
        // A moved boundary may leave a gap, so resume paging from the newly verified head.
        if (!keepExpanded || page.unreadBefore != headBoundary) {
            capped = page.unreadBefore.isNotEmpty()
            continuation = page.continuation
        }
        headBoundary = page.unreadBefore
        // An explicit refresh resets the expanded list. A reconnect keeps its unvisited tail.
        if (expanded && !keepExpanded) {
            expanded = false
            return page.items
        }
        val older = (previous as? Remote.Ready)?.value.orEmpty().filter {
            it.startTime < (page.unreadBefore[it.severity] ?: Double.NEGATIVE_INFINITY) &&
                (it.endTime == null || it.endTime >= cutoff)
        }
        return page.withCached(older)
    }
}

/** Keep the current view in the same publication as the page, so deletes cannot race the merge. */
private fun ReviewPage.withCached(cached: List<ReviewItem>) =
    if (cached.isEmpty()) items else (items + cached).distinctBy { it.id }.sortedByDescending { it.startTime }

/** Fetches closer together than this are folded into one. */
internal const val MIN_GAP_MS = 30_000L

/** A recent fetch takes the whole list instead once the last whole one is this old. */
internal const val FULL_EVERY_MS = 5 * 60_000L

/** How far before the newest item held a recent fetch starts, for items that overlap. */
internal const val OVERLAP_SECONDS = 60L

/** At most this many items in a recent fetch; one this full may have missed some, so a whole fetch follows. */
internal const val RECENT_LIMIT = 200

internal const val REVIEW_DAY_SECONDS = 86_400L

/** Accommodate a mis-set handset while ignoring dates many days away. */
private const val MAX_CLOCK_SKEW_MS = 7L * REVIEW_DAY_SECONDS * 1_000

/** [current] with [fresh] put in by ID, the server's copy winning, and items gone past the 24 hours dropped. */
private fun merge(current: List<ReviewItem>, fresh: List<ReviewItem>, cutoff: Double): List<ReviewItem> {
    val freshById = fresh.associateBy { it.id }
    val heldIds = current.mapTo(HashSet()) { it.id }
    return (current.map { freshById[it.id] ?: it } + fresh.filter { it.id !in heldIds })
        .filter { item -> item.endTime.let { it == null || it > cutoff } }
        .sortedByDescending { it.startTime }
}

/**
 * The Review day picker's status suffix: keeps known unreviewed counts during a cached outage,
 * reports alerts hidden by the current filter plainly, and says "All caught up" only when no
 * unreviewed alerts remain anywhere in the day.
 */
internal fun ReviewStore.headerDetail(trackReviews: Boolean, notice: UiText? = listNotice): UiText? {
    if (listReviews !is Remote.Ready) return notice
    if (!trackReviews) return null
    val counts = this.counts
    val otherCameraAlerts = if (listFetches.capped) 0 else (unreviewedDayAlerts - unreviewedScopeAlerts).coerceAtLeast(0)
    return when {
        counts.unreviewed > 0 -> uiPlural(R.plurals.rev_subtitle_to_review, counts.unreviewed)
        severity == Severity.DETECTION && unreviewedScopeAlerts > 0 ->
            uiPlural(R.plurals.alerts_to_review, unreviewedScopeAlerts)
        otherCameraAlerts > 0 -> uiPlural(R.plurals.rev_subtitle_other_camera_alerts, otherCameraAlerts)
        notice != null -> notice
        listFetches.capped -> null
        else -> emptyHeaderDetail(counts)
    }
}

internal fun ReviewStore.activityNotice(serverUnreachable: Boolean): UiText? = activityNotice(reviews, fetches, serverUnreachable)

internal fun ReviewStore.listNotice(serverUnreachable: Boolean): UiText? = activityNotice(listReviews, listFetches, serverUnreachable)

private fun ReviewStore.emptyHeaderDetail(counts: ReviewCounts): UiText = when {
    severity == Severity.ALERT && counts.alerts == 0 -> uiText(R.string.rev_empty_alerts)
    severity == Severity.DETECTION && counts.detections == 0 -> uiText(R.string.rev_empty_detections)
    else -> uiText(R.string.rev_subtitle_caught_up)
}
