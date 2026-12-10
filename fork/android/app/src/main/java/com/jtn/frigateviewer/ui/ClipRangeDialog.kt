package com.jtn.frigateviewer.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.Camera
import com.jtn.frigateviewer.data.ClipRange
import com.jtn.frigateviewer.data.ClipRequest
import com.jtn.frigateviewer.data.ReviewItem
import com.jtn.frigateviewer.data.Session
import com.jtn.frigateviewer.work.rememberClipPermissionRequest

@Composable
internal fun EventClipAction(vm: AppViewModel, session: Session, item: ReviewItem) {
    val clock = LocalClock.current
    var openedAt by rememberSaveable(item.id) { mutableStateOf<Long?>(null) }
    val requestPermission = rememberClipPermissionRequest()
    SaveClipButton(enabled = !vm.clips.states[item.id].busy) { openedAt = clock() / 1000 }
    openedAt?.let { now ->
        ClipRangeDialog(
            start = item.startTime.toLong(),
            end = item.endTime?.toLong() ?: now,
            now = now,
            ongoing = item.endTime == null,
            onDismiss = { openedAt = null },
        ) { range ->
            openedAt = null
            if (vm.clips.save(session.api, item, vm.cameraLabel(item.camera), range) != null) requestPermission()
        }
    }
}

@Composable
internal fun TimelineClipAction(vm: AppViewModel, session: Session, camera: Camera, positionReady: Boolean, position: () -> Long) {
    if (!vm.clips.available) return
    val clock = LocalClock.current
    var anchor by rememberSaveable(camera.name) { mutableStateOf<Long?>(null) }
    var now by rememberSaveable { mutableStateOf(0L) }
    val requestPermission = rememberClipPermissionRequest()
    val key = timelineClipKey(camera.name)
    SaveClipButton(enabled = positionReady && !vm.clips.states[key].busy) {
        now = clock() / 1000
        anchor = position()
    }
    anchor?.let { at ->
        ClipRangeDialog(at, at, now, onDismiss = { anchor = null }) { range ->
            anchor = null
            val name = clipName(camera.label, range)
            val request =
                ClipRequest("$key/${range.start}/${range.end}", camera.name, range.start, range.end, name, cameraLabel = camera.label)
            if (vm.clips.save(session.api, key, request) != null) requestPermission()
        }
    }
}

internal fun timelineClipKey(camera: String) = "timeline/$camera"

@Composable
private fun SaveClipButton(enabled: Boolean, onClick: () -> Unit) {
    IconButton(onClick = onClick, enabled = enabled) {
        Icon(Icons.Outlined.Download, contentDescription = stringResource(R.string.rev_save_clip))
    }
}

/** Signed offsets can trim past an event edge as well as extend it. */
internal fun offsetRange(start: Long, end: Long, startOffset: String, endOffset: String): ClipRange? {
    val from = start + (startOffset.toIntOrNull() ?: return null)
    val to = end + (endOffset.toIntOrNull() ?: return null)
    return ClipRange(from, to)
}

internal fun ClipRange?.validationError(now: Long): Int? = when {
    this == null -> R.string.clip_invalid_offset
    start < 0 || end <= start -> R.string.clip_invalid_range
    !valid -> R.string.clip_too_long
    end > now + CLOCK_TOLERANCE_SECONDS -> R.string.clip_future_end
    else -> null
}

@Composable
internal fun ClipRangeDialog(
    start: Long,
    end: Long,
    now: Long,
    ongoing: Boolean = false,
    onDismiss: () -> Unit,
    onSave: (ClipRange) -> Unit,
) {
    // Hoisted above LockAwareDialog so locking and unlocking keeps what the user typed.
    var from by rememberSaveable(start) { mutableStateOf((-minOf(PADDING_SECONDS, start)).toString()) }
    var to by rememberSaveable(end) { mutableStateOf((if (ongoing) -LIVE_EDGE_SECONDS else PADDING_SECONDS).toString()) }
    LockAwareDialog(onDismissRequest = onDismiss) {
        ClipRangeForm(start, end, now, ongoing, from, { from = it }, to, { to = it }, onDismiss, onSave)
    }
}

