package com.jtn.frigateviewer.ui

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import coil3.asImage
import coil3.memory.MemoryCache
import com.github.takahirom.roborazzi.captureRoboImage
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.ReviewItem
import com.jtn.frigateviewer.data.Severity
import com.jtn.frigateviewer.data.buildHttpClient
import java.io.IOException
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.junit4.MockWebServerRule
import okhttp3.OkHttpClient
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Review thumbnails, outage header counts and ages, and filter caught-up wording under Robolectric. */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h891dp-xxhdpi")
@RunWith(RobolectricTestRunner::class)
class ReviewOutageTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val server = MockWebServerRule()

    @get:Rule val temp = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val camerasJson = """{"cameras":{"lot":{"friendly_name":"Lot"},"street":{"friendly_name":"Street"}}}"""

    @After
    fun tearDown() = scope.cancel()

    private fun reviewJson(id: String, camera: String, severity: String, start: Long, reviewed: Boolean = false) =
        """{"id":"$id","camera":"$camera","start_time":$start,"end_time":${start + 15},
            "has_been_reviewed":$reviewed,"severity":"$severity","thumb_path":"/media/frigate/clips/review/$id.webp",
            "data":{"objects":["person"],"zones":[],"audio":[]}}"""

    @Test
    fun thumbnailLoadedBeforeOutageStaysVisibleAcrossTabSwitchAndRecreation() {
        val now = System.currentTimeMillis() / 1000
        val alert = "[${reviewJson("r1", "street", "alert", now - 30)}]"
        val down = AtomicBoolean(false)
        val thumbRequests = AtomicInteger()
        val restoration = StateRestorationTester(compose)
        val vm = compose.showApp(server.server, temp.root, scope, restoration = restoration) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/config" -> json(camerasJson)
                "/api/review" -> if (down.get()) json("{}", 503) else json(alert)
                "/clips/review/r1.webp" -> {
                    thumbRequests.incrementAndGet()
                    if (down.get()) json("{}", 503) else MockResponse.Builder().body(Buffer().write(ScreenshotTest.driveway)).build()
                }
                else -> null
            }
        }

        compose.runOnIdle { vm.nav.tab = Tab.REVIEW }
        compose.awaitMain(what = "initial thumbnail load") {
            compose.onAllNodesWithTag(THUMBNAIL_LOADED_TAG, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(1, thumbRequests.get())
        compose.onNodeWithTag(THUMBNAIL_PLACEHOLDER_TAG, useUnmergedTree = true).assertDoesNotExist()

        // Server goes unreachable: refreshing and switching tabs keeps the cached thumbnail.
        down.set(true)
        compose.runOnIdle { vm.refreshReviews() }
        compose.awaitMain { vm.reviewStore.cachedAt != null && !vm.refreshingReviews }
        compose.runOnIdle { vm.nav.tab = Tab.CAMERAS }
        compose.waitForIdle()
        compose.runOnIdle { vm.nav.tab = Tab.REVIEW }
        compose.awaitMain(what = "cached thumbnail after tab switch") {
            compose.onAllNodesWithTag(THUMBNAIL_LOADED_TAG, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag(THUMBNAIL_PLACEHOLDER_TAG, useUnmergedTree = true).assertDoesNotExist()

        // Recreating the composition (as on a font-scale or density config change) still keeps the cached thumbnail.
        restoration.emulateSavedInstanceStateRestore()
        compose.awaitMain(what = "cached thumbnail after recreation") {
            compose.onAllNodesWithTag(THUMBNAIL_LOADED_TAG, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag(THUMBNAIL_PLACEHOLDER_TAG, useUnmergedTree = true).assertDoesNotExist()
        assertEquals(1, thumbRequests.get())
    }

    @Test
    fun unloadedThumbnailShowsPlaceholderDuringOutageAndLoadsAfterRecovery() {
        val now = System.currentTimeMillis() / 1000
        val alert = "[${reviewJson("r1", "street", "alert", now - 30)}]"
        val reviewDown = AtomicBoolean(false)
        val thumbDown = AtomicBoolean(true)
        val vm = compose.showApp(server.server, temp.root, scope) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/config" -> json(camerasJson)
                "/api/review" -> if (reviewDown.get()) json("{}", 503) else json(alert)
                "/clips/review/r1.webp" -> if (thumbDown.get()) {
                    json("{}", 503)
                } else {
                    MockResponse.Builder().body(Buffer().write(ScreenshotTest.driveway)).build()
                }
                else -> null
            }
        }

        compose.runOnIdle { vm.nav.tab = Tab.REVIEW }
        compose.awaitMain(what = "thumbnail placeholder on failure") {
            compose.onAllNodesWithTag(THUMBNAIL_PLACEHOLDER_TAG, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag(THUMBNAIL_LOADED_TAG, useUnmergedTree = true).assertDoesNotExist()

        // Enter outage, then recover: tapping Retry reloads both the list and the failed thumbnail.
        reviewDown.set(true)
        compose.runOnIdle { vm.refreshReviews() }
        compose.awaitMain { vm.reviewStore.cachedAt != null && !vm.refreshingReviews }
        compose.onNodeWithTag(THUMBNAIL_PLACEHOLDER_TAG, useUnmergedTree = true).assertIsDisplayed()

        reviewDown.set(false)
        thumbDown.set(false)
        compose.onNodeWithText("Retry").performClick()
        compose.awaitMain(what = "thumbnail loaded after recovery") {
            compose.onAllNodesWithTag(THUMBNAIL_LOADED_TAG, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag(THUMBNAIL_PLACEHOLDER_TAG, useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun retainedMemoryCacheKeepsThumbnailsOnBackgroundTrimAndClearsOnRelease() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val delegate = MemoryCache.Builder().maxSizeBytes(1024L * 1024L).build()
        val cache = RetainedMemoryCache(delegate, backgroundBytes = 64L * 1024L)
        val key = MemoryCache.Key("https://frigate.lan/clips/review/r1.webp")
        val value = MemoryCache.Value(Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).asImage())
        cache[key] = value

        // Coil calls clear() on TRIM_MEMORY_BACKGROUND; bounded entries remain available.
        cache.clear()
        assertNotNull(cache[key])

        // Sign-out calls release(), emptying everything.
        cache.release()
        assertNull(cache[key])

        val holder = SessionImageLoader()
        val firstClient = OkHttpClient()
        val secondClient = OkHttpClient()
        val first = holder.get(context, firstClient)
        assertSame(first, holder.get(context, firstClient))
        val second = holder.get(context, secondClient)
        assertNotSame(first, second)
        holder.clear()
    }

    @Test
    fun reviewHeaderKeepsCountDuringOutageAndBannerAgeMatchesCameraTiles() {
        var fakeClock = 1_700_000_000_000L
        val api = FrigateApi(buildHttpClient(null, pin = null), server.server.url("/").toString())
        val down = AtomicBoolean(false)
        server.server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest) = when (request.url.encodedPath) {
                "/api/review" -> if (down.get()) {
                    json("{}", 503)
                } else {
                    json("[${reviewJson("a1", "street", "alert", fakeClock / 1000 - 20)}]")
                }
                else -> json("{}")
            }
        }
        val store = ReviewStore(scope, clock = { fakeClock }) {}
        val snapshots = Snapshots(clock = { fakeClock })
        runBlocking {
            store.refresh(api)!!.join()
            // Live activity and a camera frame both arrive 1 minute later while the server is up.
            fakeClock += 60_000L
            store.upsert(
                ReviewItem(
                    id = "a2",
                    camera = "street",
                    startTime = fakeClock / 1000.0,
                    endTime = null,
                    severity = "alert",
                    thumbPath = "/media/frigate/clips/review/a2.webp",
                ),
            )
            snapshots.refresh("street", 5_000L) { PreviewFrame(ScreenshotTest.driveway, offline = false) }
            // Server goes unreachable; both checks fail 95 seconds later.
            down.set(true)
            fakeClock += 95_000L
            store.refresh(api)!!.join()
            snapshots.refresh("street", 5_000L) { throw IOException("down") }
        }

        // ReviewStore's cachedAt reflects the live upsert (same moment as the camera frame), and lastFailedAt matches checkedAt.
        assertEquals(snapshots["street"].takenAt, store.cachedAt)
        assertEquals(snapshots["street"].checkedAt, store.fetches.lastFailedAt)

        // Even when LocalNow is still on the previous minute boundary (35s behind fakeClock), both ages agree at 1m ago.
        val staleMinuteNow = fakeClock - 35_000L
        assertEquals("Last seen 1m ago", snapshots["street"].label!!.english())

        compose.setContent {
            FrigateTheme {
                CompositionLocalProvider(LocalNow provides maxOf(staleMinuteNow, store.fetches.lastFailedAt ?: 0L)) {
                    CachedStatusLine(store.fetches.status, store.listCachedAt!!, onRetry = {})
                }
            }
        }
        compose.onNodeWithText("Can't reach Frigate · Last updated 1m ago").assertIsDisplayed()
        assertEquals("2 to review", store.headerDetail(trackReviews = true)?.english())

        // Under Detections with 2 unreviewed alerts during outage, keep the known alert count.
        store.severity = Severity.DETECTION
        assertEquals("2 alerts to review", store.headerDetail(trackReviews = true)?.english())
        store.reset()
        assertNull(store.cachedAt)
        assertNull(store.fetches.lastFailedAt)
    }

    @Test
    fun headerNeverClaimsCaughtUpWhileUnreviewedAlertsExist() {
        val now = System.currentTimeMillis() / 1000
        val includeReviewedOnLot = AtomicBoolean(false)
        val vm = compose.showApp(server.server, temp.root, scope) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/config" -> json(camerasJson)
                "/api/review" -> if (includeReviewedOnLot.get()) {
                    json(
                        "[${reviewJson("a1", "street", "alert", now - 30)}," +
                            "${reviewJson("a3", "lot", "alert", now - 40, reviewed = true)}," +
                            "${reviewJson("d1", "lot", "detection", now - 50, reviewed = true)}]",
                    )
                } else {
                    json(
                        "[${reviewJson("a1", "street", "alert", now - 30)}," +
                            "${reviewJson("a2", "street", "alert", now - 60)}]",
                    )
                }
                else -> null
            }
        }

        // 2 unreviewed alerts on Street, 0 detections, 0 on Lot.
        compose.runOnIdle { vm.nav.tab = Tab.REVIEW }
        compose.awaitText("Last 24 hours · 2 to review")
        compose.onNodeWithText("Detections 0").performClick()
        compose.awaitText("Last 24 hours · 2 alerts to review")
        compose.onNodeWithText("All caught up", substring = true).assertDoesNotExist()
        compose.onNodeWithText("All 2").performClick()
        compose.awaitText("Last 24 hours · 2 to review")

        // Filtering to Lot (empty) while Street has unreviewed alerts must never say All caught up.
        compose.onNodeWithText("Lot").performClick()
        compose.awaitText("Last 24 hours · Nothing to review")
        compose.onNodeWithText("All caught up", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Alerts 0").performClick()
        compose.awaitText("Last 24 hours · No alerts")
        compose.onNodeWithText("Detections 0").performClick()
        compose.awaitText("Last 24 hours · No detections")
        compose.onNodeWithText("All caught up", substring = true).assertDoesNotExist()

        // Lot has reviewed alerts and detections while Street still has an unreviewed alert.
        includeReviewedOnLot.set(true)
        compose.runOnIdle { vm.refreshReviews() }
        compose.awaitMain { !vm.refreshingReviews && vm.reviewCounts.detections == 1 }
        compose.awaitText("Last 24 hours · Detections reviewed")
        compose.onNodeWithText("Alerts 1").performClick()
        compose.awaitText("Last 24 hours · Alerts reviewed")
        compose.onNodeWithText("All 2").performClick()
        compose.awaitText("Last 24 hours · Reviewed")
        compose.onNodeWithText("All caught up", substring = true).assertDoesNotExist()
    }

    @Test
    fun headerShowsCaughtUpOnceAllAlertsAreReviewed() {
        val now = System.currentTimeMillis() / 1000
        val includeDetection = AtomicBoolean(false)
        val vm = compose.showApp(server.server, temp.root, scope) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/config" -> json(camerasJson)
                "/api/review" -> if (includeDetection.get()) {
                    json(
                        "[${reviewJson("a1", "street", "alert", now - 30, reviewed = true)}," +
                            "${reviewJson("d1", "street", "detection", now - 50, reviewed = true)}]",
                    )
                } else {
                    json("[${reviewJson("a1", "street", "alert", now - 30, reviewed = true)}]")
                }
                else -> null
            }
        }

        // All alerts reviewed, 0 detections: Alerts and All say All caught up; Detections says No detections.
        compose.runOnIdle { vm.nav.tab = Tab.REVIEW }
        compose.awaitText("Last 24 hours · All caught up")
        compose.onNodeWithText("All 1").performClick()
        compose.awaitText("Last 24 hours · All caught up")
        compose.onNodeWithText("Detections 0").performClick()
        compose.awaitText("Last 24 hours · No detections")

        // All alerts and detections reviewed: Detections says All caught up too.
        includeDetection.set(true)
        compose.runOnIdle { vm.refreshReviews() }
        compose.awaitMain { !vm.refreshingReviews && vm.reviewCounts.detections == 1 }
        compose.awaitText("Last 24 hours · All caught up")
        compose.onAllNodesWithText("Last 24 hours · All caught up").assertCountEquals(1)
    }

    @Test
    fun reviewOutage() {
        val day = LocalDate.of(2020, 10, 14)
        val noon = day.atTime(12, 0).atZone(ZoneId.systemDefault()).toEpochSecond()
        val down = AtomicBoolean(false)
        val vm = compose.showApp(
            server.server,
            temp.root,
            scope,
            settings = { it.copy(markReviewedOnOpen = false) },
            content = { model ->
                CompositionLocalProvider(LocalClock provides { noon * 1000 }) { FrigateTheme { Phone(false) { App(model) } } }
            },
        ) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/config" -> json("""{"cameras":{"driveway":{"friendly_name":"Driveway"}}}""")
                "/api/review" -> if (down.get()) {
                    json("{}", 503)
                } else {
                    json(
                        """[{"id":"r1","camera":"driveway","start_time":${noon - 120},"end_time":${noon - 100},
                            "severity":"alert","thumb_path":"/media/frigate/clips/review/r1.webp",
                            "data":{"objects":["person"],"sub_labels":["Alex"]}},
                            {"id":"r2","camera":"driveway","start_time":${noon - 300},"end_time":${noon - 270},
                            "severity":"alert","thumb_path":"/media/frigate/clips/review/r2.webp",
                            "data":{"objects":["car"]}}]""",
                    )
                }
                "/clips/review/r1.webp" -> if (down.get()) {
                    json("{}", 503)
                } else {
                    MockResponse.Builder().body(Buffer().write(ScreenshotTest.driveway)).build()
                }
                "/clips/review/r2.webp" -> json("{}", 503)
                else -> null
            }
        }
        compose.runOnIdle { vm.nav.tab = Tab.REVIEW }
        compose.awaitText("Last 24 hours · 2 to review")
        compose.awaitMain {
            compose.onAllNodesWithTag(THUMBNAIL_LOADED_TAG, useUnmergedTree = true).fetchSemanticsNodes().size == 1 &&
                compose.onAllNodesWithTag(THUMBNAIL_PLACEHOLDER_TAG, useUnmergedTree = true).fetchSemanticsNodes().size == 1
        }
        down.set(true)
        compose.runOnIdle { vm.refreshReviews() }
        compose.awaitMain { vm.reviewStore.cachedAt != null && !vm.refreshingReviews }
        compose.awaitText("Can't reach Frigate")
        compose.onNodeWithText("Last 24 hours · 2 to review").assertExists()
        compose.onRoot().captureRoboImage(roborazziOptions = ScreenshotTest.options)
    }
}
