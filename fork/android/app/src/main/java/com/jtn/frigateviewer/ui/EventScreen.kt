package com.jtn.frigateviewer.ui

import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Done
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.SkipNext
import androidx.compose.material.icons.outlined.SkipPrevious
import androidx.compose.material.icons.outlined.Timeline
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.Camera
import com.jtn.frigateviewer.data.ReviewItem
import com.jtn.frigateviewer.data.Session
import com.jtn.frigateviewer.data.reviewVodUrl
import com.jtn.frigateviewer.data.vodUrl

/** A review item's recording, with what happened and previous/next navigation. */
@Composable
fun EventScreen(vm: AppViewModel, session: Session, item: ReviewItem, imageLoader: ImageLoader) {
    val source = vm.nav.overlays.lastOrNull { it is Overlay.CameraDetail || it is Overlay.CameraReviews || it == Overlay.Search }
    val found = if (source == Overlay.Search) vm.search.objectFor(item.id) else null
    val title = item.title(vm.reviewStore.objectAttributes)
    val details = eventObjects(session.api, item, found)
    val camera = vm.cameraByName(item.camera)
    val clock = LocalClock.current
    val openTimeline = {
        vm.nav.push(Overlay.Timeline(item.camera, item.startTime.toLong(), eventEnd = item.endTime?.toLong() ?: clock() / 1000))
    }

    PlaybackLayout(
        vm = vm,
        // An ongoing event's range ends "now"; fix it per item so neither recomposing
        // nor the event ending while it plays starts the recording again from the top.
        url = remember(item.id) { session.api.reviewVodUrl(item) },
        session = session,
        aspectRatio = camera?.aspectRatio ?: (16f / 9f),
        title = vm.cameraLabel(item.camera),
        missingVideo = if (item.canShowExpiredStill(LocalNow.current)) {
            { EventStill(session.api, item, imageLoader) }
        } else {
            null
        },
        actions = {
            MomentButton { vm.nav.push(Overlay.Moment(item.startTime.toLong())) }
            if (camera != null && isLandscape()) {
                IconButton(onClick = openTimeline) {
                    Icon(Icons.Outlined.Timeline, contentDescription = stringResource(R.string.timeline_before_after))
                }
            }
            if (vm.clips.available) {
                IconButton(
                    onClick = { vm.clips.shareSnapshot(session.api, item, vm.cameraLabel(item.camera)) },
                    // Fetching the snapshot can take a moment; one tap shares it once.
                    enabled = item.id !in vm.clips.sharingSnapshots,
                ) {
                    Icon(Icons.Outlined.Share, contentDescription = stringResource(R.string.rev_share_snapshot))
                }
                EventClipAction(vm, session, item)
            }
            // With "mark reviewed when opened" on, it already is; otherwise this is the way to.
            if (vm.trackReviews && !item.reviewed) {
                val feedback = LocalHapticFeedback.current
                IconButton(onClick = {
                    feedback.performHapticFeedback(HapticFeedbackType.SegmentTick)
                    vm.markReviewed(item)
                }, enabled = item.id !in vm.reviewStore.pendingMarks) {
                    Icon(Icons.Outlined.Done, contentDescription = stringResource(R.string.rev_mark_reviewed))
                }
            }
        },
        steps = if (source == Overlay.Search) {
            searchEventSteps(vm, session, item)
        } else {
            val list = if (source is Overlay.CameraDetail) vm.reviewsFor(item.camera) else vm.filteredReviews
            val (older, newer) = adjacentReviews(list, item)
            Steps(previous = older?.let { { vm.showEvent(it) } }, next = newer?.let { { vm.showEvent(it) } })
        },
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title, style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
            if (vm.trackReviews && item.reviewed) {
                val unmark = stringResource(R.string.review_mark_unreviewed)
                Pill(
                    stringResource(R.string.rev_reviewed),
                    Palette.TextSecondary,
                    modifier = Modifier.clip(CircleShape).clickable(
                        role = Role.Button,
                        onClickLabel = unmark,
                        enabled = item.id !in vm.reviewStore.pendingMarks,
                    ) { vm.reviewStore.markReviewed(session.api, listOf(item), reviewed = false) }.minimumInteractiveComponentSize(),
                )
            }
        }
        details.filter { it.subLabels.isNotEmpty() || it.plates.isNotEmpty() }.map { it.title(vm.reviewStore.objectAttributes) }
            .distinct().filter { it != title }.forEach { Text(it) }
        (listOfNotNull(item.data.summary) + details.mapNotNull { it.description }).distinct().forEach { Text(it) }
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Pill(
                stringResource(if (item.isAlert) R.string.rev_alert else R.string.rev_detection),
                if (item.isAlert) Palette.Alert else Palette.Detection,
                dot = true,
            )
            Text(eventWhen(item).resolve(), style = MaterialTheme.typography.bodyMedium.merge(Tabular), color = Palette.TextSecondary)
        }
        if (camera != null) {
            OutlinedButton(
                onClick = openTimeline,
                colors = ButtonDefaults.outlinedButtonColors(contentColor = Palette.TextPrimary),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Outlined.Timeline, contentDescription = null, modifier = Modifier.padding(end = 6.dp))
                Text(stringResource(R.string.timeline_before_after))
            }
        }
        if (item.data.zones.isNotEmpty()) {
            SectionLabel(stringResource(R.string.rev_zones))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                item.data.zones.forEach { zone -> Chip(zone.replace('_', ' ')) }
            }
        }
        vm.clips.states[item.id]?.let { state ->
            ClipStatus(state, onSavedClips = { vm.nav.push(Overlay.SavedClips()) }, onShare = { vm.clips.shareClip(item) })
        }
        if (camera != null && vm.nav.overlays.filterIsInstance<Overlay.CameraDetail>().lastOrNull()?.camera != camera.name) {
            OutlinedButton(
                onClick = { vm.nav.openCamera(camera.name) },
                colors = ButtonDefaults.outlinedButtonColors(contentColor = Palette.TextPrimary),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Outlined.Videocam, contentDescription = null)
                Text(stringResource(R.string.rev_watch_live, camera.label))
            }
        }
    }
}

