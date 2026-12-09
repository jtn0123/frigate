package com.jtn.frigateviewer.ui

import android.content.ActivityNotFoundException
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.SmartDisplay
import androidx.compose.material.icons.outlined.VideoLibrary
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.EXPORT_POLL_MS
import com.jtn.frigateviewer.data.ExportInfo
import com.jtn.frigateviewer.data.ExportStatus
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.Session
import com.jtn.frigateviewer.data.deleteExport
import com.jtn.frigateviewer.data.exportInfo
import com.jtn.frigateviewer.data.exportUrl
import com.jtn.frigateviewer.work.playPhoneCopy
import java.net.HttpURLConnection.HTTP_NOT_FOUND
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

@Composable
internal fun SavedClipsScreen(vm: AppViewModel, session: Session, playingId: String?) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var copyRevision by remember { mutableIntStateOf(0) }
    LaunchedEffect(lifecycle, vm.media) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            vm.media?.exportChanges()?.collect { copyRevision++ }
        }
    }
    if (playingId != null) {
        SavedClipPlayer(vm, session, playingId, copyRevision)
        return
    }
    val api = remember(session.client) { session.api }
    val scope = rememberCoroutineScope()
    val lost = LocalSessionLost.current
    val list = vm.clips.savedList
    val scroll = rememberLazyListState()
    var refresh by remember { mutableIntStateOf(0) }
    // Opening the screen reads the list afresh; back from a clip opened in it, the pages read so far stay.
    var opened by rememberSaveable { mutableStateOf(false) }
    var confirmId by rememberSaveable { mutableStateOf<String?>(null) }
    var deleting by remember { mutableStateOf<String?>(null) }
    var refreshing by remember { mutableStateOf(false) }
    LaunchedEffect(api, refresh, lifecycle) {
        var replace = !opened || refresh > 0
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            refreshing = refresh > 0
            list.load(api, replace)
            refreshing = false
            replace = false
            opened = true
            // A clip of older footage than the pages reach is listed once its export is known.
            launch { snapshotFlow { vm.clips.startedExports }.collect { list.addStarted(api, it) } }
            // Clips still being made are followed, whichever page or start brought them in. The
            // state is read afresh each time, so the loop waits, not spins, once none is.
            while (true) {
                snapshotFlow { list.pending }.first { it }
                delay(EXPORT_POLL_MS)
                list.poll(api)
            }
        }
    }
    LaunchedEffect(api, list, scroll, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            snapshotFlow { list.wantsOlder && scroll.nearEnd(list.rows.size, hasFooter = list.older != null) }
                .collect { wanted -> if (wanted) launch { list.loadOlder(api) } }
        }
    }
    Column(Modifier.fillMaxSize().background(Palette.Chrome)) {
        DetailHeader(stringResource(R.string.saved_clips), onBack = vm.nav::back) {
            IconButton(onClick = { refresh++ }) { Icon(Icons.Outlined.Refresh, stringResource(R.string.refresh)) }
        }
        TabSheet {
            RemoteContent(list.pages, onRetry = { refresh++ }) { pages ->
                PullToRefreshBox(isRefreshing = refreshing, onRefresh = { refresh++ }, modifier = Modifier.fillMaxSize()) {
                    if (pages.rows.isEmpty()) {
                        EmptyState(
                            Icons.Outlined.VideoLibrary,
                            stringResource(R.string.clips_empty),
                            detail = stringResource(R.string.clips_empty_detail),
                        )
                    } else {
                        Column {
                            ClipSortLabel()
                            LazyColumn(Modifier.fillMaxSize().navigationBarsPadding(), state = scroll) {
                                items(pages.rows, key = { it.id }) { clip ->
                                    RefreshPhoneCopy(vm, session, clip, copyRevision)
                                    SavedClipRow(
                                        clip,
                                        vm.cameraLabel(clip.camera),
                                        vm.clips.states[clip.downloadKey],
                                        onPlay = { vm.nav.push(Overlay.SavedClips(clip.id)) },
                                        onDownload = { share -> vm.clips.download(api, clip, share, vm.cameraLabel(clip.camera)) },
                                        onDelete = {
                                            if (vm.controls.adminRole ==
                                                false
                                            ) {
                                                vm.clips.showNotice(uiText(R.string.clips_delete_forbidden))
                                            } else {
                                                confirmId = clip.id
                                            }
                                        },
                                        deleteEnabled = deleting == null,
                                        onNoPlayer = { vm.clips.showNotice(uiText(R.string.clips_no_player)) },
                                        onPhoneCopyMissing = { uri ->
                                            scope.launch { vm.clips.refreshPhoneCopy(api, clip, missingUri = uri) }
                                        },
                                    )
                                }
                                olderClips(list.older, onRetry = list::retryOlder)
                            }
                        }
                    }
                }
            }
        }
    }
    val target = list.rows.find { it.id == confirmId }
    if (target != null) {
        LockAwareAlertDialog(
            onDismissRequest = { confirmId = null },
            title = { Text(stringResource(R.string.clips_confirm_delete)) },
            text = { Text(stringResource(R.string.clips_delete_detail, target.displayTitle(vm.cameraLabel(target.camera)).resolve())) },
            dismissButton = { TextButton(onClick = { confirmId = null }) { Text(stringResource(R.string.cancel)) } },
            confirmButton = {
                TextButton(onClick = {
                    confirmId = null
                    deleting = target.id
                    scope.launch {
                        val result = loadRemote({ lost() }) { api.deleteExport(target.id) }
                        val failure = (result as? Remote.Failed)?.failure
                        failure?.let { vm.clips.showNotice(it.deleteMessage()) }
                        // Gone either way; the rest of the list, and where it is scrolled to, stay.
                        if (failure == null || (failure as? Failure.Http)?.code == HTTP_NOT_FOUND) list.removed(target.id)
                        deleting = null
                    }
                }) { Text(stringResource(R.string.clips_delete), color = Palette.Alert) }
            },
        )
    }
}

