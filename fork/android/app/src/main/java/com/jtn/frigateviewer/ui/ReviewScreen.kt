package com.jtn.frigateviewer.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.LayoutDirection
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
        if (vm.remoteAccess?.unreachable == true) vm.remoteAccess.check(reusePending = true)
        val inOutage = vm.hasUnreachableCameraLoad || vm.remoteAccess?.unreachable == true
        if (inOutage && !vm.cameraStatus.refreshing && !vm.startup.reading) vm.refreshCamerasSilently()
    }
    ObserveSharedOutage(vm)
    val sharedOutage = vm.remoteAccess?.unreachable == true || vm.hasUnreachableCameraLoad
    val unconfirmedListTimeout = source.status.isUnconfirmedTimeout(vm.feed) && !sharedOutage
    val listNotice = store.listNotice(serverUnreachable = sharedOutage)
        .takeUnless { unconfirmedListTimeout && store.listReviews is Remote.Ready }
    val effectiveNotice = listNotice ?: if (sharedOutage) uiText(R.string.status_cant_reach) else null
    val items = vm.filteredReviews
    // Counted once per change of the list or filters, not each minute as the times move on.
    val counts = vm.reviewCounts
    val unreviewed = if (vm.trackReviews) counts.unreviewed else 0
    var confirmMarkAll by remember { mutableStateOf(false) }
    // Folded days are kept as dates (epoch days), not labels: after midnight "Today" is another day.
    var collapsedDays by rememberSaveable { mutableStateOf(emptyList<Long>()) }
    var thumbnailRetry by remember { mutableIntStateOf(0) }
    var hadOutage by remember { mutableStateOf(false) }
    val outage = effectiveNotice != null
    LaunchedEffect(outage) {
        if (outage) {
            hadOutage = true
        } else if (hadOutage) {
            hadOutage = false
            thumbnailRetry++
        }
    }

    val reviews = store.listReviews
    val cachedAt = store.listCachedAt.takeUnless { unconfirmedListTimeout }
    val showBanner = reviews is Remote.Ready && source.olderFailure == null && (cachedAt != null || sharedOutage)

    Column(Modifier.fillMaxSize()) {
        ReviewHeader(vm, session, unreviewed, effectiveNotice, showBanner) { confirmMarkAll = true }

        val haptics = LocalHapticFeedback.current
        SeverityFilterRow(
            selected = vm.severity,
            counts = if (effectiveNotice != null) null else counts,
            capped = source.capped,
            onSelect = { severity ->
                if (vm.severity != severity) haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                vm.chooseReviewSeverity(severity)
            },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            trackReviews = vm.trackReviews,
        )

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
            if (showBanner) {
                val bannerAt = cachedAt ?: store.lastSyncedAt.takeIf { sharedOutage }
                val now = maxOf(LocalNow.current, source.lastFailedAt ?: 0L)
                val updatedAt = bannerAt ?: now
                val unreachable = sharedOutage
                val failed = sharedOutage || source.status.lastFailure != null
                CompositionLocalProvider(LocalNow provides now) {
                    RetryLine(
                        cachedStatusText(updatedAt = updatedAt, unreachable = unreachable, failed = failed),
                        Modifier.padding(horizontal = 16.dp),
                        onRetry = refresh,
                    )
                }
            }
            RemoteContent(
                reviews,
                onRetry = refresh,
                placeholder = { ReviewListSkeleton() },
                unreachableAsServerOutage = sharedOutage,
            ) {
                PullToRefreshBox(isRefreshing = source.refreshing, onRefresh = refresh, modifier = Modifier.weight(1f)) {
                    val byDay = remember(items) { items.groupBy { localDate(it.startTime) } }
                    val list = rememberLazyListState()
                    LaunchedEffect(list) { vm.nav.tabReselected.collect { if (it == Tab.REVIEW) list.scrollToItem(0) } }
                    LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(bottom = 16.dp)) {
                        if (items.isEmpty() && effectiveNotice == null) {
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
                                    retryKey = thumbnailRetry,
                                    onSwipe = { vm.swipeReviewed(item) },
                                ) {
                                    vm.openEvent(item)
                                }
                            }
                        }
                        if (source.pageLimitReached) {
                            item {
                                ShowOlderFooter(source, sharedOutage) {
                                    source.showOlder(session.api)
                                    val inOutage = vm.hasUnreachableCameraLoad || vm.remoteAccess?.unreachable == true
                                    if (inOutage && !vm.cameraStatus.refreshing && !vm.startup.reading) vm.refreshCamerasSilently()
                                }
                            }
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
private fun ReviewHeader(
    vm: AppViewModel,
    session: Session,
    unreviewed: Int,
    notice: UiText?,
    showBanner: Boolean,
    requestMarkAll: () -> Unit,
) {
    val store = vm.reviewStore
    val zone = ZoneId.systemDefault()
    val today = store.today(LocalNow.current, zone)
    val selectedDay = store.calendar.pickedDay?.let { dayLabel(it, today).resolve() } ?: stringResource(R.string.rev_last_24_hours)
    // When the cached banner already shows the notice, omit the duplicate from the day line without falling back to "All caught up".
    val rawDetail = store.headerDetail(vm.trackReviews, notice)
    val detail = rawDetail?.takeUnless { showBanner && it == notice }?.resolve()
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
    ReviewDayPicker(store, session.api, today, zone, status, hideLimitNotice = notice != null)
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
private fun ShowOlderFooter(source: ReviewFetches, serverUnreachable: Boolean, onShowOlder: () -> Unit) {
    val failure = source.olderFailure
    if (failure != null) {
        val message = if (serverUnreachable && failure.isUnreachable) {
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

/**
 * Severity filter segments that keep every label and count readable: equal thirds when each
 * fits on one line, content-weighted on one line or two wrapped lines when needed, and stacked
 * vertically when large text on a narrow screen would otherwise break a word. Uses
 * [BoxWithConstraints], so it must not sit under an `IntrinsicSize` parent.
 */
@Composable
internal fun SeverityFilterRow(
    selected: Severity,
    counts: ReviewCounts?,
    capped: Boolean,
    onSelect: (Severity) -> Unit,
    modifier: Modifier = Modifier,
    trackReviews: Boolean = true,
) {
    val options = if (counts == null) {
        listOf(
            Severity.ALERT to stringResource(R.string.cam_stat_alerts),
            Severity.DETECTION to stringResource(R.string.cam_stat_detections),
            Severity.ALL to stringResource(R.string.status_all),
        )
    } else {
        val countText: @Composable (Int) -> String = { count ->
            if (capped) stringResource(R.string.rev_badge_more, count) else count.toString()
        }
        val alertsCount = if (trackReviews) counts.unreviewedAlerts else counts.alerts
        val detectionsCount = if (trackReviews) counts.unreviewedDetections else counts.detections
        val allCount = if (trackReviews) counts.unreviewedAll else counts.all
        listOf(
            Severity.ALERT to pluralStringResource(R.plurals.rev_filter_alerts, alertsCount, countText(alertsCount)),
            Severity.DETECTION to
                pluralStringResource(R.plurals.rev_filter_detections, detectionsCount, countText(detectionsCount)),
            Severity.ALL to pluralStringResource(R.plurals.rev_filter_all, allCount, countText(allCount)),
        )
    }
    val textStyle = MaterialTheme.typography.labelLarge
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    BoxWithConstraints(modifier.selectableGroup()) {
        val borderPx = with(density) { SEVERITY_SEGMENT_BORDER.roundToPx() }
        val horizontalPaddingPx = with(density) { SEVERITY_SEGMENT_HORIZONTAL_PADDING.roundToPx() }
        val slackPx = with(density) { SEVERITY_SEGMENT_MEASURE_SLACK.roundToPx() }
        val minHeightPx = with(density) { SEVERITY_SEGMENT_MIN_HEIGHT.roundToPx() }
        val extraPerSegment = horizontalPaddingPx * 2 + slackPx
        val singleLineWidths = options.map { (_, label) ->
            (measurer.measure(label, style = textStyle, maxLines = 1, softWrap = false).size.width + extraPerSegment)
                .coerceAtLeast(minHeightPx)
        }
        val wrappedWidths = options.map { (_, label) ->
            val longestWord = label.split(' ').filter(String::isNotEmpty).maxOfOrNull { word ->
                measurer.measure(word, style = textStyle, maxLines = 1, softWrap = false).size.width
            } ?: 0
            (longestWord + extraPerSegment).coerceAtLeast(minHeightPx)
        }
        val totalBudget = if (constraints.hasBoundedWidth) {
            constraints.maxWidth + (options.size - 1) * borderPx
        } else {
            singleLineWidths.sum()
        }
        val spread: (List<Int>) -> List<Int> = { base ->
            val extra = totalBudget - base.sum()
            val perItem = extra / base.size
            val remainder = extra % base.size
            base.mapIndexed { index, width -> width + perItem + if (index < remainder) 1 else 0 }
        }
        val equalShare = totalBudget / options.size
        val horizontalWidths = when {
            singleLineWidths.all { it <= equalShare } -> spread(List(options.size) { 0 })
            singleLineWidths.sum() <= totalBudget -> spread(singleLineWidths)
            wrappedWidths.sum() <= totalBudget -> spread(wrappedWidths)
            else -> null
        }
        val selectedIndex = options.indexOfFirst { it.first == selected }
        val horizontal = horizontalWidths != null
        val corner = if (horizontal) SEVERITY_SEGMENT_CORNER_HORIZONTAL else SEVERITY_SEGMENT_CORNER_VERTICAL
        val selectedBorderColor = Palette.AccentText
        val selectedBounds = remember { SelectedSegmentBounds() }
        val segmentShape: (Int) -> androidx.compose.ui.graphics.Shape = { index ->
            when {
                index == 0 && horizontal -> RoundedCornerShape(topStart = corner, bottomStart = corner)
                index == options.lastIndex && horizontal -> RoundedCornerShape(topEnd = corner, bottomEnd = corner)
                index == 0 -> RoundedCornerShape(topStart = corner, topEnd = corner)
                index == options.lastIndex -> RoundedCornerShape(bottomStart = corner, bottomEnd = corner)
                else -> RectangleShape
            }
        }
        Layout(
            modifier = Modifier.drawWithContent {
                drawContent()
                if (selectedIndex in options.indices && selectedBounds.width > 0f && selectedBounds.height > 0f) {
                    val stroke = SEVERITY_SEGMENT_BORDER.toPx()
                    val half = stroke / 2f
                    val drawLeft = if (layoutDirection == LayoutDirection.Rtl) {
                        size.width - selectedBounds.left - selectedBounds.width
                    } else {
                        selectedBounds.left
                    }
                    val insetCorner = (corner.toPx() - half).coerceAtLeast(0f)
                    val insetShape = when {
                        selectedIndex == 0 && horizontal -> RoundedCornerShape(topStart = insetCorner, bottomStart = insetCorner)
                        selectedIndex == options.lastIndex && horizontal ->
                            RoundedCornerShape(topEnd = insetCorner, bottomEnd = insetCorner)
                        selectedIndex == 0 -> RoundedCornerShape(topStart = insetCorner, topEnd = insetCorner)
                        selectedIndex == options.lastIndex ->
                            RoundedCornerShape(bottomStart = insetCorner, bottomEnd = insetCorner)
                        else -> RectangleShape
                    }
                    val insetSize = Size(
                        (selectedBounds.width - stroke).coerceAtLeast(0f),
                        (selectedBounds.height - stroke).coerceAtLeast(0f),
                    )
                    translate(left = drawLeft + half, top = selectedBounds.top + half) {
                        drawOutline(
                            outline = insetShape.createOutline(insetSize, layoutDirection, this),
                            color = selectedBorderColor,
                            style = Stroke(width = stroke),
                        )
                    }
                }
            },
            content = {
                options.forEachIndexed { index, (severity, label) ->
                    val isSelected = severity == selected
                    val shape = segmentShape(index)
                    val borderColor = if (isSelected) selectedBorderColor else MaterialTheme.colorScheme.outline
                    val backgroundColor = if (isSelected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent
                    val contentColor = if (isSelected) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    }
                    Box(
                        modifier = Modifier
                            .background(backgroundColor, shape)
                            .border(SEVERITY_SEGMENT_BORDER, borderColor, shape)
                            .clip(shape)
                            .selectable(
                                selected = isSelected,
                                role = Role.RadioButton,
                                onClick = { onSelect(severity) },
                            )
                            .padding(
                                horizontal = SEVERITY_SEGMENT_HORIZONTAL_PADDING,
                                vertical = SEVERITY_SEGMENT_VERTICAL_PADDING,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            label,
                            style = textStyle,
                            color = contentColor,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            },
        ) { measurables, layoutConstraints ->
            if (horizontalWidths != null) {
                val height = measurables.indices.maxOf { i ->
                    measurables[i].minIntrinsicHeight(horizontalWidths[i])
                }.coerceAtLeast(minHeightPx)
                val placeables = measurables.mapIndexed { i, measurable ->
                    measurable.measure(Constraints.fixed(horizontalWidths[i], height))
                }
                val totalWidth = horizontalWidths.sum() - (horizontalWidths.size - 1).coerceAtLeast(0) * borderPx
                layout(totalWidth, height) {
                    var x = 0
                    placeables.forEachIndexed { i, placeable ->
                        // Place all segments at the same zIndex so screen-reader traversal stays in left-to-right order.
                        placeable.placeRelative(x, 0)
                        if (i == selectedIndex) {
                            selectedBounds.set(x.toFloat(), 0f, placeable.width.toFloat(), placeable.height.toFloat())
                        }
                        x += placeable.width - borderPx
                    }
                }
            } else {
                val width = layoutConstraints.maxWidth
                val placeables = measurables.map { measurable ->
                    measurable.measure(Constraints(minWidth = width, maxWidth = width, minHeight = minHeightPx))
                }
                val totalHeight = placeables.sumOf { it.height } - (placeables.size - 1).coerceAtLeast(0) * borderPx
                layout(width, totalHeight) {
                    var y = 0
                    placeables.forEachIndexed { i, placeable ->
                        placeable.placeRelative(0, y)
                        if (i == selectedIndex) {
                            selectedBounds.set(0f, y.toFloat(), placeable.width.toFloat(), placeable.height.toFloat())
                        }
                        y += placeable.height - borderPx
                    }
                }
            }
        }
    }
}

/** Written during placement and read during draw; selection changes recompose and re-place it before draw. */
private class SelectedSegmentBounds {
    var left = 0f
    var top = 0f
    var width = 0f
    var height = 0f

    fun set(left: Float, top: Float, width: Float, height: Float) {
        this.left = left
        this.top = top
        this.width = width
        this.height = height
    }
}

private val SEVERITY_SEGMENT_CORNER_HORIZONTAL = 24.dp
private val SEVERITY_SEGMENT_CORNER_VERTICAL = 16.dp
private val SEVERITY_SEGMENT_MIN_HEIGHT = 48.dp
private val SEVERITY_SEGMENT_HORIZONTAL_PADDING = 8.dp
private val SEVERITY_SEGMENT_VERTICAL_PADDING = 8.dp
private val SEVERITY_SEGMENT_MEASURE_SLACK = 2.dp
private val SEVERITY_SEGMENT_BORDER = 1.dp

@Composable
internal fun ReviewStore.qualifyCounts(label: String): String =
    pageLimitNotice?.takeIf { activityNotice == null }?.let {
        stringResource(R.string.status_partial_counts, label, it.resolve())
    } ?: label

@Composable
internal fun ReviewStore.countLabel(count: Int) = if (capped) stringResource(R.string.rev_badge_more, count) else count.toString()
