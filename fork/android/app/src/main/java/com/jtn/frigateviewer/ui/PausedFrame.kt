package com.jtn.frigateviewer.ui

import android.graphics.Bitmap
import android.view.TextureView
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.AndroidMediaFiles
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.remote
import java.io.IOException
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
internal fun SavePausedFrame(api: FrigateApi, view: PlayerView, player: Player, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sessionLost = LocalSessionLost.current
    var saving by remember { mutableStateOf(false) }
    if (!pausedFrameReady(player)) return
    FilledTonalButton(onClick = {
        val position = player.currentPosition
        val duration = player.duration
        val window = FrameWindow.fromPlaylist(player.currentMediaItem?.localConfiguration?.uri?.toString())
        // Take the fallback now, before a network round trip during which the user can play or seek.
        val local = (view.videoSurfaceView as? TextureView)?.bitmap
        saving = true
        scope.launch {
            try {
                val fetched = remote { window?.serverFrame(api, position, duration) }
                if (fetched is Remote.Failed && fetched.failure.endsSession) {
                    sessionLost()
                } else {
                    val result = remote {
                        AndroidMediaFiles(context).savePicture("Frigate-${System.currentTimeMillis()}.jpg") { out ->
                            val bytes = (fetched as? Remote.Ready)?.value
                            if (bytes != null) {
                                out.write(bytes)
                            } else if (local?.compress(Bitmap.CompressFormat.JPEG, 95, out) != true) {
                                throw IOException("No paused frame")
                            }
                        }
                    }
                    Toast.makeText(
                        context,
                        if (result is Remote.Ready) R.string.frame_saved else R.string.frame_save_failed,
                        Toast.LENGTH_SHORT,
                    )
                        .show()
                }
            } finally {
                local?.recycle()
                saving = false
            }
        }
    }, enabled = !saving, modifier = modifier.padding(4.dp)) { Text(stringResource(R.string.frame_save)) }
}
