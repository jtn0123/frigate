package com.jtn.frigateviewer.ui

import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.ReviewItem
import com.jtn.frigateviewer.data.SEARCH_LIMIT
import com.jtn.frigateviewer.data.SearchFilter
import com.jtn.frigateviewer.data.TrackedObject
import com.jtn.frigateviewer.data.labels
import com.jtn.frigateviewer.data.reviewForObject
import com.jtn.frigateviewer.data.searchDescriptions
import com.jtn.frigateviewer.data.searchReviews
import java.net.HttpURLConnection.HTTP_NOT_FOUND
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** How far back to search. */
enum class SearchRange(@param:StringRes val label: Int) {
    TODAY(R.string.search_range_today),
    YESTERDAY(R.string.search_range_yesterday),
    WEEK(R.string.search_range_week),
    MONTH(R.string.search_range_month),
    ANY(R.string.search_range_any),
    CUSTOM(R.string.search_range_custom),
}

/** Everything the user chose; a new value runs a new search. */
data class SearchInputs(
    val range: SearchRange = SearchRange.WEEK,
    /** The days picked for [SearchRange.CUSTOM], both included. */
    val from: LocalDate? = null,
    val to: LocalDate? = null,
    val cameras: Set<String> = emptySet(),
    val labels: Set<String> = emptySet(),
    val query: String = "",
) {
    /** The filter these inputs mean at [now]. */
    fun filter(now: Instant, zone: ZoneId): SearchFilter {
        val today = now.atZone(zone).toLocalDate()
        fun start(day: LocalDate) = day.atStartOfDay(zone).toEpochSecond()
        // The server uses an exclusive upper bound, including for a detection from this second.
        val end = now.epochSecond + if (now.nano == 0) 0 else 1
        val (after, before) = when (range) {
            SearchRange.TODAY -> start(today) to end
            SearchRange.YESTERDAY -> start(today.minusDays(1)) to start(today)
            SearchRange.WEEK -> end - Duration.ofDays(WEEK_DAYS).seconds to end
            SearchRange.MONTH -> end - Duration.ofDays(MONTH_DAYS).seconds to end
            // Frigate reads after=0 as unset and then searches only the last 24 hours.
            SearchRange.ANY -> EARLIEST to end
            SearchRange.CUSTOM -> start(from ?: today) to start((to ?: from ?: today).plusDays(1))
        }
        return SearchFilter(after, before, cameras, labels, query.trim())
    }
}

/** Review items, or with a description the objects that match it. */
data class SearchHits(
    val reviews: List<ReviewItem> = emptyList(),
    val objects: List<TrackedObject> = emptyList(),
    val hasMore: Boolean = false,
) {
    val isEmpty: Boolean get() = reviews.isEmpty() && objects.isEmpty()
}

/**
 * Searching the server's whole history by date, camera, label and, with
 * semantic search on, a description. Results stay while one is opened.
 */
class ReviewSearch(private val scope: CoroutineScope, private val onSessionLost: (UiText?) -> Unit) {
    var inputs by mutableStateOf(SearchInputs())
    var results by mutableStateOf<Remote<SearchHits>>(Remote.Loading)
        private set
    var labels by mutableStateOf<List<String>>(emptyList())
        private set

    /** A one-time message, such as an object whose recording is gone; cleared with [noticeShown]. */
    var notice by mutableStateOf<UiText?>(null)
        private set

    private var searched: SearchInputs? = null
    internal var searchedAt: Instant? = null
        private set
    var refreshing by mutableStateOf(false)
        private set
    private var activeFilter: SearchFilter? = null
    var loadingMore by mutableStateOf(false)
        private set
    private var opened by mutableStateOf<Pair<String, TrackedObject>?>(null)
    fun objectFor(reviewId: String) = opened?.takeIf { it.first == reviewId }?.second
    internal fun rememberOpened(reviewId: String, found: TrackedObject) {
        opened = reviewId to found
    }

    /** Keep the result set that the user tapped, even if a refresh is still reading page one. */
    fun selectResult() {
        if (refreshing) {
            running?.cancel()
            refreshing = false
        }
        opened = null
    }

    private var running: Job? = null

