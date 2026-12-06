package com.jtn.frigateviewer.ui

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.widget.FrameLayout
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.NightsStay
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import coil3.ImageLoader
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.alerts.AlertCameraRows
import com.jtn.frigateviewer.alerts.AlertCursor
import com.jtn.frigateviewer.alerts.AlertSection
import com.jtn.frigateviewer.data.Camera
import com.jtn.frigateviewer.data.ExportInfo
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.Profile
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.ReviewData
import com.jtn.frigateviewer.data.ReviewItem
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.Session
import com.jtn.frigateviewer.data.Severity
import com.jtn.frigateviewer.data.parseStats
import com.jtn.frigateviewer.tunnel.FakeBackend
import com.jtn.frigateviewer.tunnel.FakeRoute
import com.jtn.frigateviewer.tunnel.Reach
import com.jtn.frigateviewer.tunnel.RemoteAccess
import com.jtn.frigateviewer.widget.WidgetChoice
import com.jtn.frigateviewer.widget.WidgetContent
import com.jtn.frigateviewer.widget.WidgetPicture
import com.jtn.frigateviewer.widget.WidgetSetupScreen
import com.jtn.frigateviewer.widget.views
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import okio.Buffer
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Golden images of the main screens on a phone, compared on every unit test run.
 * Re-record them with `./gradlew :app:recordRoborazziDebug` after an intended change.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h891dp-xxhdpi")
class ScreenshotTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val temp = TemporaryFolder()

    private val storeScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @After
    fun tearDown() {
        storeScope.cancel()
    }

    private fun viewModel() = AppViewModel(SavedStateHandle(), testSettingsStore(File(temp.root, "server.preferences_pb"), storeScope))

    /** Shows [content] themed as in the app, with the clock held so animations stay on their first frame. */
    private fun capture(content: @Composable () -> Unit) {
        compose.mainClock.autoAdvance = false
        compose.setContent { FrigateTheme { Surface(Modifier.fillMaxSize()) { content() } } }
        compose.waitForIdle()
        compose.onRoot().captureRoboImage(roborazziOptions = options)
    }

    @Test
    fun signIn() {
        val store = testSettingsStore(File(temp.root, "login.preferences_pb"), storeScope)
        val remote = RemoteAccess(storeScope, store, FakeBackend(), FakeRoute(Reach.NO_NETWORK), "test.viewer")
        val vm = AppViewModel(SavedStateHandle(), store, remoteAccess = remote)
        capture { LoginScreen(vm) }
    }

    @Test
    fun cameraRemoteHelp() {
        MockWebServer().use { server ->
            server.dispatcher = object : mockwebserver3.Dispatcher() {
                override fun dispatch(request: mockwebserver3.RecordedRequest) = json("{}", code = 503)
            }
            server.start()
            val store = testSettingsStore(File(temp.root, "away.preferences_pb"), storeScope)
            runBlocking {
                store.save(ServerSettings(baseUrl = server.url("/").toString()))
                store.tunnelPreferences.setExternalVpn(true)
            }
            val remote = RemoteAccess(storeScope, store, FakeBackend(), FakeRoute(Reach.NOT_DIRECT), "test.viewer")
            remote.foreground()
            val vm = AppViewModel(SavedStateHandle(), store, remoteAccess = remote)
            compose.setContent { FrigateTheme { App(vm) } }
            compose.awaitText("The server reported HTTP error 503")
            compose.awaitText("Open WiFiman")
            val retry = compose.onNodeWithText("Retry").fetchSemanticsNode().boundsInRoot
            val open = compose.onNodeWithText("Open WiFiman").fetchSemanticsNode().boundsInRoot
            org.junit.Assert.assertEquals(retry.center.y, open.center.y, 1f)
            org.junit.Assert.assertTrue(retry.left > 0 && open.left > retry.right)
            compose.onRoot().captureRoboImage(roborazziOptions = options)
        }
    }

    @Test
    fun reconnect() {
        MockWebServer().use { server ->
            server.start()
            val vm = compose.showApp(
                server,
                temp.root,
                storeScope,
                settings = { it.copy(username = "admin", token = "fixture") },
                content = { FrigateTheme { App(it) } },
            ) { request ->
                if (request.url.encodedPath == "/api/profile") json("{}", code = 503) else null
            }
            compose.runOnIdle { vm.sessionRefused(requireNotNull(vm.session)) }
            compose.awaitText("Sign out")
            compose.onNode(
                SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, androidx.compose.ui.semantics.LiveRegionMode.Polite)
                    .and(androidx.compose.ui.test.hasText("Reconnecting to your saved session…")),
            ).assertExists()
            compose.onRoot().captureRoboImage(roborazziOptions = options)
        }
    }

    @Test
    fun enabledConnect() {
        val vm = viewModel()
        compose.setContent { FrigateTheme(AppTheme.T3_CHAT) { LoginScreen(vm) } }
        compose.onNodeWithText("Server address").performTextReplacement("https://example.test")
        compose.onNodeWithText("Connect").assertIsEnabled().captureRoboImage(roborazziOptions = options)
    }

    @Test
    fun reviewListSkeleton() = capture { Chrome { ReviewListSkeleton() } }

    @Test
    fun cameraGridSkeleton() = capture { Chrome { CameraGridSkeleton(columns = 2) } }

    @Test
    fun emptyState() = capture {
        Chrome { EmptyState(Icons.Outlined.NightsStay, "All quiet", detail = "Nothing happened in the last 24 hours.") }
    }

    @Test
    fun offlineCamera() {
        // The tile holds an offline preview while this fake transport rejects every refresh.
        val client = OkHttpClient.Builder().addInterceptor { throw IOException("offline") }.build()
        val api = FrigateApi(client, "http://camera.invalid/")
        val snapshots = Snapshots()
        runBlocking { snapshots.refresh("driveway", 5_000) { PreviewFrame(driveway, offline = true) } }
        capture {
            CompositionLocalProvider(LocalSnapshots provides snapshots) {
                Chrome {
                    Column(Modifier.padding(12.dp)) {
                        CameraTile(
                            api,
                            Camera("driveway", "Driveway", 0, true, emptyMap(), 16, 9),
                            CameraSummary.NONE,
                            null,
                            now = null,
                            compact = false,
                            trackReviews = true,
                        ) {}
                    }
                }
            }
        }
        compose.onNode(hasContentDescription("camera offline", substring = true)).assertExists()
    }

    @Test
    @Config(qualifiers = "w891dp-h411dp-land-xxhdpi")
    fun landscapeMonitor() {
        MockWebServer().use { server ->
            server.start()
            val vm = compose.showApp(server, temp.root, storeScope, content = { Phone(true) { App(it) } }) { request ->
                when (request.url.encodedPath) {
                    "/api/fork/app/config" -> json("""{"cameras":{"driveway": {"friendly_name":"Driveway"}},"go2rtc":{"streams":{}}}""")
                    "/api/driveway/latest.jpg" -> MockResponse.Builder().body(Buffer().write(driveway)).build()
                    else -> null
                }
            }
            compose.runOnIdle { vm.nav.push(Overlay.LiveGrid(listOf("driveway"))) }
            compose.awaitMain { vm.snapshots["driveway"].frame != null }
            compose.onNode(hasContentDescription("Choose cameras")).assertExists()
            compose.onRoot().captureRoboImage(roborazziOptions = options)
        }
    }

    @Test
    fun timelineEmptyDay() = emptyTimeline(stillRecording = false)

    @Test
    fun timelineStillRecording() = emptyTimeline(stillRecording = true)

    private fun emptyTimeline(stillRecording: Boolean) {
        val at = LocalDate.of(2023, 2, 14).atStartOfDay(ZoneId.systemDefault()).toEpochSecond()
        val now = at + if (stillRecording) 5 else 86400

        MockWebServer().use { server ->
            server.start()
            val vm = compose.showApp(server, temp.root, storeScope, content = { model ->
                CompositionLocalProvider(LocalClock provides { now * 1000 }) { FrigateTheme(AppTheme.T3_CHAT) { App(model) } }
            }) { request ->
                when (request.url.encodedPath) {
                    "/api/fork/app/config" -> json("""{"cameras":{"driveway":{"friendly_name":"Driveway"}}}""")
                    "/api/driveway/recordings/summary" -> json("[]")
                    else -> null
                }
            }
            compose.runOnIdle { vm.nav.push(Overlay.Timeline("driveway", at)) }
            compose.awaitText(if (stillRecording) "Recordings for this day are still being written" else "No recordings on this day")
            compose.awaitMain { compose.onAllNodes(hasContentDescription("Loading recorded days")).fetchSemanticsNodes().isEmpty() }
            compose.onRoot().captureRoboImage(roborazziOptions = options)
        }
    }

    /** Capture the controls themselves so native video surfaces and the buffering indicator cannot change the image. */
    @Test
    @Config(qualifiers = "w891dp-h411dp-land-xxhdpi")
    fun landscapeTimelineControls() {
        val date = LocalDate.of(2023, 2, 14)
        val at = date.atTime(12, 30).atZone(ZoneId.systemDefault()).toEpochSecond()
        MockWebServer().use { server ->
            server.start()
            val vm = compose.showApp(server, temp.root, storeScope, content = { Phone(true) { FrigateTheme { App(it) } } }) { request ->
                when (request.url.encodedPath) {
                    "/api/fork/app/config" -> json("""{"cameras":{"driveway": {"friendly_name":"Driveway"}}}""")
                    "/api/driveway/recordings/summary" -> json("""[{"day":"$date"},{"day":"${date.minusDays(2)}"}]""")
                    "/api/review/activity/motion", "/api/driveway/recordings" -> json("[]")
                    else -> null
                }
            }
            compose.runOnIdle { vm.nav.push(Overlay.Timeline("driveway", at)) }
            compose.awaitMain { compose.onAllNodes(hasContentDescription("Show timeline controls")).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithContentDescription("Show timeline controls").performClick()
            compose.awaitMain { compose.onAllNodes(hasContentDescription("Loading recorded days")).fetchSemanticsNodes().isEmpty() }
            val pane = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))
            val scroll = pane.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
            org.junit.Assert.assertEquals(0f, scroll.maxValue(), 0f)
            compose.onNodeWithContentDescription("Day overview").assertHeightIsAtLeast(48.dp)
            pane.captureRoboImage(roborazziOptions = options)
        }
    }

    @Test
    fun unknownActivity() = capture {
        Chrome {
            Column {
                SectionLabel(stringResource(R.string.cam_activity_24h), Modifier.padding(16.dp))
                ActivityNotice(uiText(R.string.status_activity_failed)) {}
            }
        }
    }

    @Test
    fun snapshotFallback() {
        val image = checkNotNull(runBlocking { decodeFrame(driveway) })
        capture {
            Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f)) {
                Image(image, null, Modifier.matchParentSize(), contentScale = ContentScale.Crop)
                RetryLivePill(stringResource(LiveState.STALLED.label), Modifier.align(Alignment.TopStart).padding(4.dp)) {}
            }
        }
    }

    @Test
    fun narrowGridFallback() {
        val image = checkNotNull(runBlocking { decodeFrame(driveway) })
        capture {
            Column(Modifier.padding(8.dp)) {
                Box(Modifier.fillMaxWidth(0.45f).aspectRatio(16f / 9f)) {
                    Image(image, null, Modifier.matchParentSize(), contentScale = ContentScale.Crop)
                    OverlayTag("Driveway", Modifier.align(Alignment.TopStart).padding(6.dp))
                    GridPlaybackStatus(false, LiveState.CONNECTING, Modifier.align(Alignment.BottomStart)) {}
                }
            }
        }
        compose.onNode(hasContentDescription("Snapshot · No live stream configured")).assertExists()
    }

    /** A recording that failed, over a bright picture so the scrim's contrast shows. */
    @Test
    fun recordingError() = capture {
        Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(Color(0xFFD8D2C4))) {
            VodError(UiText.Plain("The server could not send this recording."), onRetry = {}, Modifier.fillMaxSize())
        }
    }

    @Test
    fun deletedEvent() {
        MockWebServer().use { server ->
            server.start()
            val at = screenshotMoment()
            val item = """[{"id":"old","camera":"driveway","start_time":$at,"end_time":${at + 10},"severity":"alert",
                "has_been_reviewed":true,"thumb_path":"/clips/review/old.webp","data":{"objects":["person"],"detections":["object"]}}]"""
            var player: androidx.media3.exoplayer.ExoPlayer? = null
            val vm = compose.showApp(server, temp.root, storeScope, content = { model ->
                CompositionLocalProvider(LocalPlayerFactory provides { it.build().also { opened -> player = opened } }) {
                    FrigateTheme { App(model) }
                }
            }) { request ->
                when {
                    request.url.encodedPath == "/api/fork/app/config" -> json("""{"cameras":{"driveway":{"friendly_name":"Driveway"}}}""")
                    request.url.encodedPath == "/api/review" -> json(item)
                    request.url.encodedPath == "/api/events/object/snapshot.jpg" -> MockResponse.Builder().code(404).build()
                    request.url.encodedPath == "/clips/review/old.webp" -> MockResponse.Builder().body(Buffer().write(driveway)).build()
                    request.url.encodedPath.endsWith(".m3u8") -> MockResponse.Builder().code(404).build()
                    else -> null
                }
            }
            compose.runOnIdle { vm.openEvent(vm.reviewById("old")!!) }
            compose.awaitMain { player != null }
            // Media3 schedules playlist retries against the main looper's clock.
            com.jtn.frigateviewer.waitOnMain("the missing playlist", stepMs = 250) { player?.playerError != null }
            compose.awaitText("Video no longer kept")
            compose.awaitMain { compose.onAllNodes(hasContentDescription("Recorded picture")).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Retry").assertDoesNotExist()
            compose.onRoot().captureRoboImage(roborazziOptions = options)
        }
    }

    @Test
    fun cameraStreamSettings() {
        val vm = viewModel()
        vm.controls.loadRole(CompletableDeferred(Remote.Ready(Profile(role = "admin"))))
        val camera = Camera("driveway", "Driveway", 0, true, emptyMap(), 16, 9)
        compose.setContent {
            FrigateTheme { CameraSettingsSheet(vm, camera, listOf("Main", "Sub"), streamIndex = 1, onStream = {}, onDismiss = {}) }
        }
        compose.awaitText(ApplicationProvider.getApplicationContext<Context>().getString(R.string.cam_connecting_server))
        compose.onNodeWithText("Sub").assertExists()
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))
            .captureRoboImage(roborazziOptions = options)
    }

    @Test
    fun cameraDetail() {
        MockWebServer().use { server ->
            server.start()
            val vm = compose.showApp(server, temp.root, storeScope, content = { FrigateTheme { App(it) } }) { request ->
                when (request.url.encodedPath) {
                    "/api/fork/app/config" -> json(
                        """{"cameras":{"driveway":{"friendly_name":"Driveway"},"garden":{}},"go2rtc":{"streams":{}}}""",
                    )
                    "/api/driveway/latest.jpg" -> MockResponse.Builder().body(Buffer().write(driveway)).build()
                    else -> null
                }
            }
            compose.runOnIdle { vm.nav.openCamera("driveway") }
            compose.awaitMain { vm.snapshots["driveway"].frame != null }
            compose.onNodeWithContentDescription("Next camera").assertExists()
            compose.onRoot().captureRoboImage(roborazziOptions = options)
        }
    }

    @Test
    fun camerasAtMoment() = momentScreen(openCamera = false)

    @Test
    fun cameraAtMomentGap() = momentScreen(openCamera = true)

    private fun momentScreen(openCamera: Boolean) {
        MockWebServer().use { server ->
            server.start()
            val cameras = """{"cameras":{"driveway":{"friendly_name":"Driveway"},"garden":{"friendly_name":"Garden"},
                "front_door":{"friendly_name":"Front door"},"private":{"friendly_name":"Private camera"}}}"""
            val at = screenshotMoment()
            val vm = compose.showApp(server, temp.root, storeScope, content = { FrigateTheme { App(it) } }) { request ->
                when {
                    request.url.encodedPath == "/api/fork/app/config" -> json(cameras)
                    request.url.encodedPath == "/api/profile" -> json(
                        """{"username":"owner","allowed_cameras":["driveway","garden","front_door"]}""",
                    )
                    request.url.encodedPath.endsWith("/coverage") -> json("""{"timelines":{"auto":[]}}""")
                    request.url.encodedPath.endsWith("snapshot.jpg") -> MockResponse.Builder().body(Buffer().write(driveway)).build()
                    else -> null
                }
            }
            compose.runOnIdle { vm.nav.push(Overlay.Moment(at)) }
            compose.awaitMain {
                compose.onAllNodes(hasContentDescription("Recorded picture"), useUnmergedTree = true).fetchSemanticsNodes().size == 3
            }
            compose.onNodeWithText("Private camera").assertDoesNotExist()
            if (openCamera) {
                compose.onNodeWithText("Garden").performClick()
                compose.awaitText("No video at this time")
                compose.awaitMain { compose.onAllNodes(hasContentDescription("Recorded picture")).fetchSemanticsNodes().size == 1 }
            }
            compose.onRoot().captureRoboImage(roborazziOptions = options)
        }
    }

    /** Keep the displayed date and clock identical across host time zones. */
    private fun screenshotMoment() = java.time.LocalDateTime.of(2020, 1, 3, 12, 30)
        .atZone(java.time.ZoneId.systemDefault()).toEpochSecond()

    @Test
    fun cameraAlerts() = capture {
        Chrome {
            Column(Modifier.fillMaxWidth().padding(12.dp)) {
                AlertSection(expanded = true, selectedCount = 1, paused = false, onExpand = {}) {
                    AlertCameraRows(
                        mapOf("driveway" to "Driveway", "garden" to "Back garden"),
                        mapOf("driveway" to AlertCursor(0)),
                        true,
                        {},
                    ) { _, _ -> }
                }
            }
        }
    }

    @Test
    fun widgetCameraPicker() = capture {
        val cameras = listOf("Driveway", "Back garden").map { Camera(it, it, 0, true, emptyMap(), 16, 9) }
        WidgetSetupScreen(Remote.Ready(cameras), {}, {}) {}
    }

    @Test
    fun cameraWidgetSizes() = captureWidgetSizes(failed = false)

    @Test
    fun cameraWidgetFailures() = captureWidgetSizes(failed = true)

    private fun captureWidgetSizes(failed: Boolean) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = AppWidgetManager.getInstance(context)
        val frame = BitmapFactory.decodeByteArray(driveway, 0, driveway.size)
        val at = screenshotMoment() * 1000
        val ready = WidgetContent.Ready(WidgetPicture(frame, at, false), 3)
        val choice = WidgetChoice("driveway", "Driveway")
        data class Sample(
            val width: Int,
            val height: Int,
            val content: WidgetContent = ready,
            val camera: WidgetChoice = choice,
            val cached: WidgetPicture? = ready.picture,
        )
        val failure = WidgetContent.Failed(Failure.CertificateRejected)
        val samples = if (failed) {
            listOf(Sample(180, 110, failure), Sample(151, 96, failure), Sample(220, 180, failure))
        } else {
            listOf(
                Sample(180, 110),
                Sample(110, 80),
                Sample(300, 90),
                Sample(135, 180),
                Sample(110, 80, WidgetContent.CameraOffline(), camera = WidgetChoice("back_garden", "Back garden")),
                Sample(110, 80, WidgetContent.SignedOut),
                Sample(110, 80, WidgetContent.CameraOffline(), WidgetChoice("back_garden", "Back garden north fence")),
                Sample(110, 80, WidgetContent.CameraOffline(), cached = null),
            )
        }
        capture {
            Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                samples.forEachIndexed { id, sample ->
                    AndroidView(
                        modifier = Modifier.size(sample.width.dp, sample.height.dp),
                        factory = {
                            shadowOf(manager).addBoundWidget(id + 1, AppWidgetProviderInfo())
                            manager.updateAppWidgetOptions(
                                id + 1,
                                Bundle().apply {
                                    putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, sample.width)
                                    putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, sample.height)
                                },
                            )
                            views(context, id + 1, sample.camera, sample.content, cached = sample.cached, now = at)
                                .apply(context, FrameLayout(context))
                        },
                    )
                }
            }
        }
    }

    @Test
    fun serverHealthStorage() = capture {
        val stats = parseStats(
            """{"service":{"storage":{"/media/frigate/recordings/archive":{"total":1048576,"used":946176}}}}""",
        )
        HealthScreen(Remote.Ready(stats), { it }, {}, {})
    }

    @Test
    fun savedClips() {
        val at = java.time.LocalDateTime.of(2024, 10, 28, 15, 30).atZone(java.time.ZoneId.systemDefault()).toEpochSecond()
        val clip =
            ExportInfo(
                "one",
                clipName("Front door", com.jtn.frigateviewer.data.ClipRange(at, at + 300)),
                "porch",
                videoPath = "exports/one.mp4",
                date = at.toDouble(),
            )
        capture {
            Chrome {
                Column {
                    DetailHeader("Saved clips", onBack = {})
                    TabSheet {
                        ClipSortLabel()
                        listOf(
                            clip,
                            clip.copy(name = "Visitor at the gate", inProgress = true),
                            clip.copy(name = "Garage recording", videoPath = "", failedJob = true),
                        ).forEach {
                            SavedClipRow(it, "Front door", null, {}, {}, {}, true)
                        }
                    }
                }
            }
        }
    }

    @Test
    fun savedClipStatus() = captureSavedClipStatus(1f)

    @Test
    fun savedClipStatusLargeText() = captureSavedClipStatus(2f)

    private fun captureSavedClipStatus(fontScale: Float) {
        compose.setContent {
            FrigateTheme {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                    Box(Modifier.fillMaxWidth().background(Palette.Background).testTag("saved strip").padding(20.dp)) {
                        ClipStatus(ClipState.Saved("content://clips/one"), onSavedClips = {}, onShare = {})
                    }
                }
            }
        }
        compose.onNodeWithTag("saved strip").captureRoboImage(roborazziOptions = options)
    }

    @Test
    fun clipRange() {
        val at = java.time.LocalDateTime.of(2024, 10, 28, 15, 30).atZone(java.time.ZoneId.systemDefault()).toEpochSecond()
        capture {
            Box(Modifier.fillMaxSize().padding(26.dp), contentAlignment = Alignment.Center) {
                ClipRangeForm(at, at + 120, at + 120, ongoing = true, onDismiss = {}) {}
            }
        }
    }

    @Test
    fun serverVersionNotice() = capture {
        Column(Modifier.padding(12.dp)) {
            Group(stringResource(R.string.set_group_server)) {
                ServerVersionNotice(OkHttpClient(), Remote.Ready("0.19.0"))
                Info(Icons.Outlined.Storage, stringResource(R.string.set_frigate_version), "0.19.0")
            }
        }
    }

    @Test
    fun settings() {
        val vm = viewModel()
        val session = Session(ServerSettings(baseUrl = "http://nvr.lan:5000/", username = "admin"))
        capture { Chrome { SettingsScreen(vm, session) } }
    }

    /**
     * Text at twice its size: a camera's figures stack rather than cut off, and review rows grow,
     * the reviewed one in grey rather than faded.
     */
    @Test
    fun largeText() {
        val session = Session(ServerSettings(baseUrl = "http://nvr.lan:5000/"))
        val imageLoader = ImageLoader(ApplicationProvider.getApplicationContext())
        val item = ReviewItem(
            id = "1",
            camera = "driveway",
            startTime = 1_700_000_000.0,
            endTime = 1_700_000_042.0,
            severity = "alert",
            thumbPath = "/media/frigate/clips/review/thumb-driveway-1.webp",
            data = ReviewData(objects = listOf("person"), zones = listOf("front_yard")),
        )
        capture {
            val density = Density(LocalDensity.current.density, fontScale = 2f)
            // Twelve minutes after the item, so its time reads the same in any time zone.
            CompositionLocalProvider(LocalDensity provides density, LocalNow provides 1_700_000_720_000L) {
                Chrome {
                    Column {
                        StatRow(Modifier.padding(16.dp)) {
                            Stat("Alerts", "12", Palette.Alert) {}
                            Stat("Detections", "140", Palette.Detection) {}
                            Stat("Last activity", "12m", Palette.TextPrimary)
                        }
                        ReviewRow(item, "Driveway", session, imageLoader, onClick = {})
                        ReviewRow(item.copy(id = "2", reviewed = true), "Driveway", session, imageLoader, onClick = {})
                    }
                }
            }
        }
    }

    /** A fixed local date and clock keep day headings and relative times stable in every time zone. */
    private fun historyScreen(
        partial: Boolean = false,
        routes: (RecordedRequest, Long) -> MockResponse? = { _, _ -> null },
        show: (AppViewModel) -> Unit,
    ) {
        MockWebServer().use { server ->
            server.start()
            val day = LocalDate.of(2020, 10, 14)
            val noon = day.atTime(12, 0).atZone(ZoneId.systemDefault()).toEpochSecond()
            val busy = BusyReviewDay(noon, recentVisitor = true)
            val review = """[{"id":"r1","camera":"driveway","start_time":${noon - 120},"end_time":${noon - 100},
                "severity":"alert","thumb_path":"/media/frigate/clips/review/r1.webp","data":{"objects":["person"],
                "detections":["visitor"],"sub_labels":["Alex"],"metadata":{"shortSummary":"A visitor leaves a parcel by the door."}}}]"""
            val vm = compose.showApp(server, temp.root, storeScope, settings = { it.copy(markReviewedOnOpen = false) }, content = { vm ->
                CompositionLocalProvider(LocalClock provides { noon * 1000 }) { FrigateTheme { Phone(false) { App(vm) } } }
            }) { request ->
                routes(request, noon) ?: when (request.url.encodedPath) {
                    "/api/fork/app/config" -> json("""{"cameras":{"driveway":{"friendly_name":"Driveway"}}}""")
                    "/api/profile" -> json("""{"username":"viewer","allowed_cameras":["driveway"]}""")
                    "/api/review" -> if (partial) busy.page(request) else json(review)
                    "/api/events/visitor" -> json(
                        """{"id":"visitor","camera":"driveway","label":"person","start_time":$noon,
                        "sub_label":"Alex","data":{"description":"Alex is carrying a cardboard box."}}""",
                    )
                    "/api/recordings/summary" -> json("""{"$day":true,"${day.minusDays(1)}":true}""")
                    "/api/review/summary" -> json("""{"$day":{"total_alert":1,"total_detection":0}}""")
                    "/api/labels" -> json("""["person","license_plate"]""")
                    else -> if (request.url.encodedPath.endsWith(".webp")) {
                        MockResponse.Builder().body(Buffer().write(driveway)).build()
                    } else {
                        json("{}", 404)
                    }
                }
            }
            compose.runOnIdle { vm.nav.tab = Tab.REVIEW }
            show(vm)
        }
    }

    @Test
    fun cameraCountReview() = historyScreen { vm ->
        compose.runOnIdle {
            vm.nav.openCamera("driveway")
            vm.visitCameraReviews("driveway", Severity.ALERT)
        }
        compose.awaitText("Last 24 hours · 1 to review")
        val title = compose.onNodeWithText("Review").fetchSemanticsNode().boundsInRoot
        val back = compose.onNodeWithContentDescription("Back").fetchSemanticsNode().boundsInRoot
        org.junit.Assert.assertTrue("Back leads the Review header", back.right <= title.left)
        compose.onRoot().captureRoboImage(roborazziOptions = options)
    }

    @Test
    fun reviewDay() = historyScreen {
        compose.awaitText("Last 24 hours · 1 to review")
        compose.onRoot().captureRoboImage(roborazziOptions = options)
    }

    @Test
    fun partialReviewDay() = historyScreen(partial = true) { vm ->
        compose.runOnIdle { vm.cameraFilter = "driveway" }
        compose.awaitMain { vm.reviewStore.listFetches.pageLimitReached && !vm.refreshingReviews }
        compose.awaitText("Show older")
        compose.onRoot().captureRoboImage(roborazziOptions = options)
    }

    @Test
    fun reviewDayPicker() = historyScreen {
        compose.onNodeWithContentDescription("Choose day").performClick()
        compose.awaitText("Yesterday · 0")
        compose.onNode(androidx.compose.ui.test.isDialog()).captureRoboImage(roborazziOptions = options)
    }

    @Test
    fun searchByDay() = historyScreen {
        compose.onNodeWithContentDescription("Search older").performClick()
        compose.awaitMain { compose.onAllNodes(hasContentDescription("Person: Alex", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        compose.awaitText("License plate")
        compose.onRoot().captureRoboImage(roborazziOptions = options)
    }

    @Test
    fun searchOpeningDescription() {
        val reply = CountDownLatch(1)
        historyScreen(routes = { request, noon ->
            when (request.url.encodedPath) {
                "/api/fork/app/config" -> json("""{"cameras":{"driveway":{}},"semantic_search":{"enabled":true}}""")
                "/api/events/search" -> json(
                    """[{"id":"plate","camera":"driveway","label":"license_plate","start_time":$noon,
                        "data":{"description":"A delivery van pulls into the driveway."}}]""",
                )
                "/api/review/event/plate" -> {
                    check(reply.await(10, TimeUnit.SECONDS))
                    json("{}", 404)
                }
                else -> null
            }
        }) { vm ->
            compose.runOnIdle {
                vm.search.inputs = SearchInputs(query = "delivery van")
                vm.nav.push(Overlay.Search)
            }
            compose.awaitText("A delivery van pulls into the driveway.")
            try {
                compose.onNodeWithText("A delivery van pulls into the driveway.").performClick()
                compose.onNodeWithContentDescription("Opening result…", useUnmergedTree = true).assertExists()
                compose.onRoot().captureRoboImage(roborazziOptions = options)
            } finally {
                reply.countDown()
            }
        }
    }

    @Test
    fun searchLoadingMore() {
        val reply = CountDownLatch(1)
        historyScreen(partial = true, routes = { request, _ ->
            if (request.url.encodedPath == "/api/review" && request.url.queryParameter("limit") == "201") {
                check(reply.await(10, TimeUnit.SECONDS))
                json("[]")
            } else {
                null
            }
        }) { vm ->
            compose.runOnIdle { vm.nav.push(Overlay.Search) }
            compose.awaitMain { (vm.search.results as? Remote.Ready)?.value?.hasMore == true }
            val list = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))
            list.performScrollToIndex(201)
            try {
                compose.onNodeWithText("Show more").performClick()
                compose.awaitText("Loading more…")
                compose.onRoot().captureRoboImage(roborazziOptions = options)
            } finally {
                reply.countDown()
            }
        }
    }

    @Test
    fun eventWithDescription() = historyScreen {
        compose.onNode(hasContentDescription("Person: Alex", substring = true)).performClick()
        compose.awaitText("Video no longer kept")
        compose.awaitMain {
            compose.onAllNodes(hasContentDescription("Recorded picture"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        compose.awaitText("Alex is carrying a cardboard box.")
        compose.onRoot().captureRoboImage(roborazziOptions = options)
    }

    /** The app's backdrop behind the tabs, as `App` draws it. */
    @Composable
    private fun Chrome(content: @Composable () -> Unit) {
        Box(Modifier.fillMaxSize().background(Palette.Chrome)) { content() }
    }

    internal companion object {
        /** Flat sky, lawn and pavement keep the snapshot and its high-contrast overlay deterministic. */
        val driveway: ByteArray by lazy {
            val frame = Bitmap.createBitmap(96, 54, Bitmap.Config.ARGB_8888)
            for (y in 0 until frame.height) {
                for (x in 0 until frame.width) {
                    val color = when {
                        y < 19 -> 0xffc7dce6
                        y < 29 - (x / 12 % 3) -> 0xff658078
                        x in (48 - y / 2)..(49 + y / 2) -> 0xffb4b1a8
                        else -> 0xff81946e
                    }
                    frame.setPixel(x, y, color.toInt())
                }
            }
            ByteArrayOutputStream().use { sink ->
                frame.compress(Bitmap.CompressFormat.PNG, 100, sink)
                sink.toByteArray()
            }
        }

        /**
         * Text is drawn by the host's native graphics, which can differ by a few
         * antialiased pixels between macOS and Linux CI; a real change moves far more.
         */
        val options = RoborazziOptions(compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0.01f))
    }
}
