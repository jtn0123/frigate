package com.jtn.frigateviewer.ui

import android.content.Context
import android.view.View
import android.view.ViewGroup
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.AndroidMediaFiles
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.Session
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h891dp-xxhdpi")
class PausedPlayerScreenshotTest {
    @get:Rule val compose = createComposeRule()

    /** Paused portrait player with controls shown: Save this frame stays above skip and rewind. */
    @OptIn(UnstableApi::class)
    @Test
    fun pausedPlayerControls() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val real = ExoPlayer.Builder(context).build()
        val paused = object : ExoPlayer by real {
            override fun getPlaybackState() = Player.STATE_READY
            override fun getPlayWhenReady() = false
            override fun getVideoSize() = VideoSize(320, 180)
        }
        val session = Session(ServerSettings(baseUrl = "http://nvr.lan:5000/"), onTokenRenewed = {})
        val playback = VodPlayback(paused, api = session.api)
        var host: View? = null
        try {
            compose.setContent {
                host = LocalView.current
                FrigateTheme {
                    Box(Modifier.fillMaxWidth().background(Palette.Chrome).padding(12.dp).testTag("paused player")) {
                        Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(20.dp)).background(Color.Black)) {
                            VodVideo(playback, Modifier.fillMaxSize(), media = AndroidMediaFiles(context))
                            Box(Modifier.align(Alignment.TopEnd)) {
                                OverlayIconButton(Icons.Filled.Fullscreen, stringResource(R.string.rev_fullscreen)) {}
                            }
                        }
                    }
                }
            }
            compose.waitForIdle()
            compose.runOnIdle {
                checkNotNull(findPlayer(checkNotNull(host))).apply {
                    setControllerAnimationEnabled(false)
                    controllerShowTimeoutMs = 0
                    showController()
                }
            }
            compose.waitForIdle()
            compose.onNodeWithText("Save this frame").assertExists()
            compose.onNodeWithTag("paused player").captureRoboImage(roborazziOptions = ScreenshotTest.options)
        } finally {
            compose.runOnIdle { real.release() }
        }
    }

    private fun findPlayer(view: View): PlayerView? = when (view) {
        is PlayerView -> view
        is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { findPlayer(view.getChildAt(it)) }
        else -> null
    }
}