/** "Last 15 minutes" or "Last hour": how much a recording of [minutes] covers. */
internal fun recordingLabel(minutes: Int): UiText =
    if (minutes < 60) uiPlural(R.plurals.last_minutes, minutes) else uiPlural(R.plurals.last_hours, minutes / 60)

/** A continuous stretch of recordings ending when it was opened. */
@Composable
fun RecordingScreen(vm: AppViewModel, session: Session, camera: Camera, minutes: Int, end: Long) {
    val start = end - minutes * 60L
    val label = recordingLabel(minutes).resolve()
    PlaybackLayout(
        vm = vm,
        url = session.api.vodUrl(camera.name, start, end),
        session = session,
        aspectRatio = camera.aspectRatio,
        title = camera.label,
    ) {
        Text(label, style = MaterialTheme.typography.headlineSmall)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Fact(stringResource(R.string.rev_from), formatClock(start.toDouble()), Modifier.weight(1f))
            Fact(stringResource(R.string.rev_to), formatClock(end.toDouble()), Modifier.weight(1f))
        }
    }
}

/**
 * Video on top and details below in portrait; video alone, fullscreen, in landscape,
 * with the [actions] and [steps] laid over it so neither is lost there.
 */
@Composable
internal fun PlaybackLayout(
    vm: AppViewModel,
    url: String,
    session: Session,
    aspectRatio: Float,
    title: String,
    actions: @Composable RowScope.() -> Unit = {},
    steps: Steps? = null,
    frameCamera: String = title,
    exportMp4: Boolean = false,
    playback: VodPlayback? = null,
    detailsKey: String = url,
    missingVideo: (@Composable () -> Unit)? = null,
    fullscreenDetails: Boolean = false,
    revealDetails: Boolean = false,
    details: @Composable () -> Unit,
) {
    val ownedOutage = if (playback == null) {
        rememberOutageAwareVodPlayback(vm, session, url, exportMp4 = exportMp4)
    } else {
        null
    }
    val activePlayback = playback ?: checkNotNull(ownedOutage).playback
    val landscape = isLandscape()
    val setFullscreen = rememberFullscreenToggle()
    ImmersiveEffect(landscape)
    // Back leaves fullscreen before it leaves the recording.
    FullscreenBackHandler(landscape, setFullscreen)

    var showDetails by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(landscape, revealDetails) {
        if (landscape && revealDetails) showDetails = true
    }
    if (landscape) {
        Column(Modifier.fillMaxSize().background(Color.Black)) {
            Box(Modifier.fillMaxWidth().weight(1f)) {
                VodVideo(activePlayback, Modifier.fillMaxSize(), missingVideo, vm.media, frameCamera, fullscreenBar = true)
                // One row, so a long title ends short of the actions rather than under them. The
                // shade keeps white icons legible over a bright picture.
                Row(
                    Modifier.fillMaxWidth().background(TopShade).safeDrawingPadding().padding(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val dispatcher = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
                    OverlayIconButton(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.rev_back)) {
                        dispatcher?.onBackPressed()
                    }
                    Text(
                        title,
                        color = Color.White,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    CompositionLocalProvider(LocalContentColor provides Color.White) { actions() }
                    if (fullscreenDetails) {
                        val label = if (showDetails) R.string.timeline_hide_controls else R.string.timeline_show_controls
                        IconToggleButton(checked = showDetails, onCheckedChange = { showDetails = it }) {
                            Icon(Icons.Outlined.Timeline, stringResource(label), tint = Color.White)
                        }
                    }
                    OverlayIconButton(Icons.Filled.FullscreenExit, stringResource(R.string.rev_exit_fullscreen)) { setFullscreen(false) }
                }
                // Clear of the player's own controls, which sit in the middle and along the bottom.
                steps?.let {
                    StepButton(
                        Icons.Outlined.SkipPrevious,
                        stringResource(it.previousLabel),
                        it.previous,
                        it.loadingPrevious,
                        Modifier.align(Alignment.CenterStart),
                    )
                    StepButton(
                        Icons.Outlined.SkipNext,
                        stringResource(it.nextLabel),
                        it.next,
                        it.loadingNext,
                        Modifier.align(Alignment.CenterEnd),
                    )
                }
            }
            if (fullscreenDetails && showDetails) {
                Column(
                    Modifier.fillMaxWidth()
                        .heightIn(max = LocalWindowInfo.current.containerDpSize.height * 0.5f)
                        .background(Palette.Chrome).safeDrawingPadding().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
                ) { details() }
            } else if (!fullscreenDetails && ownedOutage?.showInlineUnreachable == true) {
                RetryLine(
                    stringResource(R.string.status_cant_reach),
                    Modifier.fillMaxWidth().background(Palette.Chrome).safeDrawingPadding().padding(horizontal = 16.dp),
                    onRetry = ownedOutage.retryUnreachable,
                )
            }
        }
        return
    }

    // The header band and sheet of the tabs, with the video set into the band.
    Column(Modifier.fillMaxSize().background(Palette.Chrome)) {
        DetailHeader(title, onBack = { vm.nav.back() }, actions = actions)
        Box(
            Modifier
                .padding(horizontal = 12.dp)
                .fillMaxWidth()
                .heightIn(max = 480.dp)
                .aspectRatio(aspectRatio, matchHeightConstraintsFirst = aspectRatio < 1f)
                .align(Alignment.CenterHorizontally)
                .clip(RoundedCornerShape(20.dp))
                .background(Color.Black),
        ) {
            VodVideo(activePlayback, Modifier.fillMaxSize(), missingVideo, vm.media, frameCamera)
            Box(Modifier.align(Alignment.TopEnd)) {
                OverlayIconButton(Icons.Filled.Fullscreen, stringResource(R.string.rev_fullscreen)) { setFullscreen(true) }
            }
        }
        TabSheet(Modifier.padding(top = 12.dp)) {
            if (ownedOutage?.showInlineUnreachable == true) {
                RetryLine(
                    stringResource(R.string.status_cant_reach),
                    Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
                    onRetry = ownedOutage.retryUnreachable,
                )
            }
            // Each item opens at the top of its details, though stepping keeps the screen.
            key(detailsKey) {
                Column(
                    Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) { details() }
            }
            // Stepping through items stays in reach of the thumb however long the details run.
            Row(
                Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = if (steps != null) 10.dp else 0.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) { steps?.let { StepBar(it) } }
        }
    }
}

/** Older and Newer as full buttons, under the details. */
@Composable
private fun RowScope.StepBar(steps: Steps) {
    OutlinedButton(
        onClick = { steps.previous?.invoke() },
        enabled = steps.previous != null,
        colors = ButtonDefaults.outlinedButtonColors(contentColor = Palette.TextPrimary),
        modifier = Modifier.weight(1f),
    ) {
        StepIcon(Icons.Outlined.SkipPrevious, steps.loadingPrevious)
        Text(stringResource(steps.previousLabel))
    }
    OutlinedButton(
        onClick = { steps.next?.invoke() },
        enabled = steps.next != null,
        colors = ButtonDefaults.outlinedButtonColors(contentColor = Palette.TextPrimary),
        modifier = Modifier.weight(1f),
    ) {
        Text(stringResource(steps.nextLabel))
        StepIcon(Icons.Outlined.SkipNext, steps.loadingNext)
    }
}

/** A step over fullscreen video, at an edge: a 48dp target, dimmed at an end of the list. */
@Composable
private fun StepButton(icon: ImageVector, description: String, onClick: (() -> Unit)?, loading: Boolean, modifier: Modifier) {
    IconButton(
        onClick = { onClick?.invoke() },
        enabled = onClick != null,
        colors = IconButtonDefaults.iconButtonColors(contentColor = Color.White),
        modifier = modifier.safeDrawingPadding().padding(8.dp).semantics { contentDescription = description },
    ) {
        Box(Modifier.clip(RoundedCornerShape(8.dp)).background(Color(0x99000000)).padding(5.dp)) {
            StepIcon(icon, loading)
        }
    }
}

/** Darkens the top of fullscreen video behind its title and actions. */
private val TopShade = Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.6f), Color.Transparent))

