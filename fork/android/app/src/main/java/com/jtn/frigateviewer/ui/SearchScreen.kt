package com.jtn.frigateviewer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.SearchOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DateRangePicker
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.rememberDateRangePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import coil3.ImageLoader
import coil3.compose.AsyncImage
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.Session
import com.jtn.frigateviewer.data.TrackedObject
import com.jtn.frigateviewer.data.objectThumbnailUrl
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

/** Review items from any day, by date, camera and label, and by description when the server can. */
@Composable
fun SearchScreen(vm: AppViewModel, session: Session, imageLoader: ImageLoader) {
    val search = vm.search
    DisposableEffect(search) { onDispose(search::cancelOpening) }
    val inputs = search.inputs
    // A covered Search keeps its loaded pages and scroll position for Back.
    var visited by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(inputs) {
        val now = Instant.now()
        search.run(session.api, force = !visited && search.staleAt(now), now = now)
        visited = true
    }
    var started by remember { mutableStateOf(false) }
    LifecycleStartEffect(session) {
        val now = Instant.now()
        if (started && search.staleAt(now)) search.run(session.api, force = true, now = now)
        started = true
        onStopOrDispose {}
    }
    LaunchedEffect(Unit) { search.loadLabels(session.api) }

    Column(Modifier.fillMaxSize().background(Palette.Chrome)) {
        DetailHeader(stringResource(R.string.rev_search), onBack = { vm.nav.back() })
        if (vm.semanticSearch) DescriptionField(inputs.query) { search.inputs = inputs.copy(query = it) }
        SearchFilters(vm, search)
        TabSheet(Modifier.padding(top = 4.dp)) {
            RemoteContent(search.results, onRetry = { search.run(session.api, force = true) }) { hits ->
                PullToRefreshBox(isRefreshing = search.refreshing, onRefresh = { search.run(session.api, force = true) }) {
                    SearchResults(vm, session, imageLoader, hits)
                }
            }
        }
    }
}

@Composable
private fun DescriptionField(submitted: String, onSearch: (String) -> Unit) {
    val focus = LocalFocusManager.current
    var text by rememberSaveable { mutableStateOf(submitted) }
    OutlinedTextField(
        value = text,
        onValueChange = { text = it },
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        placeholder = { Text(stringResource(R.string.rev_search_placeholder)) },
        leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
        trailingIcon = {
            if (text.isNotEmpty()) {
                IconButton(onClick = {
                    text = ""
                    onSearch("")
                }) { Icon(Icons.Outlined.Close, contentDescription = stringResource(R.string.rev_clear)) }
            }
        },
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = {
            focus.clearFocus()
            onSearch(text)
        }),
    )
}

@Composable
private fun SearchFilters(vm: AppViewModel, search: ReviewSearch) {
    val inputs = search.inputs
    var pickingDates by remember { mutableStateOf(false) }
    ChipRow(SearchRange.entries, tick = {
        it != inputs.range || it == SearchRange.CUSTOM
    }, selected = { it == inputs.range }, label = { range ->
        if (range == SearchRange.CUSTOM && inputs.from != null) {
            dateSpan(inputs.from, inputs.to ?: inputs.from).resolve()
        } else {
            stringResource(range.label)
        }
    }) { range ->
        if (range == SearchRange.CUSTOM) pickingDates = true else search.inputs = inputs.copy(range = range)
    }
    val cameras = (vm.cameras as? Remote.Ready)?.value.orEmpty()
    ChipRow(cameras, selected = { it.name in inputs.cameras }, label = { it.label }) { camera ->
        search.inputs = inputs.copy(cameras = inputs.cameras.toggle(camera.name))
    }
    if (search.labels.isNotEmpty()) {
        ChipRow(search.labels, selected = { it in inputs.labels }, label = { displayObjectLabel(it) }) { label ->
            search.inputs = inputs.copy(labels = inputs.labels.toggle(label))
        }
    }
    if (pickingDates) {
        DatesDialog(inputs.from, inputs.to, onDismiss = { pickingDates = false }) { from, to ->
            pickingDates = false
            search.inputs = inputs.copy(range = SearchRange.CUSTOM, from = from, to = to)
        }
    }
}

private fun <T> Set<T>.toggle(value: T): Set<T> = if (value in this) this - value else this + value

