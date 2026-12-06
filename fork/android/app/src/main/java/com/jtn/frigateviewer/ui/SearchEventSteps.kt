package com.jtn.frigateviewer.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.ReviewItem
import com.jtn.frigateviewer.data.Session

/** Follow the displayed order, including ranked objects that can share a review ID. */
@Composable
internal fun searchEventSteps(vm: AppViewModel, session: Session, item: ReviewItem): Steps {
    val search = vm.search
    DisposableEffect(search) { onDispose(search::cancelOpening) }
    val hits = (search.results as? Remote.Ready)?.value ?: return Steps(null, null)
    // A lookup or page may arrive after Back or another step. Only replace the event that requested it.
    val revision = vm.nav.revision
    val show: (ReviewItem) -> Unit = { next -> if (vm.nav.revision == revision) vm.showEvent(next) }
    if (hits.objects.isNotEmpty()) {
        val current = search.objectFor(item.id)?.id
        val index = hits.objects.indexOfFirst { it.id == current }
        fun step(offset: Int): (() -> Unit)? {
            if (index < 0 || search.openingId != null) return null
            return hits.objects.getOrNull(index + offset)?.let { { search.openObject(session.api, it, show) } }
        }
        return Steps(step(1), step(-1))
    }

    val (older, newer) = adjacentReviews(hits.reviews, item)
    val nextPage = hits.hasMore && !search.loadingMore && hits.reviews.lastOrNull()?.id == item.id
    fun stepOlder() {
        if (older != null) show(older) else search.more(session.api, show)
    }
    return Steps(older = if (older != null || nextPage) ::stepOlder else null, newer = newer?.let { { show(it) } })
}
