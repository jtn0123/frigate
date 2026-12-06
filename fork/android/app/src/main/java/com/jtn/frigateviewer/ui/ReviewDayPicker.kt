package com.jtn.frigateviewer.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.DayCounts
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.dayCounts
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import kotlinx.coroutines.launch

internal fun previousReviewDate(days: List<LocalDate>?, picked: LocalDate?, today: LocalDate): LocalDate? =
    if (days == null) {
        (picked?.minusDays(1) ?: today).takeUnless { it < today.minusDays(30) }
    } else {
        days.lastOrNull { it <= today && (picked == null || it < picked) }
    }

@Composable
internal fun ReviewDayPicker(store: ReviewStore, api: FrigateApi, today: LocalDate, zone: ZoneId, status: String) {
    var choosing by remember { mutableStateOf(false) }
    var calendar by remember { mutableStateOf(false) }
    val choose: (LocalDate) -> Unit = { day ->
        choosing = false
        calendar = false
        store.calendar.selectDay(api, day, today, zone)
    }
    val camera = store.cameraFilter
    val sessionLost = LocalSessionLost.current
    val key = ReviewDayScope(camera, today, zone)
    val days = store.recordingDays[key]
    val picked = store.calendar.pickedDay
    LaunchedEffect(api, key, picked, choosing, LocalNow.current / FULL_EVERY_MS) { store.recordingDays.load(api, key) }
    val actions = rememberCoroutineScope()
    val previous = previousReviewDate(days, picked, today)
    val next = when (days) {
        null -> picked?.plusDays(1)?.takeIf { it <= today }
        else -> days.firstOrNull { picked != null && it > picked && it <= today }
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = {
            val refresh = if (days == null) null else store.recordingDays.load(api, key)
            if (refresh == null) {
                previous?.let(choose)
            } else {
                actions.launch {
                    refresh.join()
                    if (store.calendar.pickedDay == picked && store.cameraFilter == camera) {
                        previousReviewDate(store.recordingDays[key], picked, today)?.let(choose)
                    }
                }
            }
        }, enabled = previous != null) {
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, stringResource(R.string.timeline_previous_day))
        }
        TextButton(onClick = { choosing = true }, modifier = Modifier.weight(1f), contentPadding = PaddingValues(0.dp)) {
            Icon(Icons.Outlined.CalendarMonth, stringResource(R.string.review_pick_day))
            Text(status, Modifier.padding(start = 6.dp))
        }
        IconButton(onClick = { if (next != null) choose(next) else store.calendar.reset() }, enabled = picked != null) {
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, stringResource(R.string.timeline_next_day))
        }
    }
    if (calendar) CalendarDialog(store.calendar.pickedDay ?: today, today, { calendar = false }, choose)
    if (!choosing) return
    var summary by remember(api, zone, store.cameraFilter) { mutableStateOf<Remote<Map<LocalDate, DayCounts>>>(Remote.Loading) }
    LaunchedEffect(api, zone, store.cameraFilter) {
        summary = loadRemote({ sessionLost() }) { api.dayCounts(zone, store.cameraFilter) }
    }
    val counts = (summary as? Remote.Ready)?.value
    val dates = (counts.orEmpty().keys + days.orEmpty() + today + today.minusDays(1) + listOfNotNull(store.calendar.pickedDay)).filter {
        it <= today
    }.sortedDescending()
    AlertDialog(
        onDismissRequest = { choosing = false },
        title = { Text(stringResource(R.string.review_pick_day)) },
        text = {
            Column {
                if (summary is Remote.Failed) Text(stringResource(R.string.review_day_summary_failed))
                val list = rememberLazyListState()
                val index = dates.indexOf(store.calendar.pickedDay) + 1
                LaunchedEffect(index) { list.scrollToItem(index) }
                LazyColumn(state = list, modifier = Modifier.selectableGroup()) {
                    item {
                        PickerChoice(stringResource(R.string.rev_last_24_hours), store.calendar.pickedDay == null) {
                            choosing = false
                            store.calendar.reset()
                        }
                    }
                    items(dates, key = { it.toEpochDay() }) { date ->
                        val label = dayLabel(date, today).resolve()
                        val count = counts?.let { it[date]?.count(store.severity) ?: 0 }
                        PickerChoice(
                            if (count == null) label else stringResource(R.string.rev_day_count, label, count),
                            date == store.calendar.pickedDay,
                        ) { choose(date) }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                choosing = false
                calendar = true
            }) { Text(stringResource(R.string.review_other_day)) }
        },
        dismissButton = { TextButton(onClick = { choosing = false }) { Text(stringResource(R.string.cancel)) } },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CalendarDialog(selected: LocalDate, today: LocalDate, dismiss: () -> Unit, choose: (LocalDate) -> Unit) {
    val state = rememberDatePickerState(
        initialSelectedDateMillis = selected.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(),
        selectableDates = remember(today) {
            object : SelectableDates {
                override fun isSelectableDate(utcTimeMillis: Long) = isPickableDay(utcTimeMillis, today)
            }
        },
    )
    DatePickerDialog(
        onDismissRequest = dismiss,
        confirmButton = {
            TextButton(enabled = state.selectedDateMillis != null, onClick = {
                state.selectedDateMillis?.let { choose(Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate()) }
            }) { Text(stringResource(R.string.review_pick_day)) }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.cancel)) } },
    ) { DatePicker(state) }
}

@Composable
internal fun PickerChoice(label: String, selected: Boolean, horizontalPadding: Dp = 12.dp, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().selectable(selected, role = Role.RadioButton, onClick = onClick)
            .heightIn(min = 48.dp).padding(horizontal = horizontalPadding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(label, Modifier.weight(1f), color = Palette.TextPrimary, style = MaterialTheme.typography.bodyLarge)
        if (selected) Icon(Icons.Outlined.Check, contentDescription = null, tint = Palette.AccentText)
    }
}