@Composable
private fun <T> ChipRow(
    items: List<T>,
    selected: (T) -> Boolean,
    label: @Composable (T) -> String,
    tick: (T) -> Boolean = { true },
    onClick: (T) -> Unit,
) {
    val haptics = LocalHapticFeedback.current
    LazyRow(
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(items) { item ->
            val on = selected(item)
            FilterChip(
                selected = on,
                onClick = {
                    if (tick(item)) haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                    onClick(item)
                },
                label = { Text(label(item), maxLines = 1) },
                colors = chipColors(),
                border = chipBorder(on),
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DatesDialog(from: LocalDate?, to: LocalDate?, onDismiss: () -> Unit, onPick: (LocalDate, LocalDate) -> Unit) {
    val state = rememberDateRangePickerState(
        initialSelectedStartDateMillis = from?.atStartOfDay(ZoneOffset.UTC)?.toInstant()?.toEpochMilli(),
        initialSelectedEndDateMillis = to?.atStartOfDay(ZoneOffset.UTC)?.toInstant()?.toEpochMilli(),
        selectableDates = object : SelectableDates {
            override fun isSelectableDate(utcTimeMillis: Long) = isPickableDay(utcTimeMillis)
        },
    )

    // The picker's dates are midnight UTC whatever the time zone.
    fun day(millis: Long) = Instant.ofEpochMilli(millis).atZone(ZoneOffset.UTC).toLocalDate()
    DatePickerDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            val start = state.selectedStartDateMillis
            TextButton(
                onClick = { start?.let { onPick(day(it), day(state.selectedEndDateMillis ?: it)) } },
                enabled = start != null,
            ) { Text(stringResource(R.string.rev_search)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    ) {
        val title = stringResource(R.string.rev_search_days)
        DateRangePicker(state, Modifier.weight(1f), title = { Text(title, Modifier.padding(start = 24.dp, top = 16.dp)) })
    }
}

/**
 * Whether the picker's day at [utcTimeMillis], midnight UTC of that date, is no later
 * than [today] here. Comparing it with the current time instead would shut out today
 * east of UTC, before midnight UTC comes, and let in tomorrow west of it.
 */
internal fun isPickableDay(utcTimeMillis: Long, today: LocalDate = LocalDate.now()): Boolean =
    !Instant.ofEpochMilli(utcTimeMillis).atZone(ZoneOffset.UTC).toLocalDate().isAfter(today)

private fun dateSpan(from: LocalDate, to: LocalDate): UiText {
    val first = dayLabel(from.atStartOfDay(ZoneId.systemDefault()).toEpochSecond().toDouble())
    if (from == to) return first
    return uiText(R.string.search_date_span, first, dayLabel(to.atStartOfDay(ZoneId.systemDefault()).toEpochSecond().toDouble()))
}

@Composable
private fun SearchResults(vm: AppViewModel, session: Session, imageLoader: ImageLoader, hits: SearchHits) {
    if (hits.isEmpty) {
        EmptyState(
            Icons.Outlined.SearchOff,
            stringResource(R.string.rev_search_nothing),
            detail = stringResource(R.string.rev_search_nothing_detail),
        )
        return
    }
    val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 16.dp + bottom)) {
        val byDay = hits.reviews.groupBy { localDate(it.startTime) }
        byDay.forEach { (day, items) ->
            item(key = "day-${day.toEpochDay()}") { ResultDay(dayLabel(day).resolve(), items.size) }
            items(items, key = { it.id }) { item ->
                ReviewRow(item, vm.cameraLabel(item.camera), session, imageLoader, trackReviews = vm.trackReviews) {
                    vm.search.selectResult()
                    vm.openEvent(vm.reviewById(item.id) ?: item)
                }
            }
        }
        items(hits.objects, key = { it.id }) { found ->
            ObjectRow(
                found,
                found.title(vm.reviewStore.objectAttributes),
                vm.cameraLabel(found.camera),
                session,
                imageLoader,
                opening = vm.search.openingId == found.id,
            ) {
                vm.search.selectResult()
                vm.search.openObject(session.api, found) { item ->
                    if (vm.nav.overlays.lastOrNull() == Overlay.Search) vm.openEvent(vm.reviewById(item.id) ?: item)
                }
            }
        }
        if (hits.hasMore) {
            item {
                if (vm.search.loadingMore) {
                    LoadingLine(stringResource(R.string.search_loading_more), Modifier.padding(horizontal = 16.dp))
                } else {
                    TextButton(
                        onClick = { vm.search.more(session.api) },
                        enabled = !vm.search.refreshing,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.search_show_more)) }
                }
            }
        }
    }
}

@Composable
private fun ResultDay(day: String, count: Int) {
    Text(
        stringResource(R.string.rev_day_count, day, count),
        style = MaterialTheme.typography.labelLarge.merge(Tabular),
        color = Palette.TextSecondary,
        modifier = Modifier.padding(start = 20.dp, top = 14.dp, bottom = 6.dp).semantics { heading() },
    )
}

/** A tracked object found by its description: picture, what, the description, and where and when. */
@Composable
private fun ObjectRow(
    found: TrackedObject,
    title: String,
    cameraLabel: String,
    session: Session,
    imageLoader: ImageLoader,
    opening: Boolean,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            Modifier.width(96.dp).aspectRatio(1f).clip(RoundedCornerShape(10.dp)).background(Palette.SurfaceHigh),
            contentAlignment = Alignment.Center,
        ) {
            AsyncImage(
                model = session.api.objectThumbnailUrl(found.id),
                imageLoader = imageLoader,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
            if (opening) {
                val description = stringResource(R.string.search_opening_result)
                CircularProgressIndicator(
                    Modifier.background(Palette.Surface, RoundedCornerShape(50)).padding(6.dp).size(20.dp)
                        .semantics { contentDescription = description },
                    strokeWidth = 2.dp,
                )
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
            found.description?.let {
                Text(it, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            Text(
                stringResource(R.string.search_object_where, cameraLabel, dayLabel(found.startTime).resolve(), formatTime(found.startTime)),
                style = MaterialTheme.typography.bodySmall,
                color = Palette.TextSecondary,
            )
        }
    }
}
