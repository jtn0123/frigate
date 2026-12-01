package com.jtn.frigateviewer.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import com.jtn.frigateviewer.R
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** Half-open bounds between local midnights, clipped to the time the timeline opened. */
internal data class TimelineDay(val date: LocalDate, val from: Long, val end: Long) {
    companion object {
        fun containing(start: Long, now: Long, zone: ZoneId): TimelineDay {
            val date = Instant.ofEpochSecond(start.coerceAtMost(now)).atZone(zone).toLocalDate()
            val nextMidnight = date.plusDays(1).atStartOfDay(zone).toEpochSecond()
            return TimelineDay(date, date.atStartOfDay(zone).toEpochSecond(), minOf(now, nextMidnight))
        }
    }
}

@Composable
internal fun RecordingDayPicker(day: LocalDate, days: List<LocalDate>, onDay: (LocalDate) -> Unit) {
    var picking by remember { mutableStateOf(false) }
    val previous = days.lastOrNull { it < day }
    val next = days.firstOrNull { it > day }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = { previous?.let(onDay) }, enabled = previous != null) {
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, stringResource(R.string.timeline_previous_day))
        }
        TextButton(onClick = { picking = true }, enabled = days.isNotEmpty()) { Text(dayLabel(day).resolve()) }
        IconButton(onClick = { next?.let(onDay) }, enabled = next != null) {
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, stringResource(R.string.timeline_next_day))
        }
    }
    if (picking) {
        AlertDialog(
            onDismissRequest = { picking = false },
            title = { Text(stringResource(R.string.timeline_recorded_days)) },
            text = {
                LazyColumn {
                    items(days.asReversed(), key = { it.toEpochDay() }) { date ->
                        TextButton(onClick = {
                            picking = false
                            if (date != day) onDay(date)
                        }, modifier = Modifier.fillMaxWidth()) { Text(dayLabel(date).resolve()) }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { picking = false }) { Text(stringResource(android.R.string.cancel)) }
            },
        )
    }
}
