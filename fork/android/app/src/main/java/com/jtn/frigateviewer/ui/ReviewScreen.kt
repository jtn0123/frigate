package com.jtn.frigateviewer.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.DoneAll
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.TaskAlt
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.Session
import com.jtn.frigateviewer.data.Severity
import java.time.Instant
import java.time.ZoneId

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun ReviewScreen(vm: AppViewModel, session: Session, imageLoader: ImageLoader) {
    val store = vm.reviewStore
    val source = store.listFetches
    val zone = ZoneId.systemDefault()
    val today = store.today(LocalNow.current, zone)
    val refresh: () -> Unit = {
        store.recordingDays.load(session.api, ReviewDayScope(store.cameraFilter, today, zone), refresh = true)
        source.refresh(session.api)
    }
    val items = vm.filteredReviews
    // Counted once per change of the list or filters, not each minute as the times move on.
    val counts = vm.reviewCounts
    val unreviewed = if (vm.trackReviews) counts.unreviewed else 0
    var confirmMarkAll by remember { mutableStateOf(false) }
    // Folded days are kept as dates (epoch days), not labels: after midnight "Today" is another day.
    var collapsedDays by rememberSaveable { mutableStateOf(emptyList<Long>()) }

    Column(Modifier.fillMaxSize()) {
        ReviewHeader(vm, session, unreviewed) { confirmMarkAll = true }

        val haptics = LocalHapticFeedback.current
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            val options = if (store.listNotice != null) {
                listOf(
                    Severity.ALERT to stringResource(R.string.cam_stat_alerts),
                    Severity.DETECTION to stringResource(R.string.cam_stat_detections),
                    Severity.ALL to stringResource(R.string.status_all),
                )
            } else {
                listOf(
                    Severity.ALERT to
                        pluralStringResource(R.plurals.rev_filter_alerts, counts.alerts, source.countLabel(counts.alerts)),
                    Severity.DETECTION to
                        pluralStringResource(
                            R.plurals.rev_filter_detections,
                            counts.detections,
                            source.countLabel(counts.detections),
                        ),
                    Severity.ALL to pluralStringResource(R.plurals.rev_filter_all, counts.all, source.countLabel(counts.all)),
                )
            }
            options.forEachIndexed { index, (severity, label) ->
                SegmentedButton(
                    selected = vm.severity == severity,
                    onClick = {
                        if (vm.severity != severity) haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                        vm.chooseReviewSeverity(severity)
                    },
                    shape = SegmentedButtonDefaults.itemShape(index, options.size),
                    colors = SegmentedButtonDefaults.colors(
                        activeContainerColor = MaterialTheme.colorScheme.primaryContainer,
                        activeContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        inactiveContainerColor = Color.Transparent,
                    ),
                    border = SegmentedButtonDefaults.borderStroke(
                        if (vm.severity == severity) Palette.AccentText else MaterialTheme.colorScheme.outline,
                    ),
                    icon = {},
                ) { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            }
        }

        val cameras = (vm.cameras as? Remote.Ready)?.value.orEmpty()
        val chips = rememberLazyListState()
        // Arriving from a camera's screen selects a chip that may be off to the right.
        LaunchedEffect(vm.cameraFilter, cameras) {
            val index = cameras.indexOfFirst { it.name == vm.cameraFilter }
            if (index >= 0) chips.animateScrollToItem(index + 1)
        }
        LazyRow(
            state = chips,
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item {
                val allCameras = stringResource(R.string.rev_all_cameras)
                FilterChip(selected = vm.cameraFilter == null, onClick = {
                    if (vm.cameraFilter != null) haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                    vm.cameraFilter = null
                }, label = { Text(allCameras) }, colors = chipColors(), border = chipBorder(vm.cameraFilter == null))
            }
            items(cameras, key = { it.name }) { camera ->
                FilterChip(
                    selected = vm.cameraFilter == camera.name,
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                        vm.cameraFilter = if (vm.cameraFilter == camera.name) null else camera.name
                    },
                    label = { Text(camera.label) },
                    colors = chipColors(),
                    border = chipBorder(vm.cameraFilter == camera.name),
                )
            }
        }

        TabSheet(Modifier.padding(top = 4.dp)) {
            val reviews = store.listReviews
            if (reviews is Remote.Ready) {
                val cachedAt = source.status.cachedAt
                if (cachedAt != null && source.olderFailure == null) CachedStatusLine(source.status, cachedAt, refresh)
            }
            RemoteContent(reviews, onRetry = refresh, placeholder = { ReviewListSkeleton() }) {
                PullToRefreshBox(isRefreshing = source.refreshing, onRefresh = refresh, modifier = Modifier.weight(1f)) {
                    val byDay = remember(items) { items.groupBy { localDate(it.startTime) } }
                    val list = rememberLazyListState()
                    LaunchedEffect(list) { vm.nav.tabReselected.collect { if (it == Tab.REVIEW) list.scrollToItem(0) } }
                    LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(bottom = 16.dp)) {
                        if (items.isEmpty() && store.listNotice == null) {
                            item { ReviewEmpty(vm, if (source.pageLimitReached) Modifier else Modifier.fillParentMaxSize()) }
                        }
                        byDay.forEach { (date, dayItems) ->
                            val day = date.toEpochDay()
                            val folded = day in collapsedDays
                            stickyHeader(key = "day-$day") {
                                // Read here, so the minute's tick draws the day labels again, not the whole tab.
                                DayHeader(
                                    dayLabel(date, store.today(LocalNow.current)).resolve(),
                                    dayItems.size,
                                    collapsed = folded,
                                    onToggle = { collapsedDays = if (folded) collapsedDays - day else collapsedDays + day },
                                    modifier = Modifier.background(MaterialTheme.colorScheme.background),
                                )
                            }
                            if (folded) return@forEach
                            items(dayItems, key = { it.id }) { item ->
                                ReviewRow(
                                    item,
                                    vm.cameraLabel(item.camera),
                                    session,
                                    imageLoader,
                                    trackReviews = vm.trackReviews,
                                    onSwipe = { vm.swipeReviewed(item) },
                                ) {
                                    vm.openEvent(item)
                                }
                            }
                        }
                        if (source.pageLimitReached) {
                            item { ShowOlderFooter(source) { source.showOlder(session.api) } }
                        }
                    }
                }
            }
        }
    }

    if (confirmMarkAll) {
        AlertDialog(
            onDismissRequest = { confirmMarkAll = false },
            title = { Text(uiPlural(R.plurals.rev_mark_all_title, unreviewed).resolve()) },
            text = { Text(stringResource(R.string.rev_mark_all_detail)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmMarkAll = false
                    vm.markAllReviewed()
                }) { Text(stringResource(R.string.rev_mark_reviewed)) }
            },
            dismissButton = { TextButton(onClick = { confirmMarkAll = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
private fun ReviewHeader(vm: AppViewModel, session: Session, unreviewed: Int, requestMarkAll: () -> Unit) {
    val store = vm.reviewStore
    val source = store.listFetches
    val zone = ZoneId.systemDefault()
    val today = store.today(LocalNow.current, zone)
    val selectedDay = store.calendar.pickedDay?.let { dayLabel(it, today).resolve() } ?: stringResource(R.string.rev_last_24_hours)
    val detail = when {
        store.listNotice != null -> store.listNotice?.resolve()
        !vm.trackReviews || (source.capped && unreviewed == 0) -> null
        unreviewed > 0 -> uiPlural(R.plurals.rev_subtitle_to_review, unreviewed).resolve()
        else -> stringResource(R.string.rev_subtitle_caught_up)
    }
    val status = detail?.let { stringResource(R.string.review_day_status, selectedDay, it) } ?: selectedDay
    ScreenHeader(
        title = stringResource(R.string.rev_tab_review),
        onBack = if (vm.nav.overlays.lastOrNull() is Overlay.CameraReviews) ({ vm.nav.back() }) else null,
        subtitle = null,
    ) {
        IconButton(onClick = { vm.nav.push(Overlay.Search) }) {
            Icon(Icons.Outlined.Search, contentDescription = stringResource(R.string.rev_search_older))
        }
        if (vm.trackReviews) {
            IconButton(onClick = { requestMarkAll() }, enabled = unreviewed > 0) {
                Icon(Icons.Outlined.DoneAll, contentDescription = stringResource(R.string.rev_mark_all))
            }
        }
    }
    ReviewDayPicker(store, session.api, today, zone, status)
}

internal fun ReviewStore.today(now: Long, zone: ZoneId = ZoneId.systemDefault()) =
    Instant.ofEpochMilli(fetches.serverNow(fallback = now)).atZone(zone).toLocalDate()

/** The selected filter takes the accent's tint, which stands out on the header band. */
@Composable
internal fun chipColors() = FilterChipDefaults.filterChipColors(
    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
    selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
)

/**
 * The selected filter is also ringed in the accent: in themes whose accent tint sits
 * close to the header band, the fill alone barely shows which one is on.
 */
@Composable
internal fun chipBorder(selected: Boolean) = FilterChipDefaults.filterChipBorder(
    enabled = true,
    selected = selected,
    borderColor = MaterialTheme.colorScheme.outline,
    selectedBorderColor = Palette.AccentText,
    selectedBorderWidth = 1.dp,
)

/** A day's label and count, a rule to the edge, and a chevron that folds the day away. */
@Composable
private fun DayHeader(day: String, count: Int, collapsed: Boolean, onToggle: () -> Unit, modifier: Modifier = Modifier) {
    val turn by animateFloatAsState(if (collapsed) 0f else 180f, label = "chevron")
    val state = stringResource(if (collapsed) R.string.rev_collapsed else R.string.rev_expanded)
    Row(
        modifier
            .fillMaxWidth()
            .toggleable(value = !collapsed, role = Role.Button, onValueChange = { onToggle() })
            .semantics(mergeDescendants = true) {
                stateDescription = state
                heading()
            }
            .heightIn(min = 48.dp)
            .padding(start = 20.dp, end = 16.dp, top = 14.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            stringResource(R.string.rev_day_count, day, count),
            style = MaterialTheme.typography.labelLarge.merge(Tabular),
            color = Palette.TextSecondary,
        )
        HorizontalDivider(Modifier.weight(1f), color = Palette.Outline)
        Icon(
            Icons.Outlined.ExpandMore,
            contentDescription = null,
            tint = Palette.TextSecondary,
            modifier = Modifier.size(18.dp).rotate(turn),
        )
    }
}

/** An empty list, offering to widen the filters that emptied it. */
@Composable
private fun ReviewEmpty(vm: AppViewModel, modifier: Modifier) {
    val source = vm.reviewStore.listFetches
    val what = when (vm.severity) {
        Severity.ALERT -> stringResource(R.string.rev_empty_alerts)
        Severity.DETECTION -> stringResource(R.string.rev_empty_detections)
        Severity.ALL -> stringResource(R.string.rev_empty_all)
    }
    val camera = vm.cameraFilter?.let(vm::cameraLabel)
    EmptyState(
        Icons.Outlined.TaskAlt,
        if (source.capped) {
            stringResource(R.string.status_no_matches)
        } else if (camera != null) {
            stringResource(R.string.rev_empty_on_camera, what, camera)
        } else {
            what
        },
        modifier = modifier,
        detail = source.limitNotice?.resolve() ?: stringResource(
            if (vm.reviewStore.calendar.bounded) R.string.rev_empty_detail else R.string.review_empty_rolling,
        ),
        tint = Palette.Ok,
        action = when {
            camera != null -> EmptyAction(stringResource(R.string.rev_show_all_cameras)) { vm.cameraFilter = null }
            vm.severity != Severity.ALL -> EmptyAction(stringResource(R.string.rev_show_everything)) {
                vm.chooseReviewSeverity(Severity.ALL)
            }
            else -> null
        },
    )
}

@Composable
private fun ShowOlderFooter(source: ReviewFetches, onShowOlder: () -> Unit) {
    val failure = source.olderFailure
    if (failure != null) {
        val message = if (failure.isUnreachable) {
            stringResource(R.string.status_cant_reach)
        } else {
            stringResource(R.string.review_show_older_failed)
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Outlined.CloudOff, contentDescription = null, tint = Palette.Alert, modifier = Modifier.size(18.dp))
            Text(
                message,
                style = MaterialTheme.typography.bodySmall,
                color = Palette.TextSecondary,
                modifier = Modifier.weight(1f).padding(start = 8.dp),
            )
            TextButton(onClick = onShowOlder, enabled = !source.refreshing) { Text(stringResource(R.string.retry)) }
        }
    } else {
        TextButton(
            onClick = onShowOlder,
            enabled = !source.refreshing,
            modifier = Modifier.fillMaxWidth(),
        ) { Text(stringResource(R.string.review_show_older)) }
    }
}

@Composable
internal fun ReviewStore.qualifyCounts(label: String): String =
    pageLimitNotice?.takeIf { activityNotice == null }?.let {
        stringResource(R.string.status_partial_counts, label, it.resolve())
    } ?: label

@Composable
internal fun ReviewStore.countLabel(count: Int) = if (capped) stringResource(R.string.rev_badge_more, count) else count.toString()

@Composable
private fun ReviewFetches.countLabel(count: Int) = if (capped) stringResource(R.string.rev_badge_more, count) else count.toString()