/** The row after the last clip while the next page is read, or a Retry if it could not be. */
private fun LazyListScope.olderClips(state: Remote<Unit>?, onRetry: () -> Unit) {
    when (state) {
        Remote.Loading -> item(key = OLDER_KEY) {
            LoadingLine(stringResource(R.string.clips_loading_older), Modifier.padding(horizontal = 16.dp))
        }
        is Remote.Failed -> item(key = OLDER_KEY) {
            RetryLine(stringResource(R.string.clips_older_failed), Modifier.padding(horizontal = 16.dp), onRetry)
        }
        else -> Unit
    }
}

/** One line saying the next page is being read; a [RetryLine] takes its place if it fails. */
@Composable
internal fun LoadingLine(text: String, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
        Text(
            text,
            style = MaterialTheme.typography.bodySmall,
            color = Palette.TextSecondary,
            modifier = Modifier.weight(1f).padding(start = 8.dp),
        )
    }
}

/** The last rows are showing, so the next page is wanted before the list runs out. */
private fun LazyListState.nearEnd(rowCount: Int, hasFooter: Boolean): Boolean {
    val info = layoutInfo
    val last = info.visibleItemsInfo.lastOrNull()
    return isNearSavedClipsEnd(
        totalItemsCount = info.totalItemsCount,
        lastVisibleIndex = last?.index,
        lastVisibleKey = last?.key,
        rowCount = rowCount,
        hasFooter = hasFooter,
    )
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
    Text(
        stringResource(R.string.clips_sort_order),
        Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        style = MaterialTheme.typography.bodySmall,
        color = Palette.TextSecondary,
    )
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
    onNoPlayer: () -> Unit = {},
    onPhoneCopyMissing: (String) -> Unit = {},
) {
    val name = clip.displayTitle(cameraLabel).resolve()
    val play = clipActionLabel(R.string.clips_play, name)
    val action = if (clip.status == ExportStatus.READY) Modifier.clickable(onClickLabel = play, onClick = onPlay) else Modifier
    Column(
        Modifier.fillMaxWidth().then(action).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(name, style = MaterialTheme.typography.titleMedium)
        if (clip.name.isNotBlank() && name == clip.name) {
            Text(cameraLabel, style = MaterialTheme.typography.bodyMedium)
            clip.date?.let { date ->
                Text(
                    stringResource(R.string.clip_date_time, clipDay(localDate(date)).resolve(), formatTime(date)),
                    style = MaterialTheme.typography.bodySmall,
                    color = Palette.TextSecondary,
                )
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            val status = when {
                clip.status == ExportStatus.READY && download is ClipState.Saved -> R.string.clips_on_phone
                clip.status == ExportStatus.READY -> R.string.clips_ready
                clip.status == ExportStatus.PREPARING -> R.string.clips_pending
                else -> R.string.clips_failed
            }
            if (clip.inProgress) {
                CircularProgressIndicator(Modifier.padding(end = 6.dp).size(14.dp), strokeWidth = 2.dp)
            }
            Text(
                stringResource(status),
                Modifier.weight(1f),
                style = MaterialTheme.typography.labelLarge,
                color = if (clip.status == ExportStatus.FAILED) Palette.Alert else Palette.TextSecondary,
            )
            FlowRow {
                if (clip.status == ExportStatus.READY) {
                    IconButton(onClick = onPlay) { Icon(Icons.Outlined.PlayArrow, play) }
                    DownloadActions(name, download, onDownload, onNoPlayer, onPhoneCopyMissing)
                }
                if (!clip.inProgress && !clip.failedJob) {
                    IconButton(onClick = onDelete, enabled = deleteEnabled && !download.busy) {
                        Icon(Icons.Outlined.Delete, clipActionLabel(R.string.clips_delete, name))
                    }
                }
            }
        }
        if (download != null && download !is ClipState.Saved) ClipStatus(download)
    }
    HorizontalDivider()
}

@Composable
private fun DownloadActions(
    name: String,
    download: ClipState?,
    onDownload: (Boolean) -> Unit,
    onNoPlayer: () -> Unit = {},
    onPhoneCopyMissing: (String) -> Unit = {},
) {
    if (download is ClipState.Saved) {
        val context = LocalContext.current
        IconButton(onClick = {
            try {
                context.startActivity(playPhoneCopy(download.uri))
            } catch (_: ActivityNotFoundException) {
                onNoPlayer()
            } catch (_: SecurityException) {
                onPhoneCopyMissing(download.uri)
            }
        }) {
            Icon(Icons.Outlined.SmartDisplay, clipActionLabel(R.string.clips_play_phone, name))
        }
    } else {
        IconButton(onClick = { onDownload(false) }, enabled = !download.busy) {
            Icon(Icons.Outlined.Download, clipActionLabel(R.string.clips_download, name))
        }
    }
    IconButton(onClick = { onDownload(true) }, enabled = !download.busy) {
        val share = if (download is ClipState.Saved) R.string.rev_share else R.string.clips_save_share
        Icon(Icons.Outlined.Share, clipActionLabel(share, name))
    }
}

@Composable
private fun RefreshPhoneCopy(vm: AppViewModel, session: Session, clip: ExportInfo, revision: Int) {
    LaunchedEffect(session, clip.id, revision) {
        // Wait for the observer's initial emission so tests with an empty flow do not refresh needlessly.
        if (revision > 0) vm.clips.refreshPhoneCopy(session.api, clip)
    }
}

@Composable
private fun SavedClipPlayer(vm: AppViewModel, session: Session, id: String, copyRevision: Int) {
    var clip by remember(id, session.client) { mutableStateOf<Remote<ExportInfo?>>(Remote.Loading) }
    var attempt by remember(id, session.client) { mutableIntStateOf(0) }
    var retryLateUnreachable by remember(id, session.client) { mutableStateOf(false) }
    val lost = LocalSessionLost.current
    val scope = rememberCoroutineScope()
    LaunchedEffect(id, session.client, attempt) {
        clip = Remote.Loading
        val loaded = loadRemote({ lost() }) { session.api.exportInfo(id) }
        if (loaded is Remote.Failed && loaded.failure.isUnreachable && retryLateUnreachable) {
            retryLateUnreachable = false
            attempt++
        } else {
            retryLateUnreachable = false
            clip = loaded
        }
    }
    val ready = (clip as? Remote.Ready)?.value
    if (ready?.status == ExportStatus.READY) {
        RefreshPhoneCopy(vm, session, ready, copyRevision)
        val camera = vm.cameraLabel(ready.camera)
        val name = ready.displayTitle(camera).resolve()
        val url = session.api.exportUrl(ready).toString()
        PlaybackLayout(
            vm,
            url,
            session,
            vm.cameraByName(ready.camera)?.aspectRatio ?: (16f / 9f),
            name,
            frameCamera = listOfNotNull(camera, ready.date?.let(::fileTimestamp)).joinToString(" "),
            actions = {
                DownloadActions(
                    name,
                    vm.clips.states[ready.downloadKey],
                    onDownload = { share -> vm.clips.download(session.api, ready, share, camera) },
                    onNoPlayer = { vm.clips.showNotice(uiText(R.string.clips_no_player)) },
                    onPhoneCopyMissing = { uri ->
                        scope.launch { vm.clips.refreshPhoneCopy(session.api, ready, missingUri = uri) }
                    },
                )
            },
            exportMp4 = true,
        ) {
            Text(if (name == ready.name) camera else name)
            when (val download = vm.clips.states[ready.downloadKey]) {
                is ClipState.Saved -> Text(
                    stringResource(R.string.clips_on_phone),
                    style = MaterialTheme.typography.bodySmall,
                    color = Palette.TextSecondary,
                )
                null -> Unit
                else -> ClipStatus(download)
            }
        }
    } else {
        val lookupOutage = rememberSharedOutageControl(vm, session) { attempt++ }
        var loadingDuringOutage by remember(id, session.client) { mutableStateOf(false) }
        LaunchedEffect(lookupOutage.active, clip, lookupOutage.dismissed) {
            if (lookupOutage.active && clip == Remote.Loading) {
                loadingDuringOutage = true
            } else if (!lookupOutage.active && !lookupOutage.dismissed && loadingDuringOutage) {
                loadingDuringOutage = false
                if (clip == Remote.Loading || (clip as? Remote.Failed)?.failure?.isUnreachable == true) {
                    retryLateUnreachable = true
                    attempt++
                }
            }
        }
        OnOutageRecovered(vm) {
            val sharedCleared = vm.remoteAccess?.unreachable != true && !vm.hasUnreachableGridLoad
            if (sharedCleared) {
                when {
                    (clip as? Remote.Failed)?.failure?.isUnreachable == true -> attempt++
                    clip == Remote.Loading && loadingDuringOutage -> {
                        loadingDuringOutage = false
                        retryLateUnreachable = true
                        attempt++
                    }
                    clip == Remote.Loading -> retryLateUnreachable = true
                }
            }
        }
        Column {
            DetailHeader(stringResource(R.string.saved_clips), onBack = vm.nav::back)
            if (lookupOutage.active && clip == Remote.Loading) {
                EmptyState(
                    Icons.Outlined.CloudOff,
                    stringResource(R.string.status_cant_reach),
                    action = EmptyAction(stringResource(R.string.retry), lookupOutage.retry),
                )
            } else {
                RemoteContent(clip, onRetry = lookupOutage.retry) {
                    EmptyState(Icons.Outlined.VideoLibrary, stringResource(R.string.clips_unavailable))
                }
            }
        }
    }
}
