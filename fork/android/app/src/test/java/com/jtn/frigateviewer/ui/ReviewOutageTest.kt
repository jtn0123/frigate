package com.jtn.frigateviewer.ui

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
import org.junit.Assert.assertTrue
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
        compose.onNodeWithContentDescription("Picture unavailable", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithContentDescription("Person alert", substring = true)
            .assert(
                androidx.compose.ui.test.SemanticsMatcher("row label includes Picture unavailable") { node ->
                    node.config[androidx.compose.ui.semantics.SemanticsProperties.ContentDescription]
                        .any { "Picture unavailable" in it }
                },
            )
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
        compose.onNodeWithContentDescription("Person alert", substring = true)
            .assert(
                androidx.compose.ui.test.SemanticsMatcher("row label omits Picture unavailable once loaded") { node ->
                    node.config[androidx.compose.ui.semantics.SemanticsProperties.ContentDescription]
                        .none { "Picture unavailable" in it }
                },
            )
    }

    @Test
    fun thumbnailStillLoadingAtRecoveryRetriesOnceAfterFailing() {
        val now = System.currentTimeMillis() / 1000
        val alert = "[${reviewJson("r1", "street", "alert", now - 30)}]"
        val reviewDown = AtomicBoolean(false)
        val firstThumbStarted = CountDownLatch(1)
        val releaseFirstThumb = CountDownLatch(1)
        val thumbCalls = AtomicInteger()
        val vm = compose.showApp(server.server, temp.root, scope) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/config" -> json(camerasJson)
                "/api/review" -> if (reviewDown.get()) json("{}", 503) else json(alert)
                "/clips/review/r1.webp" -> if (thumbCalls.incrementAndGet() == 1) {
                    firstThumbStarted.countDown()
                    check(releaseFirstThumb.await(10, TimeUnit.SECONDS))
                    json("{}", 503)
                } else {
                    MockResponse.Builder().body(Buffer().write(ScreenshotTest.driveway)).build()
                }
                else -> null
            }
        }

        try {
            compose.runOnIdle { vm.nav.tab = Tab.REVIEW }
            compose.awaitMain(what = "first thumbnail request started") { firstThumbStarted.count == 0L }

            // Outage starts and recovers while the first thumbnail request is still in flight.
            reviewDown.set(true)
            compose.runOnIdle { vm.refreshReviews() }
            compose.awaitMain { vm.reviewStore.cachedAt != null && !vm.refreshingReviews }
            reviewDown.set(false)
            compose.onNodeWithText("Retry").performClick()
            compose.awaitMain { vm.reviewStore.cachedAt == null && !vm.refreshingReviews }
            assertEquals(1, thumbCalls.get())
        } finally {
            releaseFirstThumb.countDown()
        }

        // Once the pre-recovery request fails, it retries once and loads the image.
        compose.awaitMain(what = "thumbnail retried after late failure") {
            compose.onAllNodesWithTag(THUMBNAIL_LOADED_TAG, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(2, thumbCalls.get())
        compose.onNodeWithTag(THUMBNAIL_PLACEHOLDER_TAG, useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun sessionImageLoaderTrimsOnBackgroundAndEmptiesOldCacheOnSwitchOrClear() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val holder = SessionImageLoader()
        val firstClient = OkHttpClient()
        val secondClient = OkHttpClient()
        val key = MemoryCache.Key("https://frigate.lan/clips/review/r1.webp")
        val value = MemoryCache.Value(Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).asImage())

        val firstLoader = holder.get(context, firstClient)
        assertSame(firstLoader, holder.get(context, firstClient))
        val firstCache = requireNotNull(firstLoader.memoryCache)
        firstCache[key] = value

        // Coil calls memoryCache.clear() on TRIM_MEMORY_BACKGROUND and shutdown(); the cache trims instead of emptying.
        firstCache.clear()
        assertNotNull(firstCache[key])
        firstLoader.shutdown()
        assertNotNull("shutdown() alone only trims, so release() must follow", firstCache[key])

        // Switching clients empties the old cache completely, not only builds a new loader.
        val secondLoader = holder.get(context, secondClient)
        assertNotSame(firstLoader, secondLoader)
        assertNull(firstCache[key])
        assertEquals(0L, firstCache.size)

        // Clearing the holder empties the active cache completely too.
        val secondCache = requireNotNull(secondLoader.memoryCache)
        secondCache[key] = value
        holder.clear()
        assertNull(secondCache[key])
        assertEquals(0L, secondCache.size)
    }

    @Test
    fun backgroundSignOutAndServerSwitchEmptyThumbnailCacheWithoutRecomposition() {
        val now = System.currentTimeMillis() / 1000
        val alert = "[${reviewJson("r1", "street", "alert", now - 30)}]"
        var composed by mutableStateOf(true)
        val vm = compose.showApp(
            server.server,
            temp.root,
            scope,
            content = { model -> if (composed) App(model) },
        ) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/config" -> json(camerasJson)
                "/api/review" -> json(alert)
                "/clips/review/r1.webp" -> MockResponse.Builder().body(Buffer().write(ScreenshotTest.driveway)).build()
                else -> null
            }
        }
        compose.runOnIdle { vm.nav.tab = Tab.REVIEW }
        compose.awaitMain(what = "thumbnail cached before background sign-out") {
            compose.onAllNodesWithTag(THUMBNAIL_LOADED_TAG, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        val context = ApplicationProvider.getApplicationContext<Context>()
        val cacheBeforeLogout = requireNotNull(vm.images.get(context, requireNotNull(vm.session).client).memoryCache)
        assertTrue("thumbnail stored in memory cache", cacheBeforeLogout.keys.isNotEmpty())

        // Stop composing App (backgrounded Activity) and sign out: the cache empties immediately with no recomposition.
        compose.runOnIdle { composed = false }
        compose.waitForIdle()
        compose.runOnIdle { vm.logout() }
        compose.awaitMain(what = "signed out") { vm.session == null }
        assertTrue("background sign-out empties memory cache", cacheBeforeLogout.keys.isEmpty())
        assertEquals(0L, cacheBeforeLogout.size)

        // Sign back in, cache a thumbnail, then switch servers via login: the previous session's cache is emptied immediately.
        compose.runOnIdle { composed = true }
        compose.runOnIdle { vm.login(server.server.url("/").toString(), "", "", selfSignedCert = false) }
        compose.awaitMain(what = "signed in again") { vm.session != null }
        compose.runOnIdle { vm.nav.tab = Tab.REVIEW }
        compose.awaitMain(what = "thumbnail cached before server switch") {
            compose.onAllNodesWithTag(THUMBNAIL_LOADED_TAG, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        val previousSession = requireNotNull(vm.session)
        val cacheBeforeSwitch = requireNotNull(vm.images.get(context, previousSession.client).memoryCache)
        assertTrue(cacheBeforeSwitch.keys.isNotEmpty())
        compose.runOnIdle { composed = false }
        compose.waitForIdle()
        compose.runOnIdle { vm.login(server.server.url("/").toString(), "", "", selfSignedCert = false) }
        compose.awaitMain(what = "new session started") { vm.session != null && vm.session !== previousSession }
        assertTrue("server switch empties previous cache", cacheBeforeSwitch.keys.isEmpty())
        assertEquals(0L, cacheBeforeSwitch.size)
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

        // ReviewStore.listCachedAt reflects the live upsert (same moment as the camera frame), while cachedAt keeps the HTTP fetch time.
        assertEquals(snapshots["street"].takenAt, store.listCachedAt)
        assertEquals(1_700_000_000_000L, store.cachedAt)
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
        assertNull(store.listCachedAt)
        assertNull(store.fetches.lastFailedAt)
    }

    @Test
    fun headerReportsUnreviewedAlertsPlainlyAcrossEveryFilter() {
        val now = System.currentTimeMillis() / 1000
        val singleUnreviewedWithReviewedLot = AtomicBoolean(false)
        val vm = compose.showApp(server.server, temp.root, scope) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/config" -> json(camerasJson)
                "/api/review" -> if (singleUnreviewedWithReviewedLot.get()) {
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

        // Filtering to Lot (empty) while Street has 2 unreviewed alerts states the fact plainly.
        compose.onNodeWithText("Lot").performClick()
        compose.awaitText("Last 24 hours · 2 alerts on other cameras")
        compose.onNodeWithText("Alerts 0").performClick()
        compose.awaitText("Last 24 hours · 2 alerts on other cameras")
        compose.onNodeWithText("Detections 0").performClick()
        compose.awaitText("Last 24 hours · 2 alerts on other cameras")
        compose.onNodeWithText("All caught up", substring = true).assertDoesNotExist()

        // Lot has reviewed alerts and detections while Street has 1 unreviewed alert: singular count, never "Reviewed" or "All caught up".
        singleUnreviewedWithReviewedLot.set(true)
        compose.runOnIdle { vm.refreshReviews() }
        compose.awaitMain { !vm.refreshingReviews && vm.reviewCounts.detections == 1 }
        compose.awaitText("Last 24 hours · 1 alert on other cameras")
        compose.onNodeWithText("Alerts 0").performClick()
        compose.awaitText("Last 24 hours · 1 alert on other cameras")
        compose.onNodeWithText("All 0").performClick()
        compose.awaitText("Last 24 hours · 1 alert on other cameras")
        compose.onNodeWithText("All caught up", substring = true).assertDoesNotExist()
    }

    @Test
    fun headerShowsEmptyFilterOrCaughtUpWhenNoUnreviewedAlertsRemain() {
        val now = System.currentTimeMillis() / 1000
        val mode = AtomicInteger(0)
        val vm = compose.showApp(server.server, temp.root, scope) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/config" -> json(camerasJson)
                "/api/review" -> when (mode.get()) {
                    0 -> json("[]")
                    1 -> json("[${reviewJson("a1", "street", "alert", now - 30, reviewed = true)}]")
                    else -> json(
                        "[${reviewJson("a1", "street", "alert", now - 30, reviewed = true)}," +
                            "${reviewJson("d1", "street", "detection", now - 50, reviewed = true)}]",
                    )
                }
                else -> null
            }
        }

        // No items at all: empty Alerts/Detections state the empty filter; All says All caught up.
        compose.runOnIdle { vm.nav.tab = Tab.REVIEW }
        compose.awaitText("Last 24 hours · No alerts")
        compose.onNodeWithText("Detections 0").performClick()
        compose.awaitText("Last 24 hours · No detections")
        compose.onNodeWithText("All 0").performClick()
        compose.awaitText("Last 24 hours · All caught up")

        // All alerts reviewed, 0 detections: Alerts and All say All caught up; Detections says No detections.
        mode.set(1)
        compose.runOnIdle {
            vm.chooseReviewSeverity(Severity.ALERT)
            vm.refreshReviews()
        }
        compose.awaitMain { !vm.refreshingReviews && vm.reviewCounts.alerts == 1 }
        compose.awaitText("Last 24 hours · All caught up")
        compose.onNodeWithText("All 0").performClick()
        compose.awaitText("Last 24 hours · All caught up")
        compose.onNodeWithText("Detections 0").performClick()
        compose.awaitText("Last 24 hours · No detections")

        // All alerts and detections reviewed: Detections says All caught up too.
        mode.set(2)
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
                "/api/fork/app/config" -> if (down.get()) {
                    json("{}", 503)
                } else {
                    json("""{"cameras":{"driveway":{"friendly_name":"Driveway"}}}""")
                }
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
        compose.runOnIdle {
            vm.refreshCameras()
            vm.refreshReviews()
        }
        compose.awaitMain { vm.cameraStatus.cachedAt != null && vm.reviewStore.cachedAt != null && !vm.refreshingReviews }
        compose.awaitText("Can't reach Frigate")
        compose.onNodeWithText("Last 24 hours · 2 to review").assertExists()
        compose.onRoot().captureRoboImage(roborazziOptions = ScreenshotTest.options)
    }
}
