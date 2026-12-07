package com.jtn.frigateviewer.ui

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BrokenImage
import androidx.compose.material.icons.outlined.DoneAll
import androidx.compose.material.icons.outlined.PlayCircleOutline
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import coil3.ImageLoader
import coil3.compose.AsyncImage
import coil3.compose.AsyncImagePainter
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.ReviewItem
import com.jtn.frigateviewer.data.Session
import com.jtn.frigateviewer.data.thumbnailUrl
import kotlinx.coroutines.launch

/** One review item: thumbnail with severity and duration, what, where and when. */
@Composable
fun ReviewRow(
    item: ReviewItem,
    cameraLabel: String,
    session: Session,
    imageLoader: ImageLoader,
    showCamera: Boolean = true,
    trackReviews: Boolean = true,
    retryKey: Int = 0,
    onSwipe: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    if (onSwipe == null || !trackReviews || item.reviewed) {
        ReviewRowContent(item, cameraLabel, session, imageLoader, showCamera, trackReviews, retryKey, swipeAction = null, onClick)
        return
    }
    SwipeToReview(onSwipe) {
        ReviewRowContent(item, cameraLabel, session, imageLoader, showCamera, trackReviews, retryKey, swipeAction = onSwipe, onClick)
    }
}

/**
 * A row that marks its item reviewed when swiped past [SWIPE_THRESHOLD] of its
 * width either way, with a tick once far enough, then springs back.
 */
@Composable
private fun SwipeToReview(onSwipe: () -> Unit, content: @Composable () -> Unit) {
    val state = rememberSwipeToDismissBoxState(positionalThreshold = { it * SWIPE_THRESHOLD })
    val haptics = LocalHapticFeedback.current
    val armed = state.targetValue != SwipeToDismissBoxValue.Settled
    LaunchedEffect(armed) {
        if (armed) haptics.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
    }
    val scope = rememberCoroutineScope()
    SwipeToDismissBox(
        state = state,
        onDismiss = {
            onSwipe()
            scope.launch { state.reset() }
        },
        backgroundContent = {
            val fromStart = state.dismissDirection == SwipeToDismissBoxValue.StartToEnd
            Row(
                Modifier
                    .fillMaxSize()
                    .padding(horizontal = 8.dp, vertical = 2.dp)
                    .clip(RoundedCornerShape(20.dp))
                    .background(if (armed) MaterialTheme.colorScheme.primaryContainer else Palette.Surface)
                    .padding(horizontal = 24.dp),
                horizontalArrangement = if (fromStart) Arrangement.Start else Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val tint = if (armed) MaterialTheme.colorScheme.onPrimaryContainer else Palette.TextSecondary
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(Icons.Outlined.DoneAll, contentDescription = null, tint = tint)
                    Text(stringResource(R.string.rev_reviewed), style = MaterialTheme.typography.labelSmall, color = tint)
                }
            }
        },
    ) { content() }
}