/** How saving the clip is going, and a way to share it once saved. */
@Composable
internal fun ClipStatus(state: ClipState, onSavedClips: (() -> Unit)? = null, onShare: (() -> Unit)? = null) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Palette.Surface).padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            when (state) {
                ClipState.Preparing, ClipState.Downloading -> CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                is ClipState.Saved -> Icon(Icons.Outlined.CheckCircle, contentDescription = null, tint = Palette.Ok)
                is ClipState.Failed -> Icon(Icons.Outlined.ErrorOutline, contentDescription = null, tint = Palette.Alert)
            }
            Text(
                when (state) {
                    ClipState.Preparing -> stringResource(R.string.clip_preparing)
                    ClipState.Downloading -> stringResource(R.string.clip_saving)
                    is ClipState.Saved -> stringResource(R.string.clip_saved)
                    is ClipState.Failed -> state.message.clipFailureText(androidx.compose.ui.platform.LocalResources.current)
                },
                style = MaterialTheme.typography.bodyMedium,
                color = Palette.TextPrimary,
                modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        if (state is ClipState.Saved) {
            FlowRow(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
                onSavedClips?.let { TextButton(onClick = it) { Text(stringResource(R.string.saved_clips)) } }
                onShare?.let { TextButton(onClick = it) { Text(stringResource(R.string.rev_share)) } }
            }
        }
    }
}

