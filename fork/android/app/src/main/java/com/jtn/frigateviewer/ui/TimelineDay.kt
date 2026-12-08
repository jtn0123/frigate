package com.jtn.frigateviewer.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.MotionBucket
import com.jtn.frigateviewer.data.ReviewItem
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** Half-open playback bounds. [date] identifies the selected date even when an event spans midnight. */
internal data class TimelineDay(val date: LocalDate, val from: Long, val end: Long) {
    /** Upper bound available at [currentNow] epoch seconds, never shrinking below [end]. */
    fun availableEnd(currentNow: Long, zone: ZoneId, rolling: Boolean, eventEnd: Long? = null): Long {
        val liveEnd = currentNow - LIVE_EDGE_SECONDS
        if (rolling) return maxOf(end, liveEnd)
        val nextMidnight = date.plusDays(1).atStartOfDay(zone).toEpochSecond()
        val until = if (eventEnd != null) maxOf(nextMidnight, eventEnd.coerceAtMost(currentNow) + EVENT_CONTEXT_SECONDS) else nextMidnight
        return maxOf(end, minOf(until, liveEnd))
    }

    companion object {
        fun containing(start: Long, now: Long, zone: ZoneId, eventEnd: Long? = null): TimelineDay {
            val date = Instant.ofEpochSecond(start.coerceAtMost(now)).atZone(zone).toLocalDate()
            val midnight = date.atStartOfDay(zone).toEpochSecond()
            val nextMidnight = date.plusDays(1).atStartOfDay(zone).toEpochSecond()
            val from = if (eventEnd != null) minOf(midnight, start - EVENT_CONTEXT_SECONDS) else midnight
            val until = if (eventEnd != null) maxOf(nextMidnight, eventEnd.coerceAtMost(now) + EVENT_CONTEXT_SECONDS) else nextMidnight
            return TimelineDay(date, from, minOf(until, now - LIVE_EDGE_SECONDS))
        }

        fun rolling(now: Long, zone: ZoneId) =
            TimelineDay(Instant.ofEpochSecond(now).atZone(zone).toLocalDate(), now - DAY_SECONDS, now - LIVE_EDGE_SECONDS)
    }
}

private const val EVENT_CONTEXT_SECONDS = 3600L
private const val DAY_SECONDS = 86400L
internal const val LIVE_EDGE_SECONDS = 30L

/** Minimum newly recorded span before extending a Timeline window past its loaded end. */
internal const val MIN_EXTENSION_SECONDS = 60L

/**
 * Target upper bound to search for the next window from [windowEnd], given the currently loaded
 * [loadedEnd] and the fresh [availableEnd] from the wall clock. Advances normally across internal
 * 2-hour slices inside [loadedEnd], and extends past [loadedEnd] only once at least
 * [MIN_EXTENSION_SECONDS] of newer time has accumulated since [loadedEnd] and [checkedNoFootageEnd].
 */
internal fun nextWindowSearchEnd(
    windowEnd: Long,
    loadedEnd: Long,
    availableEnd: Long,
    checkedNoFootageEnd: Long = 0L,
): Long? {
    val floorBase = maxOf(loadedEnd, checkedNoFootageEnd)
    val extended = if (availableEnd - floorBase >= MIN_EXTENSION_SECONDS) availableEnd else loadedEnd
    return when {
        windowEnd < loadedEnd && extended > checkedNoFootageEnd -> extended
        windowEnd >= loadedEnd && extended > loadedEnd -> extended
        else -> null
    }
}

/** Merges motion buckets from an extended tail range into the base day without duplicating timestamps. */
internal fun mergeMotionBuckets(base: List<MotionBucket>, extra: List<MotionBucket>): List<MotionBucket> {
    if (extra.isEmpty()) return base
    if (base.isEmpty()) return extra
    val merged = LinkedHashMap<Double, MotionBucket>(base.size + extra.size)
    base.forEach { merged[it.startTime] = it }
    extra.forEach { merged[it.startTime] = it }
    return merged.values.sortedBy { it.startTime }
}

/** Merges review marks from an extended tail range into the base day, updating ongoing items by id. */
internal fun mergeTimelineEvents(base: List<ReviewItem>, extra: List<ReviewItem>): List<ReviewItem> {
    if (extra.isEmpty()) return base
    if (base.isEmpty()) return extra
    val merged = LinkedHashMap<String, ReviewItem>(base.size + extra.size)
    base.forEach { merged[it.id] = it }
    extra.forEach { merged[it.id] = it }
    return merged.values.sortedBy { it.startTime }
}

@Composable
internal fun RecordingDayPicker(
    day: LocalDate,
    days: List<LocalDate>,
    rolling: Boolean,
    loading: Boolean,
    onDay: (LocalDate, Boolean) -> Unit,
) {
    var picking by remember { mutableStateOf(false) }
    val pickLabel = stringResource(R.string.timeline_choose_day)
    val previous = days.lastOrNull { it < day }
    val next = days.firstOrNull { it > day }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = { previous?.let { onDay(it, true) } }, enabled = previous != null) {
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, stringResource(R.string.timeline_previous_day))
        }
        val label = if (rolling) stringResource(R.string.rev_last_24_hours) else dayLabel(day).resolve()
        if (days.isEmpty()) {
            Text(label, color = Palette.TextSecondary, style = MaterialTheme.typography.labelLarge)
        } else {
            TextButton(
                onClick = { picking = true },
                modifier = Modifier.semantics { onClick(label = pickLabel, action = null) },
            ) { Text(label) }
        }
        Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
            if (loading) {
                val description = stringResource(R.string.timeline_loading_days)
                CircularProgressIndicator(Modifier.size(24.dp).semantics { contentDescription = description }, strokeWidth = 2.dp)
            } else {
                IconButton(onClick = { next?.let { onDay(it, false) } }, enabled = next != null) {
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, stringResource(R.string.timeline_next_day))
                }
            }
        }
    }
    if (picking) {
        AlertDialog(
            onDismissRequest = { picking = false },
            title = { Text(stringResource(R.string.timeline_recorded_days)) },
            text = {
                val choices = days.asReversed()
                val state = rememberLazyListState(choices.indexOf(day).coerceAtLeast(0))
                LazyColumn(state = state, modifier = Modifier.selectableGroup()) {
                    items(choices, key = { it.toEpochDay() }) { date ->
                        PickerChoice(dayLabel(date).resolve(), !rolling && date == day) {
                            picking = false
                            onDay(date, false)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { picking = false }) { Text(stringResource(android.R.string.cancel)) }
            },
        )
    }
}