@Composable
private fun ReviewRowContent(
    item: ReviewItem,
    cameraLabel: String,
    session: Session,
    imageLoader: ImageLoader,
    showCamera: Boolean,
    trackReviews: Boolean,
    retryKey: Int,
    swipeAction: (() -> Unit)?,
    onClick: () -> Unit,
) {
    // Without review tracking every item looks the same, as if none were reviewed.
    val reviewed = trackReviews && item.reviewed
    val peek = LocalReviewPeek.current
    val owner = remember(item.id) { Any() }
    val interactions = remember(item.id) { MutableInteractionSource() }
    DisposableEffect(peek, owner) { onDispose { peek.close(owner) } }
    LaunchedEffect(interactions) {
        interactions.interactions.collect {
            if (it is PressInteraction.Release || it is PressInteraction.Cancel) peek.release(owner)
        }
    }
    val title = item.title(LocalObjectAttributes.current)
    val where = whereLine(item, cameraLabel, showCamera).resolve()
    val res = LocalResources.current
    val thumbnailUrl = session.api.thumbnailUrl(item)
    var thumbnailFailed by remember(thumbnailUrl, imageLoader) { mutableStateOf(false) }
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 2.dp)
            .clip(RoundedCornerShape(20.dp))
            .background(MaterialTheme.colorScheme.background)
            .clearAndSetSemantics {
                role = Role.Button
                contentDescription = buildString {
                    val severity = res.getString(if (item.isAlert) R.string.rev_row_alert else R.string.rev_row_detection)
                    append(res.getString(R.string.rev_row_title, title, severity))
                    // The severity is already said; the line only names it when nothing else is known.
                    if (where.isNotEmpty() && !where.equals(severity, ignoreCase = true)) {
                        append(res.getString(R.string.list_part, where))
                    }
                    item.data.summary?.let { append(res.getString(R.string.list_part, it)) }
                    append(res.getString(R.string.list_part, formatTime(item.startTime)))
                    val length = if (item.isOngoing) {
                        uiText(R.string.event_in_progress)
                    } else {
                        uiText(R.string.event_length, formatDuration(item.startTime, item.endTime))
                    }
                    append(res.getString(R.string.list_part, length.resolve(res)))
                    if (trackReviews) {
                        val state = res.getString(if (item.reviewed) R.string.rev_row_reviewed else R.string.rev_row_not_reviewed)
                        append(res.getString(R.string.list_part, state))
                    }
                    if (thumbnailFailed) {
                        append(res.getString(R.string.list_part, res.getString(R.string.rev_thumbnail_unavailable)))
                    }
                }
                onClick {
                    onClick()
                    true
                }
                onLongClick(res.getString(R.string.review_quick_peek)) {
                    peek.open(owner, held = false)
                    true
                }
                // The swipe, for those who cannot swipe.
                if (swipeAction != null) {
                    customActions = listOf(
                        CustomAccessibilityAction(res.getString(R.string.rev_mark_reviewed)) {
                            swipeAction()
                            true
                        },
                    )
                }
            }
            .combinedClickable(
                interactionSource = interactions,
                indication = LocalIndication.current,
                onLongClick = { peek.open(owner, held = true) },
                onClick = onClick,
            )
            .padding(8.dp)
            // Large text makes the row taller rather than cutting it off.
            .heightIn(min = THUMB_HEIGHT),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.height(THUMB_HEIGHT).aspectRatio(16f / 9f)) {
            ReviewThumbnail(
                url = thumbnailUrl,
                imageLoader = imageLoader,
                reviewed = reviewed,
                retryKey = retryKey,
                onFailedChanged = { thumbnailFailed = it },
            )
            if (peek.owner === owner) {
                ReviewPeekPopup(session, item.id, peek.held) { peek.close(owner) }
            }
            SeverityDot(
                item.isAlert,
                Modifier.align(Alignment.TopStart).padding(6.dp).border(1.5.dp, Color(0x99000000), CircleShape),
            )
            OverlayTag(
                formatDuration(item.startTime, item.endTime).resolve(),
                Modifier.align(Alignment.BottomEnd).padding(4.dp),
                color = if (item.isOngoing) Palette.Live else Color.White,
            )
        }
        Column(Modifier.weight(1f).padding(start = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            val lines = if (LocalDensity.current.fontScale > 1.3f) 2 else 1
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    title,
                    style = MaterialTheme.typography.bodyLarge,
                    color = if (reviewed) Palette.TextSecondary else Palette.TextPrimary,
                    fontWeight = FontWeight.Medium,
                    maxLines = lines,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    shortTime(item.startTime, LocalNow.current).resolve(),
                    style = MaterialTheme.typography.bodySmall.merge(Tabular),
                    color = Palette.TextSecondary,
                    modifier = Modifier.padding(start = 8.dp),
                )
            }
            item.data.summary?.let {
                Text(it, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (where.isNotEmpty()) {
                Text(
                    where,
                    style = MaterialTheme.typography.bodyMedium,
                    color = Palette.TextSecondary,
                    maxLines = lines,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        IconButton(onClick = { peek.open(owner, held = false) }) {
            Icon(Icons.Outlined.PlayCircleOutline, stringResource(R.string.review_quick_peek), tint = Palette.TextSecondary)
        }
    }
}

/**
 * The row's second line: the camera, when the list mixes cameras, and the zones. The time
 * is already on the first line, so without either it names the severity, and when the title
 * already does that it is left out.
 */
internal fun whereLine(item: ReviewItem, cameraLabel: String, showCamera: Boolean): UiText {
    val parts = buildList {
        if (showCamera) add(cameraLabel)
        addAll(item.data.zones.map { it.replace('_', ' ') })
    }
    if (parts.isNotEmpty()) return UiText.Plain(parts.joinToString(" · "))
    // The title is the server's severity word when nothing was labeled, so it is compared with that.
    val severity = if (item.isAlert) "alert" else "detection"
    if (item.title().equals(severity, ignoreCase = true)) return UiText.Plain("")
    return uiText(if (item.isAlert) R.string.rev_alert else R.string.rev_detection)
}

/**
 * A review row's thumbnail: keeps seen pictures visible from the session's memory cache
 * during an outage, shows a placeholder icon when a picture never loaded, and retries failed
 * pictures at most once per recovery (including one that was still loading when recovery ran).
 */
@Composable
private fun ReviewThumbnail(
    url: String,
    imageLoader: ImageLoader,
    reviewed: Boolean,
    retryKey: Int,
    onFailedChanged: (Boolean) -> Unit,
) {
    var state by remember(url, imageLoader) { mutableStateOf<AsyncImagePainter.State>(AsyncImagePainter.State.Empty) }
    var attempt by remember(url, imageLoader) { mutableIntStateOf(0) }
    var attemptRetryKey by remember(url, imageLoader) { mutableIntStateOf(retryKey) }
    LaunchedEffect(retryKey, state) {
        if (state is AsyncImagePainter.State.Error && retryKey > attemptRetryKey) {
            attemptRetryKey = retryKey
            attempt++
        }
    }
    val alpha = if (reviewed) REVIEWED_ALPHA else 1f
    Box(
        Modifier
            .fillMaxSize()
            .alpha(alpha)
            .clip(RoundedCornerShape(12.dp))
            .background(Palette.Surface),
        contentAlignment = Alignment.Center,
    ) {
        // Reviewed items fade back so the ones still to look at stand out. Only the picture
        // fades: faded text would fall below a readable contrast, so it turns grey instead.
        key(attempt) {
            AsyncImage(
                model = url,
                imageLoader = imageLoader,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                onState = {
                    state = it
                    onFailedChanged(it is AsyncImagePainter.State.Error)
                },
                modifier = Modifier
                    .fillMaxSize()
                    .then(if (state is AsyncImagePainter.State.Success) Modifier.testTag(THUMBNAIL_LOADED_TAG) else Modifier),
            )
        }
        if (state is AsyncImagePainter.State.Error) {
            Icon(
                Icons.Outlined.BrokenImage,
                contentDescription = stringResource(R.string.rev_thumbnail_unavailable),
                tint = Palette.TextSecondary,
                modifier = Modifier
                    .size(24.dp)
                    .testTag(THUMBNAIL_PLACEHOLDER_TAG),
            )
        }
    }
}

internal const val THUMBNAIL_LOADED_TAG = "review-thumbnail-loaded"
internal const val THUMBNAIL_PLACEHOLDER_TAG = "review-thumbnail-placeholder"

private const val REVIEWED_ALPHA = 0.55f
private val THUMB_HEIGHT = 68.dp
private const val SWIPE_THRESHOLD = 0.58f
