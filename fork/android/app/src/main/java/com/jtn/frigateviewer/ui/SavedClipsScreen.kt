package com.jtn.frigateviewer.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.VideoLibrary
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.ExportInfo
import com.jtn.frigateviewer.data.ExportStatus
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.Session
import com.jtn.frigateviewer.data.deleteExport
import com.jtn.frigateviewer.data.exportInfo
import com.jtn.frigateviewer.data.exportUrl
import com.jtn.frigateviewer.data.savedExports
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
internal fun SavedClipsScreen(vm: AppViewModel, session: Session, playingId: String?) {
    if (playingId != null) {
        SavedClipPlayer(vm, session, playingId)
        return
    }
    val api = remember(session.client) { session.api }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val lost = LocalSessionLost.current
    var rows by remember(api) { mutableStateOf<Remote<List<ExportInfo>>>(Remote.Loading) }
    var refresh by remember { mutableIntStateOf(0) }
    var confirmId by rememberSaveable { mutableStateOf<String?>(null) }
    var deleting by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<UiText?>(null) }
    LaunchedEffect(api, refresh, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            var previous = emptyList<ExportInfo>()
            do {
                rows = loadRemote({ lost() }) { api.savedExports(previous) }
                previous = (rows as? Remote.Ready)?.value.orEmpty()
                if (previous.none { it.inProgress }) break
                delay(2_000)
            } while (true)
        }
    }
    Column(Modifier.fillMaxSize().background(Palette.Chrome)) {
        DetailHeader(stringResource(R.string.saved_clips), onBack = vm.nav::back) {
            IconButton(onClick = { refresh++ }) { Icon(Icons.Outlined.Refresh, stringResource(R.string.refresh)) }
        }
        TabSheet {
            Column {
                ClipSortLabel()
                message?.let { Text(it.resolve(), Modifier.padding(16.dp), color = Palette.Alert) }
                RemoteContent(rows, onRetry = { refresh++ }) { items ->
                    if (items.isEmpty()) EmptyState(Icons.Outlined.VideoLibrary, stringResource(R.string.clips_empty))
                    LazyColumn(Modifier.navigationBarsPadding()) {
                        items(items, key = { it.id }) { clip ->
                            SavedClipRow(
                                clip,
                                vm.cameraLabel(clip.camera),
                                vm.clips.states[clip.downloadKey],
                                onPlay = { vm.nav.push(Overlay.SavedClips(clip.id)) },
                                onDownload = { share -> vm.clips.download(api, clip, share) },
                                onDelete = {
                                    if (vm.controls.adminRole ==
                                        false
                                    ) {
                                        message = uiText(R.string.clips_delete_forbidden)
                                    } else {
                                        confirmId = clip.id
                                    }
                                },
                                deleteEnabled = deleting == null,
                            )
                        }
                    }
                }
            }
        }
    }
    val target = (rows as? Remote.Ready)?.value?.find { it.id == confirmId }
    if (target != null) {
        AlertDialog(
            onDismissRequest = { confirmId = null },
            title = { Text(stringResource(R.string.clips_confirm_delete, target.name.ifBlank { target.id })) },
            dismissButton = { TextButton(onClick = { confirmId = null }) { Text(stringResource(R.string.cancel)) } },
            confirmButton = {
                TextButton(onClick = {
                    confirmId = null
                    deleting = target.id
                    scope.launch {
                        val result = loadRemote({ lost() }) { api.deleteExport(target.id) }
                        message = (result as? Remote.Failed)?.failure?.deleteMessage()
                        deleting = null
                        refresh++
                    }
                }) { Text(stringResource(R.string.clips_delete), color = Palette.Alert) }
            },
        )
    }
}

internal fun Failure.deleteMessage() = when (this) {
    Failure.Forbidden, is Failure.Refused -> uiText(R.string.clips_delete_forbidden)
    is Failure.Http -> reason?.let(UiText::Plain) ?: when (code) {
        400 -> uiText(R.string.clips_delete_in_use)
        404 -> uiText(R.string.clips_unavailable)
        else -> clipMessage
    }
    else -> clipMessage
}

@Composable
internal fun ClipSortLabel() {
    Text(stringResource(R.string.clips_sort_order), Modifier.padding(horizontal = 16.dp, vertical = 8.dp), color = Palette.TextSecondary)
}

@Composable
private fun clipActionLabel(
    @StringRes action: Int,
    name: String,
) = stringResource(R.string.clips_named_action, stringResource(action), name)

@Composable
internal fun SavedClipRow(
    clip: ExportInfo,
    cameraLabel: String,
    download: ClipState?,
    onPlay: () -> Unit,
    onDownload: (Boolean) -> Unit,
    onDelete: () -> Unit,
    deleteEnabled: Boolean,
) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        val name = clip.name.ifBlank { clip.id }
        Text(name, style = MaterialTheme.typography.titleMedium)
        Text(cameraLabel, style = MaterialTheme.typography.bodyMedium)
        clip.date?.let { date ->
            Text(stringResource(R.string.clip_date_time, dayLabel(date).resolve(), formatClock(date)), color = Palette.TextSecondary)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            val status = when (clip.status) {
                ExportStatus.READY -> R.string.clips_ready
                ExportStatus.PREPARING -> R.string.clips_pending
                ExportStatus.FAILED -> R.string.clips_failed
            }
            Text(stringResource(status), Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
            FlowRow {
                if (clip.status == ExportStatus.READY) {
                    IconButton(onClick = onPlay) { Icon(Icons.Outlined.PlayArrow, clipActionLabel(R.string.clips_play, name)) }
                    IconButton(onClick = { onDownload(false) }, enabled = !download.busy && download !is ClipState.Saved) {
                        Icon(Icons.Outlined.Download, clipActionLabel(R.string.clips_download, name))
                    }
                    IconButton(onClick = { onDownload(true) }, enabled = !download.busy) {
                        val share = if (download is ClipState.Saved) R.string.rev_share else R.string.clips_save_share
                        Icon(Icons.Outlined.Share, clipActionLabel(share, name))
                    }
                }
                if (!clip.inProgress && !clip.failedJob) {
                    IconButton(onClick = onDelete, enabled = deleteEnabled && !download.busy) {
                        Icon(Icons.Outlined.Delete, clipActionLabel(R.string.clips_delete, name))
                    }
                }
            }
        }
        if (download != null) ClipStatus(download)
    }
    HorizontalDivider()
}

@Composable
private fun SavedClipPlayer(vm: AppViewModel, session: Session, id: String) {
    var clip by remember(id, session.client) { mutableStateOf<Remote<ExportInfo?>>(Remote.Loading) }
    var attempt by remember { mutableIntStateOf(0) }
    val lost = LocalSessionLost.current
    LaunchedEffect(id, session.client, attempt) { clip = loadRemote({ lost() }) { session.api.exportInfo(id) } }
    val ready = (clip as? Remote.Ready)?.value
    if (ready?.status == ExportStatus.READY) {
        val url = session.api.exportUrl(ready).toString()
        PlaybackLayout(
            vm,
            url,
            session,
            vm.cameraByName(ready.camera)?.aspectRatio ?: (16f / 9f),
            ready.name.ifBlank { ready.id },
            playback = rememberVodPlayback(session, url, exportMp4 = true),
        ) { Text(vm.cameraLabel(ready.camera)) }
    } else {
        Column {
            DetailHeader(stringResource(R.string.saved_clips), onBack = vm.nav::back)
            RemoteContent(clip, onRetry = { attempt++ }) {
                EmptyState(Icons.Outlined.VideoLibrary, stringResource(R.string.clips_unavailable))
            }
        }
    }
}
