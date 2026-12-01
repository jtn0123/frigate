package com.jtn.frigateviewer.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.jtn.frigateviewer.data.DayWindow
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.ReviewItem
import com.jtn.frigateviewer.data.map
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope

internal class ReviewCalendar(
    scope: CoroutineScope,
    limit: Int,
    recentLimit: Int,
    clock: () -> Long,
    elapsed: () -> Long,
    onSessionLost: (UiText?) -> Unit,
    marking: () -> Map<String, Boolean>,
) {
    var pickedDay by mutableStateOf<LocalDate?>(null)
        private set
    var window by mutableStateOf<DayWindow?>(null)
        private set
    var historical by mutableStateOf<Remote<List<ReviewItem>>>(Remote.Loading)
        private set
    var bounded by mutableStateOf(false)
        private set
    private val pushed = mutableMapOf<String, ReviewItem>()
    private val dayMarks = mutableMapOf<String, Boolean>()
    val history = ReviewFetches(
        scope, limit, recentLimit, clock, elapsed, onSessionLost,
        window = { window },
        held = { historical },
        show = { result, finished ->
            historical = result.map { rows ->
                val inDay = rows.filter { window?.contains(it) == true }
                inDay.withPushes(pushed) { window?.contains(it) == true }.withMarks(dayMarks).withMarks(marking())
            }
            if (finished) {
                dayMarks.clear()
                pushed.clear()
            }
        },
    )

    /** Reuse the rolling live feed when it covers today. A fall-back day can run past 24 hours. */
    internal fun selectDay(api: FrigateApi, picked: LocalDate?, today: LocalDate, zone: ZoneId, longToday: Boolean = false) {
        val bounds = DayWindow.of(picked ?: today, zone)
        val needsBounds = picked != null || longToday
        if (picked == pickedDay && bounds == window && needsBounds == bounded) return
        reset()
        bounded = needsBounds
        pickedDay = picked
        window = bounds
        if (bounded) history.refresh(api)
    }

    fun upsert(item: ReviewItem) {
        if (!bounded || window?.contains(item) != true) return
        if (history.refreshing) pushed[item.id] = item
        historical = historical.map { it.withPushes(mapOf(item.id to item)) { true } }
    }

    fun denied(result: Remote.Failed) {
        if (bounded && !result.failure.canKeepCached) {
            history.reset()
            historical = result
            dayMarks.clear()
            pushed.clear()
        }
    }

    fun mark(ids: Set<String>, reviewed: Boolean) {
        historical = historical.map { it.withReviewed(ids, reviewed) }
    }

    fun confirm(id: String, reviewed: Boolean) {
        if (history.refreshing) dayMarks[id] = reviewed
    }

    fun reset() {
        history.reset()
        dayMarks.clear()
        pickedDay = null
        window = null
        bounded = false
        pushed.clear()
        historical = Remote.Loading
    }
}
