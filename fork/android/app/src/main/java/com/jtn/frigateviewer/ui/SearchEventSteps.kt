package com.jtn.frigateviewer.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.ReviewItem
import com.jtn.frigateviewer.data.Session
import com.jtn.frigateviewer.data.TrackedObject

/** Follow the displayed order, including ranked objects that can share a review ID. */
@Composable
internal fun searchEventSteps(vm: AppViewModel, session: Session, item: ReviewItem): Steps {
    val search = vm.search
    RestoreEventSearchEffect(search, session, item.id)
    DisposableEffect(search) { onDispose(search::cancelOpening) }
    val hits = (search.results as? Remote.Ready)?.value ?: return Steps(null, null)
    // A lookup or page may arrive after Back or another step. Only replace the event that requested it.
    val revision = vm.nav.revision
    val show: (ReviewItem) -> Unit = { next -> if (vm.nav.revision == revision) vm.showEvent(vm.reviewById(next.id) ?: next) }
    if (hits.objects.isNotEmpty()) {
        val current = search.objectFor(item.id)?.id
        val index = hits.objects.indexOfFirst { it.id == current }
        fun step(candidates: List<TrackedObject>): (() -> Unit)? {
            if (index < 0 || search.openingId != null) return null
            val remaining = candidates.filterNot { it.id in search.skippedIds }
            return if (remaining.isEmpty()) {
                null
            } else {
                { search.openMatches(session.api, remaining, show) }
            }
        }
        val pending = hits.objects.indexOfFirst { it.id == search.openingId }
        return Steps(
            previous = step(hits.objects.take(index.coerceAtLeast(0)).asReversed()),
            next = step(hits.objects.drop(index + 1)),
            ranked = true,
            loadingPrevious = pending >= 0 && pending < index,
            loadingNext = pending > index,
        )
    }

    val (older, newer) = adjacentReviews(hits.reviews, item)
    val nextPage = hits.hasMore && !search.loadingMore && hits.reviews.lastOrNull()?.id == item.id
    fun stepOlder() {
        if (older != null) show(older) else search.more(session.api, show)
    }
    return Steps(
        previous = if (older != null || nextPage) ::stepOlder else null,
        next = newer?.let { { show(it) } },
        loadingPrevious = search.loadingMore && hits.reviews.lastOrNull()?.id == item.id,
    )
}