    /** Searches for the current [inputs], unless their results are already shown. */
    fun run(api: FrigateApi, force: Boolean = false, now: Instant = Instant.now(), zone: ZoneId = ZoneId.systemDefault()): Job? {
        val current = inputs
        if (!force && current == searched && results !is Remote.Failed) return null
        cancelOpening()
        refreshing = current == searched && results is Remote.Ready
        if (!refreshing) results = Remote.Loading
        searched = current
        running?.cancel()
        val filter = current.filter(now, zone)
        loadingMore = false
        return scope.launch {
            val result = loadRemote(onSessionLost) { page(api, filter, SearchHits()) }
            if (refreshing && result is Remote.Failed && result.failure.canKeepCached) {
                notice = result.text
            } else {
                results = result
                searchedAt = now
                activeFilter = filter
                skippedIds = emptySet()
            }
            refreshing = false
        }.also { running = it }
    }

    fun more(api: FrigateApi, onAppended: (ReviewItem) -> Unit = {}): Job? {
        val prior = (results as? Remote.Ready)?.value ?: return null
        val filter = activeFilter?.takeIf { searched == inputs }
        val busy = refreshing || loadingMore
        if (filter == null || !prior.hasMore || busy) return null
        loadingMore = true
        return scope.launch {
            val result = loadRemote(onSessionLost) { page(api, filter, prior) }
            if (result is Remote.Failed && result.failure.canKeepCached) notice = result.text else results = result
            loadingMore = false
            if (result is Remote.Ready) result.value.reviews.getOrNull(prior.reviews.size)?.let(onAppended)
        }.also { running = it }
    }

    private suspend fun page(api: FrigateApi, filter: SearchFilter, prior: SearchHits): SearchHits = if (filter.query.isEmpty()) {
        val next = api.searchReviews(filter, prior.reviews)
        SearchHits(reviews = prior.reviews + next, hasMore = next.size == SEARCH_LIMIT)
    } else {
        // The server ranks up to 100 candidates from each of the two sources.
        SearchHits(objects = api.searchDescriptions(filter).distinctBy { it.id })
    }

    fun loadLabels(api: FrigateApi): Job? {
        if (labels.isNotEmpty()) return null
        return scope.launch {
            (loadRemote(onSessionLost) { api.labels() } as? Remote.Ready)?.let { labels = it.value }
        }
    }

    /** The [openObject] still asking the server, so a second tap meanwhile does not open the item twice. */
    private var opening: Job? = null

    var openingId by mutableStateOf<String?>(null)
        private set

    internal var skippedIds by mutableStateOf(emptySet<String>())
        private set

    internal fun openMatches(api: FrigateApi, matches: List<TrackedObject>, open: (ReviewItem) -> Unit): Job? {
        if (openingId != null || matches.isEmpty()) return null
        openingId = matches.first().id
        return scope.launch {
            var notified = false
            for (found in matches) {
                openingId = found.id
                when (val review = loadRemote(onSessionLost) { api.reviewForObject(found.id) }) {
                    is Remote.Ready -> {
                        skippedIds -= found.id
                        rememberOpened(review.value.id, found)
                        open(review.value)
                        break
                    }
                    is Remote.Failed -> {
                        if (!review.failure.endsSession && !notified) notice = uiText(R.string.search_open_failed, review.text)
                        if ((review.failure as? Failure.Http)?.code != HTTP_NOT_FOUND) {
                            openingId = null
                            return@launch
                        }
                        notified = true
                        skippedIds += found.id
                    }
                    Remote.Loading -> Unit
                }
            }
            openingId = null
        }.also { opening = it }
    }

    fun cancelOpening() {
        opening?.cancel()
        opening = null
        openingId = null
    }

    fun noticeShown() {
        notice = null
    }

    fun reset() {
        running?.cancel()
        cancelOpening()
        inputs = SearchInputs()
        results = Remote.Loading
        labels = emptyList()
        searched = null
        searchedAt = null
        activeFilter = null
        skippedIds = emptySet()
        refreshing = false
        loadingMore = false
        opened = null
        notice = null
    }
}

internal fun ReviewSearch.staleAt(now: Instant) = searchedAt?.plusSeconds(60)?.let { !now.isBefore(it) } ?: true

/** Finds the review item [found] belongs to and hands it to [open]; null while another is still being found. */
fun ReviewSearch.openObject(api: FrigateApi, found: TrackedObject, open: (ReviewItem) -> Unit): Job? =
    openMatches(api, listOf(found), open)

private const val WEEK_DAYS = 7L

/** The first second after the epoch: the earliest time Frigate takes as given. */
private const val EARLIEST = 1L
private const val MONTH_DAYS = 30L
