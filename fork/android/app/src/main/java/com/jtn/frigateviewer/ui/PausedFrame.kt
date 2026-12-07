package com.jtn.frigateviewer.ui

import android.graphics.Bitmap
import android.view.TextureView
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import com.jtn.frigateviewer.AppPattern
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.MediaFiles
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.recordingFrame
import com.jtn.frigateviewer.data.remote
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** A stalled or still-seeking player may show a previous frame. Only offer a save once paused and ready. */
@Composable
private fun pausedFrameReady(player: Player): Boolean {
    fun ready() = player.playbackState == Player.STATE_READY && !player.playWhenReady && player.videoSize.width > 0
    var paused by remember(player) { mutableStateOf(ready()) }
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                paused = ready()
            }
        }
        player.addListener(listener)
        onDispose { player.removeListener(listener) }
    }
    return paused
}

@OptIn(UnstableApi::class)
@Composable
internal fun SavePausedFrame(
    api: FrigateApi,
    texture: TextureView?,
    player: Player,
    media: MediaFiles,
    modifier: Modifier = Modifier,
    cameraLabel: String? = null,
    visible: Boolean = true,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sessionLost = LocalSessionLost.current
    var saving by remember { mutableStateOf(false) }
    val ready = pausedFrameReady(player)
    var dismissed by remember(player) { mutableStateOf(false) }
    LaunchedEffect(ready) {
        if (!ready) dismissed = false
    }
    val show = ready && !dismissed && visible
    if (!show && !saving) return
    val save: () -> Unit = {
        val position = player.currentPosition
        val duration = player.duration
        val window = FrameWindow.fromPlaylist(player.currentMediaItem?.localConfiguration?.uri?.toString())
        // Capture at the video's dimensions before a network round trip can change the displayed picture.
        val size = player.videoSize
        val local = if (size.width > 0 && size.height > 0) texture?.getBitmap(size.width, size.height) else null
        saving = true
        scope.launch {
            try {
                var frameTime: Double? = null
                val fetched = remote {
                    window?.frameTime(api, position, duration)?.let { at ->
                        frameTime = at
                        api.recordingFrame(window.camera, at)
                    }
                }
                if (fetched is Remote.Failed && fetched.failure.endsSession) {
                    sessionLost()
                } else {
                    val label = cameraLabel ?: window?.camera ?: "Frigate"
                    val name = frameFileName(label, frameTime, window?.start, position)
                    val success = publishFrame(media, name, (fetched as? Remote.Ready)?.value, local)
                    Toast.makeText(context, if (success) R.string.frame_saved else R.string.frame_save_failed, Toast.LENGTH_SHORT).show()
                }
            } finally {
                local?.recycle()
                saving = false
            }
        }
    }
    val container = MaterialTheme.colorScheme.secondaryContainer
    val content = MaterialTheme.colorScheme.onSecondaryContainer
    Surface(
        modifier = modifier.padding(4.dp).minimumInteractiveComponentSize(),
        shape = CircleShape,
        color = container,
        contentColor = content,
    ) {
        Row(Modifier.height(IntrinsicSize.Min), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .fillMaxHeight()
                    .heightIn(min = 40.dp)
                    .clickable(enabled = !saving, role = Role.Button, onClick = save)
                    .padding(start = 16.dp, end = if (saving) 16.dp else 6.dp, top = 8.dp, bottom = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    stringResource(if (saving) R.string.frame_saving else R.string.frame_save),
                    style = MaterialTheme.typography.labelLarge,
                    color = if (saving) content.copy(alpha = 0.6f) else content,
                )
            }
            if (!saving) {
                Box(
                    Modifier
                        .fillMaxHeight()
                        .sizeIn(minWidth = 44.dp, minHeight = 40.dp)
                        .clickable(role = Role.Button, onClick = { dismissed = true })
                        .padding(end = 4.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Outlined.Close,
                        contentDescription = stringResource(R.string.frame_dismiss),
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
    }
}

/** Keep an unmapped player offset distinct from a confirmed recording time. */
internal fun frameFileName(camera: String, time: Double?, windowStart: Long?, position: Long): String {
    val label = camera.replace(AppPattern.UNSAFE_FILENAME.regex, "_").trim(' ', '.').ifEmpty { "Frigate" }
    val stamp = when {
        time != null -> fileTimestamp(time)
        windowStart != null -> "${fileTimestamp(windowStart.toDouble())} +${position}ms"
        else -> "${position}ms"
    }
    return "$label $stamp.jpg"
}

private suspend fun publishFrame(media: MediaFiles, name: String, bytes: ByteArray?, fallback: Bitmap?): Boolean = try {
    media.savePicture(name) { out ->
        if (bytes != null) {
            out.write(bytes)
        } else if (fallback?.compress(Bitmap.CompressFormat.JPEG, 95, out) != true) {
            throw IOException("No paused frame")
        }
    }
    true
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: IOException) {
    false
} catch (_: IllegalArgumentException) {
    false
} catch (_: SecurityException) {
    false
} catch (_: IllegalStateException) {
    false
} catch (_: UnsupportedOperationException) {
    false
}
