package com.jtn.frigateviewer.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.VideocamOff
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import com.jtn.frigateviewer.R
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h891dp-xxhdpi")
class TimelineScreenshotTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val temp = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val options = RoborazziOptions(
        compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0.005f),
    )

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun timelineGap() {
        compose.setContent {
            FrigateTheme {
                Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f)) {
                    TimelineVideoMessage(
                        icon = Icons.Outlined.VideocamOff,
                        iconTint = Color.White.copy(alpha = 0.72f),
                        message = stringResource(R.string.timeline_no_recording_at_time),
                        actionLabel = stringResource(R.string.timeline_go_to_last),
                        onAction = {},
                    )
                }
            }
        }
        compose.onRoot().captureRoboImage(roborazziOptions = options)
    }

    @Test
    fun timelineUnreachable() {
        val date = LocalDate.of(2023, 2, 14)
        val at = date.atTime(12, 30).atZone(ZoneId.systemDefault()).toEpochSecond()
        val now = date.atTime(23, 59).atZone(ZoneId.systemDefault()).toEpochSecond()
        var player: ExoPlayer? = null
        MockWebServer().use { server ->
            server.start()
            val vm = compose.showApp(server, temp.root, scope, content = { model ->
                CompositionLocalProvider(
                    LocalPlayerFactory provides { it.build().also { opened -> player = opened } },
                    LocalClock provides { now * 1000 },
                ) {
                    FrigateTheme {
                        Box(Modifier.fillMaxSize().testTag("timeline unreachable")) {
                            App(model)
                        }
                    }
                }
            }) { request ->
                when {
                    request.url.encodedPath == "/api/fork/app/config" -> json("""{"cameras":{"driveway":{"friendly_name":"Driveway"}}}""")
                    request.url.encodedPath.startsWith("/vod/") -> json("{}", 503)
                    request.url.encodedPath.startsWith("/api/driveway/recordings") -> json("{}", 503)
                    request.url.encodedPath == "/api/review" -> json("{}", 503)
                    request.url.encodedPath == "/api/review/activity/motion" -> json("{}", 503)
                    else -> null
                }
            }
            compose.runOnIdle { vm.nav.push(Overlay.Timeline("driveway", at)) }
            compose.awaitMain(what = "player and timeline APIs settle unreachable") {
                (player?.playerError != null || player?.playbackState == Player.STATE_IDLE) &&
                    compose.onAllNodes(hasContentDescription("Loading recorded days")).fetchSemanticsNodes().isEmpty()
            }
            compose.awaitText("Can't reach Frigate")
            compose.onAllNodesWithText("Can't reach Frigate").assertCountEquals(1)
            compose.onAllNodesWithText("Retry").assertCountEquals(1)
            compose.onNodeWithTag("timeline unreachable").captureRoboImage(roborazziOptions = options)
        }
    }
}
