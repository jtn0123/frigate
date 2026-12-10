package com.jtn.frigateviewer.ui

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import com.jtn.frigateviewer.data.Remote
import java.io.ByteArrayOutputStream
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.SocketEffect
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.Buffer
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
class PlayerAndHeaderScreenshotTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val temp = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val options = RoborazziOptions(
        compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0.005f),
    )

    private val jpeg by lazy {
        ByteArrayOutputStream().use { out ->
            val bitmap = Bitmap.createBitmap(320, 180, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(android.graphics.Color.rgb(52, 74, 92))
            bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out)
            out.toByteArray()
        }
    }

    @After
    fun tearDown() = scope.cancel()

    @Test
    fun camerasHeaderIcons() {
        val now = LocalDate.of(2024, 3, 8).atTime(12, 0).atZone(ZoneId.systemDefault()).toEpochSecond()
        MockWebServer().use { server ->
            server.start()
            val vm = compose.showApp(
                server,
                temp.root,
                scope,
                content = { model ->
                    CompositionLocalProvider(LocalClock provides { now * 1000 }) {
                        FrigateTheme {
                            Box(Modifier.fillMaxSize().testTag("cameras header")) {
                                App(model)
                            }
                        }
                    }
                },
            ) { request ->
                when {
                    request.url.encodedPath == "/api/fork/app/config" -> json(
                        """{"cameras":{"driveway":{"friendly_name":"Driveway"},""" +
                            """"garden":{"friendly_name":"Garden"}},"go2rtc":{"streams":{}}}""",
                    )
                    request.url.encodedPath == "/api/review" -> json("[]")
                    request.url.encodedPath.endsWith("/latest.jpg") -> MockResponse.Builder().body(Buffer().write(jpeg)).build()
                    else -> null
                }
            }
            compose.awaitMain {
                vm.snapshots["driveway"].frame != null &&
                    vm.snapshots["garden"].frame != null &&
                    compose.onAllNodes(hasContentDescription("Watch several live")).fetchSemanticsNodes().isNotEmpty() &&
                    compose.onAllNodes(hasContentDescription("Show two columns")).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("cameras header").captureRoboImage(roborazziOptions = options)
        }
    }

    @Test
    @Config(qualifiers = "w891dp-h411dp-land-xxhdpi")
    fun landscapeCameraDetail() {
        MockWebServer().use { server ->
            server.start()
            val vm = compose.showApp(server, temp.root, scope, content = { Phone(true) { FrigateTheme { App(it) } } }) { request ->
                when (request.url.encodedPath) {
                    "/api/fork/app/config" -> json(
                        """{"cameras":{"driveway":{"friendly_name":"Driveway"}},"go2rtc":{"streams":{}}}""",
                    )
                    "/api/driveway/latest.jpg" -> MockResponse.Builder().body(Buffer().write(jpeg)).build()
                    else -> null
                }
            }
            compose.runOnIdle { vm.nav.openCamera("driveway") }
            compose.awaitMain { vm.snapshots["driveway"].frame != null }
            compose.onNodeWithContentDescription("Exit fullscreen").assertExists()
            compose.onRoot().captureRoboImage(roborazziOptions = options)
        }
    }

    @Test
    fun eventPlayerOutage() {
        val now = LocalDate.of(2024, 3, 8).atTime(12, 0).atZone(ZoneId.systemDefault()).toEpochSecond()
        val down = AtomicBoolean(false)
        val socket = AtomicReference<WebSocket?>(null)
        val wsAttempts = AtomicInteger()
        val players = mutableListOf<ExoPlayer>()
        MockWebServer().use { server ->
            server.start()
            val vm = showEventOutageApp(server, now, down, socket, wsAttempts, players)
            compose.awaitMain { vm.feed.connected && vm.reviews is Remote.Ready }
            compose.runOnIdle { vm.openEvent(vm.reviewById("e1")!!) }
            compose.awaitMain { players.size == 1 && players.single().playbackState == Player.STATE_BUFFERING }

            down.set(true)
            val beforeDrop = wsAttempts.get()
            socket.get()?.close(1001, "paused")
            compose.awaitMain { !vm.feed.connected }
            compose.mainClock.advanceTimeBy(2_500)
            compose.awaitMain { wsAttempts.get() >= beforeDrop + 1 }
            compose.mainClock.advanceTimeBy(4_500)
            compose.awaitMain { vm.feed.outageSignal >= 1 }
            compose.awaitText("Can't reach Frigate")
            compose.awaitMain { players.single().playbackState == Player.STATE_IDLE }
            compose.onAllNodesWithText("Can't reach Frigate").assertCountEquals(1)
            compose.onAllNodesWithText("Retry").assertCountEquals(1)
            compose.onNodeWithTag("event outage").captureRoboImage(roborazziOptions = options)
        }
    }

    private fun showEventOutageApp(
        server: MockWebServer,
        now: Long,
        down: AtomicBoolean,
        socket: AtomicReference<WebSocket?>,
        wsAttempts: AtomicInteger,
        players: MutableList<ExoPlayer>,
    ): AppViewModel {
        val review =
            """[{"id":"e1","camera":"driveway","start_time":${now - 300},"end_time":${now - 154},
                "has_been_reviewed":false,"severity":"alert","thumb_path":"/media/frigate/clips/review/e1.webp",
                "data":{"objects":["person"],"zones":[],"audio":[]}}]"""
        return compose.showApp(
            server,
            temp.root,
            scope,
            content = { model ->
                CompositionLocalProvider(
                    LocalPlayerFactory provides { it.build().also(players::add) },
                    LocalClock provides { now * 1000 },
                ) {
                    FrigateTheme { Box(Modifier.fillMaxSize().testTag("event outage")) { App(model) } }
                }
            },
        ) { request ->
            when {
                request.url.encodedPath == "/api/fork/app/config" ->
                    if (down.get()) json("{}", 503) else json("""{"cameras":{"driveway":{"friendly_name":"Driveway"}}}""")
                request.url.encodedPath == "/api/review" -> if (down.get()) json("{}", 503) else json(review)
                request.url.encodedPath.startsWith("/vod/") ->
                    MockResponse.Builder().onResponseStart(SocketEffect.Stall).build()
                request.url.encodedPath == "/ws" -> {
                    wsAttempts.incrementAndGet()
                    if (down.get()) json("{}", 503) else MockResponse.Builder().webSocketUpgrade(wsListener(socket)).build()
                }
                else -> null
            }
        }
    }

    private fun wsListener(socket: AtomicReference<WebSocket?>) = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            socket.set(webSocket)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, null)
        }
    }
}
