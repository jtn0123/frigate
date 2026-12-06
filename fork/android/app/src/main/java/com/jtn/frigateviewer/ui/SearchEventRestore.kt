package com.jtn.frigateviewer.ui

import android.os.Bundle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.Session
import java.time.Instant
import java.time.LocalDate

/** Save the inputs and cursor with this event screen. Re-read the rows from the current session. */
@Composable
internal fun RestoreEventSearchEffect(search: ReviewSearch, session: Session, reviewId: String) {
    val generation = session.settings.generation
    val saved = rememberSaveable(
        saver = Saver<Bundle, Bundle>(
            save = { previous -> if (generation < 0) null else search.bookmark(reviewId, generation) ?: previous },
            restore = { it },
        ),
    ) { Bundle() }
    LaunchedEffect(session, search) {
        if (search.results !is Remote.Loading) return@LaunchedEffect
        val snapshot = saved.takeIf { generation >= 0 && it.getLong("generation") == generation && it.getString("review") == reviewId }
        if (snapshot != null) search.inputs = snapshot.searchInputs()
        val now = snapshot?.takeIf { it.containsKey("time") }?.getLong("time")?.let(Instant::ofEpochMilli) ?: Instant.now()
        search.run(session.api, now = now)?.join()
        if (snapshot == null) return@LaunchedEffect
        // An event opened on a later page needs the preceding pages too, up to the saved depth.
        val depth = snapshot.getInt("rows")
        var hits = (search.results as? Remote.Ready)?.value ?: return@LaunchedEffect
        while (hits.hasMore && hits.reviews.size < depth) {
            search.more(session.api)?.join()
            val next = (search.results as? Remote.Ready)?.value ?: return@LaunchedEffect
            if (next.reviews.size == hits.reviews.size) break
            hits = next
        }
        val objectId = snapshot.getString("object")
        hits.objects.find { it.id == objectId }?.let { search.rememberOpened(reviewId, it) }
    }
}

private fun ReviewSearch.bookmark(reviewId: String, generation: Long): Bundle? {
    val hits = (results as? Remote.Ready)?.value ?: return null
    return Bundle().apply {
        putLong("generation", generation)
        putString("review", reviewId)
        putString("object", objectFor(reviewId)?.id)
        putInt("rows", hits.reviews.size)
        searchedAt?.let { putLong("time", it.toEpochMilli()) }
        putString("range", inputs.range.name)
        inputs.from?.let { putLong("from", it.toEpochDay()) }
        inputs.to?.let { putLong("to", it.toEpochDay()) }
        putStringArrayList("cameras", ArrayList(inputs.cameras))
        putStringArrayList("labels", ArrayList(inputs.labels))
        putString("query", inputs.query)
    }
}

private fun Bundle.searchInputs() = SearchInputs(
    range = SearchRange.entries.firstOrNull { it.name == getString("range") } ?: SearchRange.WEEK,
    from = if (containsKey("from")) LocalDate.ofEpochDay(getLong("from")) else null,
    to = if (containsKey("to")) LocalDate.ofEpochDay(getLong("to")) else null,
    cameras = getStringArrayList("cameras").orEmpty().toSet(),
    labels = getStringArrayList("labels").orEmpty().toSet(),
    query = getString("query").orEmpty(),
)
