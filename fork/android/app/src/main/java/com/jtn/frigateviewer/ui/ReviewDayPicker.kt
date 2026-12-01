package com.jtn.frigateviewer.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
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

@Composable
internal fun ReviewDayPicker(store: ReviewStore, api: FrigateApi, today: LocalDate, zone: ZoneId) {
    var choosing by remember { mutableStateOf(false) }
    var calendar by remember { mutableStateOf(false) }
    val choose: (LocalDate) -> Unit = { day ->
        choosing = false
        calendar = false
        store.calendar.selectDay(api, day, today, zone)
    }
    IconButton(onClick = { choosing = true }) {
        Icon(Icons.Outlined.CalendarMonth, contentDescription = stringResource(R.string.review_pick_day))
    }
    if (calendar) CalendarDialog(store.calendar.pickedDay ?: today, today, { calendar = false }, choose)
    if (!choosing) return
    var summary by remember(api, zone, store.cameraFilter) { mutableStateOf<Remote<Map<LocalDate, DayCounts>>>(Remote.Loading) }
    val sessionLost = LocalSessionLost.current
    LaunchedEffect(api, zone, store.cameraFilter) {
        summary = loadRemote({ sessionLost() }) { api.dayCounts(zone, store.cameraFilter) }
    }
    val counts = (summary as? Remote.Ready)?.value
    val dates = (counts.orEmpty().keys + today + today.minusDays(1) + listOfNotNull(store.calendar.pickedDay)).filter {
        it <= today
    }.sortedDescending()
    AlertDialog(
        onDismissRequest = { choosing = false },
        title = { Text(stringResource(R.string.review_pick_day)) },
        text = {
            Column {
                if (summary is Remote.Failed) Text(stringResource(R.string.review_day_summary_failed))
                LazyColumn {
                    item {
                        Text(
                            stringResource(R.string.rev_last_24_hours),
                            Modifier.fillMaxWidth().clickable {
                                choosing = false
                                store.calendar.reset()
                            }.padding(12.dp),
                        )
                    }
                    items(dates, key = { it.toEpochDay() }) { date ->
                        val label = dayLabel(date, today).resolve()
                        val count = counts?.let { it[date]?.count(store.severity) ?: 0 }
                        Text(
                            if (count == null) label else stringResource(R.string.rev_day_count, label, count),
                            Modifier.fillMaxWidth().clickable { choose(date) }.padding(12.dp),
                        )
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