@Composable
private fun Fact(label: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier.clip(RoundedCornerShape(12.dp)).background(Palette.Surface).padding(12.dp)) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = Palette.TextSecondary)
        Text(value, style = MaterialTheme.typography.titleMedium.merge(Tabular))
    }
}

@Composable
private fun Chip(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.clip(RoundedCornerShape(8.dp)).background(Palette.SurfaceHigh).padding(horizontal = 10.dp, vertical = 5.dp),
    )
}

/** A rounded tag in [color], with a dot when it names a severity. */
@Composable
private fun Pill(text: String, color: Color, modifier: Modifier = Modifier, dot: Boolean = false) {
    Row(
        modifier.clip(CircleShape).background(color.copy(alpha = PILL_TINT)).padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (dot) Box(Modifier.size(7.dp).clip(CircleShape).background(color))
        Text(text, style = MaterialTheme.typography.labelMedium, color = color)
    }
}

/** When an item happened and for how long, on one line: "Today · 9:35:12 PM · 0:12 long". */
internal fun eventWhen(item: ReviewItem, today: java.time.LocalDate = java.time.LocalDate.now()): UiText {
    val length = if (item.isOngoing) {
        uiText(R.string.event_in_progress)
    } else {
        uiText(R.string.event_length, formatDuration(item.startTime, item.endTime))
    }
    return uiText(R.string.event_when, dayLabel(item.startTime, today), formatClock(item.startTime), length)
}

private const val PILL_TINT = 0.16f