@Composable
internal fun ClipRangeForm(
    start: Long,
    end: Long,
    now: Long,
    ongoing: Boolean = false,
    onDismiss: () -> Unit,
    onSave: (ClipRange) -> Unit,
) {
    var from by rememberSaveable(start) { mutableStateOf((-minOf(PADDING_SECONDS, start)).toString()) }
    var to by rememberSaveable(end) { mutableStateOf((if (ongoing) -LIVE_EDGE_SECONDS else PADDING_SECONDS).toString()) }
    ClipRangeForm(start, end, now, ongoing, from, { from = it }, to, { to = it }, onDismiss, onSave)
}

@Composable
private fun ClipRangeForm(
    start: Long,
    end: Long,
    now: Long,
    ongoing: Boolean,
    from: String,
    onFromChange: (String) -> Unit,
    to: String,
    onToChange: (String) -> Unit,
    onDismiss: () -> Unit,
    onSave: (ClipRange) -> Unit,
) {
    val haptics = LocalHapticFeedback.current
    val range = offsetRange(start, end, from, to)
    val error = range.validationError(now)
    Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(stringResource(R.string.rev_save_clip), style = MaterialTheme.typography.headlineSmall)
            Column(
                Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(stringResource(R.string.clip_offset_hint), style = MaterialTheme.typography.bodyMedium)
                if (ongoing) Text(stringResource(R.string.clip_ongoing_hint), style = MaterialTheme.typography.bodyMedium)
                RangeEdge(start, from, true, error != null, onFromChange)
                RangeEdge(end, to, false, error != null, onToChange)
                if (error == null && range != null) {
                    Text(
                        stringResource(R.string.clip_length, clipLength((range.end - range.start).toInt()).resolve()),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                if (error != null) {
                    Text(
                        stringResource(error),
                        Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        color = Palette.Alert,
                    )
                }
                Text(stringResource(R.string.clip_gallery_note), style = MaterialTheme.typography.bodySmall, color = Palette.TextSecondary)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
                TextButton(enabled = error == null, onClick = {
                    range?.let {
                        haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                        onSave(it)
                    }
                }) { Text(stringResource(R.string.clip_confirm_save)) }
            }
        }
    }
}

@Composable
private fun RangeEdge(anchor: Long, offset: String, start: Boolean, invalid: Boolean, onChange: (String) -> Unit) {
    Column {
        val label = stringResource(if (start) R.string.clip_start_offset else R.string.clip_end_offset)
        OutlinedTextField(
            value = offset,
            onValueChange = onChange,
            label = { Text(label) },
            singleLine = true,
            isError = invalid,
            modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, imeAction = if (start) ImeAction.Next else ImeAction.Done),
            supportingText = {
                offset.toIntOrNull()?.let {
                    val time = (anchor + it).toDouble()
                    Text(stringResource(R.string.clip_date_time, dayLabel(time).resolve(), formatClock(time)))
                }
            },
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            itemVerticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
        ) {
            Text(stringResource(if (start) R.string.clip_earlier else R.string.clip_later), style = MaterialTheme.typography.bodySmall)
            listOf(
                Triple(30, R.string.clip_30s, R.string.clip_30s_spoken),
                Triple(60, R.string.clip_1m, R.string.clip_1m_spoken),
                Triple(300, R.string.clip_5m, R.string.clip_5m_spoken),
            ).forEach { (seconds, title, spoken) ->
                val duration = stringResource(title)
                val description =
                    stringResource(if (start) R.string.clip_start_earlier else R.string.clip_end_later, stringResource(spoken))
                AssistChip(
                    onClick = { onChange((if (start) -seconds else seconds).toString()) },
                    modifier = Modifier.semantics { contentDescription = description },
                    label = { Text(duration) },
                )
            }
        }
    }
}

private const val CLOCK_TOLERANCE_SECONDS = 3 * 60L
