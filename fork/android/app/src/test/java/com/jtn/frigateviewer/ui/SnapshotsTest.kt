package com.jtn.frigateviewer.ui

import android.graphics.Bitmap
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.jtn.frigateviewer.data.AuthException
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.HttpException
import com.jtn.frigateviewer.data.buildHttpClient
import com.jtn.frigateviewer.data.decodeBoundedBitmap
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.junit4.MockWebServerRule
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

/** Each camera's latest picture, and marking one that has stopped coming as offline. */
// Real bitmaps, so pictures are made and decoded as on a phone.
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class SnapshotsTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val serverRule = MockWebServerRule()

    @get:Rule val temp = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Volatile private var now = 1_000_000L

    private val picture = ImageBitmap(1, 1)

    @Test
    fun aPictureThatStopsComingIsMarkedOfflineAfterTwoIntervals() = runTest {
        val down = AtomicBoolean(false)
        val snapshots = Snapshots(clock = { now }, decode = { _, _ -> picture })
        val following = launch {
            snapshots.follow("yard", intervalMs = 5_000) {
                if (down.get()) throw IOException("down") else PreviewFrame(byteArrayOf(1), offline = false)
            }
        }
        runCurrent()
        assertSame(picture, snapshots["yard"].frame)
        assertNull(snapshots["yard"].staleMs)

        down.set(true)
        now += 5_000
        advanceTimeBy(5_001)
        assertSame("The last picture stays up", picture, snapshots["yard"].frame)
        assertNull("One missed refresh is not offline yet", snapshots["yard"].staleMs)

        now += 7_000
        advanceTimeBy(5_000)
        assertEquals(12_000L, snapshots["yard"].staleMs)
        assertEquals("Last seen 12s ago", stalePictureLabel(12_000).english())

        down.set(false)
        now += 10_000
        advanceTimeBy(10_000)
        assertNull("A new picture is live again", snapshots["yard"].staleMs)
        following.cancel()
    }

    @Test
    fun repeatedFailuresBackOffAndSuccessAndForegroundResetTheDelay() = runTest {
        val snapshots = Snapshots(decode = { _, _ -> picture })
        val attempts = mutableListOf<Long>()
        var down = true
        fun follow() = backgroundScope.launch {
            snapshots.follow("yard", 1_000) {
                attempts += testScheduler.currentTime
                if (down) throw IOException("offline")
                PreviewFrame(byteArrayOf(1), false)
            }
        }
        val first = follow()
        advanceTimeBy(46_000)
        assertEquals(listOf(0L, 1000L, 3000L, 7000L, 15000L, 30000L, 45000L), attempts)
        snapshots.routeChanged()
        runCurrent()
        assertEquals(46_000L, attempts.last())
        advanceTimeBy(1_001)
        assertEquals(47_000L, attempts.last())
        first.cancel()
        snapshots.routeChanged()
        advanceTimeBy(78_000)
        assertEquals(47_000L, attempts.last())
        follow()
        runCurrent()
        assertEquals(125_001L, attempts.last())
        down = false
        advanceTimeBy(2_001)
        assertEquals(listOf(125_001L, 126_001L, 127_001L), attempts.takeLast(3))
    }

    @Test
    fun aPlaceholderKeepsTheLiveFrameAndBacksOffUntilARealImageArrives() = runTest {
        val server = serverRule.server
        val api = FrigateApi(buildHttpClient(null, null), server.url("/").toString())
        server.enqueue(MockResponse.Builder().body(Buffer().write(png)).build())
        server.enqueue(MockResponse.Builder().addHeader("X-Frigate-Placeholder", "true").body(Buffer().write(png)).build())
        val live = requireNotNull(api.cameraPreview("yard", 180))
        val placeholder = api.cameraPreview("yard", 180)
        val snapshots = Snapshots(clock = { testScheduler.currentTime }, decode = { _, _ -> picture })
        val attempts = mutableListOf<Long>()
        var reply = placeholder
        snapshots.refresh("yard", 1_000) { live }
        backgroundScope.launch {
            snapshots.follow("yard", 1_000) {
                attempts += testScheduler.currentTime
                reply
            }
        }
        advanceTimeBy(7_001)
        assertEquals(listOf(0L, 1000L, 3000L, 7000L), attempts)
        assertTrue(snapshots["yard"].failed)
        assertFalse(snapshots["yard"].offlinePreview)
        assertSame(picture, snapshots["yard"].frame)
        assertEquals(0L, snapshots["yard"].takenAt)
        reply = live
        advanceTimeBy(9_000)
        assertEquals(listOf(15_000L, 16_000L), attempts.takeLast(2))
        assertFalse(snapshots["yard"].failed)
        assertEquals(16_000L, snapshots["yard"].takenAt)
    }

    @Test
    fun offlineRepliesNeverAdvanceTheLiveReceiptAndIdenticalOnlinePicturesRecover() = runTest {
        val snapshots = Snapshots(clock = { now }, decode = { _, _ -> picture })
        val bytes = byteArrayOf(1)
        snapshots.refresh("yard", 5_000) { PreviewFrame(bytes, offline = false) }
        val lastLive = now
        repeat(3) {
            now += 5_000
            snapshots.refresh("yard", 5_000) { PreviewFrame(bytes, offline = true) }
            assertEquals("Camera offline · Last available image", snapshots["yard"].label?.english())
            assertEquals(lastLive, snapshots["yard"].takenAt)
            assertEquals(now, snapshots["yard"].checkedAt)
        }
        repeat(2) {
            now += 5_000
            snapshots.refresh("yard", 5_000) { PreviewFrame(bytes, offline = false) }
            assertNull(snapshots["yard"].label)
            assertEquals(now, snapshots["yard"].takenAt)
        }
    }

    @Test
    fun anEarlierOnlineRequestCannotOverwriteANewerOfflinePreview() = runTest {
        val snapshots = Snapshots(clock = { now }, decode = { _, _ -> picture })
        val late = kotlinx.coroutines.CompletableDeferred<PreviewFrame>()
        val first = launch { snapshots.refresh("yard", 5_000) { late.await() } }
        runCurrent()
        snapshots.refresh("yard", 1_000) { PreviewFrame(byteArrayOf(1), true) }
        late.complete(PreviewFrame(byteArrayOf(1), false))
        first.join()
        assertTrue(snapshots["yard"].offlinePreview)
        assertEquals(0, snapshots["yard"].takenAt)
    }

    @Test
    fun aWarmReturnLabelsTheOldImageWhileTheNewRequestIsPending() = runTest {
        val snapshots = Snapshots(clock = { now }, decode = { _, _ -> picture })
        snapshots.refresh("yard", 5_000) { PreviewFrame(byteArrayOf(1), offline = false) }
        snapshots.refresh("yard", 5_000) { throw HttpException(503, "down") }
        snapshots.refresh("yard", 5_000) { throw HttpException(503, "down") }
        assertEquals(2, snapshots["yard"].consecutiveUnreachable)
        now += 60_000
        val following = launch { snapshots.follow("yard", 5_000) { kotlinx.coroutines.awaitCancellation() } }
        runCurrent()
        assertEquals("Last available image", snapshots["yard"].label?.english())
        assertEquals(0, snapshots["yard"].consecutiveUnreachable)
        assertEquals(now - 60_000, snapshots["yard"].checkedAt)
        following.cancel()
    }

    @Test
    fun withoutAPictureAFailureIsNotOfflineButUnavailable() = runTest {
        val snapshots = Snapshots(clock = { now }, decode = { _, _ -> picture })
        snapshots.refresh("yard", 1_000) { throw IOException("down") }
        now += 60_000
        snapshots.refresh("yard", 1_000) { throw IOException("down") }

        assertTrue(snapshots["yard"].failed)
        assertNull(snapshots["yard"].staleMs)
    }

    @Test
    fun forbiddenRemovesAPreviouslyAllowedPicture() = runTest {
        val snapshots = Snapshots(clock = { now }, decode = { _, _ -> picture })
        snapshots.refresh("yard", 5_000) { PreviewFrame(byteArrayOf(1), false) }
        snapshots.refresh("yard", 5_000) { throw HttpException(403, "denied") }
        assertNull(snapshots["yard"].frame)
        assertTrue(snapshots["yard"].failed)
    }

    @Test
    fun anExpiredLoginIsReportedRatherThanCountedAsAMissedPicture() = runTest {
        val snapshots = Snapshots(clock = { now }, decode = { _, _ -> picture })
        var lost = 0
        snapshots.refresh("yard", 1_000, onSessionLost = { lost++ }) { throw IOException("down") }
        assertEquals("Not for a network failure", 0, lost)
        snapshots.refresh("yard", 1_000, onSessionLost = { lost++ }) { throw AuthException("401") }
        assertEquals(1, lost)
        assertTrue(snapshots["yard"].failed)
    }

    @Test
    fun aRefusedPictureWithAValidProfileShowsAnErrorAndKeepsTheSession() {
        val vm = compose.showApp(serverRule.server, temp.root, scope, settings = { it.copy(token = "jwt1") }) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/config" -> json("""{"cameras": {"driveway": {"friendly_name": "Driveway"}}}""")
                "/api/driveway/latest.jpg" -> json("{}", code = 401)
                else -> null
            }
        }
        compose.awaitMain { vm.snapshots["driveway"].failed && vm.authState == AuthState.READY }
        compose.runOnIdle { assertEquals("jwt1", vm.session?.token) }
    }

    @Test
    fun aForbiddenPictureKeepsTheSession() {
        val vm = compose.showApp(serverRule.server, temp.root, scope) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/config" -> json("""{"cameras": {"driveway": {"friendly_name": "Driveway"}}}""")
                "/api/driveway/latest.jpg" -> json("{}", code = 403)
                else -> null
            }
        }
        compose.awaitMain { vm.snapshots["driveway"].failed }
        compose.runOnIdle { assertNotNull(vm.session) }
    }

    @Test
    fun staleAgesReadShortly() {
        assertEquals("Last seen 2m ago", stalePictureLabel(150_000).english())
        assertEquals("Last seen 3h ago", stalePictureLabel(3 * 3_600_000L + 5).english())
        assertEquals("Last seen 2d ago", stalePictureLabel(2 * 86_400_000L).english())
    }

    @Test
    fun resetForgetsThePictures() = runTest {
        val snapshots = Snapshots(clock = { now }, decode = { _, _ -> picture })
        snapshots.refresh("yard", 1_000) { PreviewFrame(byteArrayOf(1), offline = false) }
        snapshots.reset()
        assertNull(snapshots["yard"].frame)
    }

    /** A real image, which the app decodes like a camera's. */
    private val png: ByteArray = ByteArrayOutputStream().also {
        Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it)
    }.toByteArray()

    @Test
    fun repeatedHttp200OfflinePreviewsRemainLabeledUntilTheSameBytesArriveOnline() {
        val down = AtomicBoolean(false)
        val vm = compose.showApp(serverRule.server, temp.root, scope, snapshots = Snapshots(clock = { now })) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/config" -> json("""{"cameras": {"driveway": {"friendly_name": "Driveway"}}}""")
                "/api/driveway/latest.jpg" -> MockResponse.Builder().apply {
                    if (down.get()) addHeader("X-Frigate-Offline", "true")
                }.body(Buffer().write(png)).build()
                else -> null
            }
        }
        val offlineTag = compose.onNodeWithText("Camera offline · Last available image", useUnmergedTree = true)
        fun snapshot() = vm.snapshots["driveway"]
        compose.awaitMain { snapshot().frame != null }
        val liveAt = now
        down.set(true)
        repeat(2) {
            now += 5_000
            compose.mainClock.advanceTimeBy(5_100)
            compose.awaitMain { snapshot().checkedAt == now }
            assertFalse(snapshot().failed)
            assertEquals(liveAt, snapshot().takenAt)
            compose.onNode(hasContentDescription("camera offline", substring = true)).assertExists()
            offlineTag.assertIsDisplayed()
        }
        down.set(false)
        for (wait in listOf(10_000L, 5_000L)) {
            now += wait
            compose.mainClock.advanceTimeBy(wait + 100)
            compose.awaitMain { snapshot().takenAt == now }
            compose.onNode(hasContentDescription("Driveway", substring = true)).assertIsDisplayed()
            compose.onNode(hasContentDescription("camera offline", substring = true)).assertDoesNotExist()
            offlineTag.assertDoesNotExist()
        }
    }

    @Test
    fun aCameraTileSaysWhenItsPictureWasLastSeenWithoutCallingItOffline() {
        val down = AtomicBoolean(false)
        val snapshots = Snapshots(clock = { now })
        val vm = compose.showApp(serverRule.server, temp.root, scope, snapshots = snapshots) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/config" -> json("""{"cameras": {"driveway": {"friendly_name": "Driveway"}}}""")
                "/api/driveway/latest.jpg" ->
                    if (down.get()) json("{}", code = 503) else MockResponse.Builder().body(Buffer().write(png)).build()
                else -> null
            }
        }
        compose.awaitMain { vm.snapshots["driveway"].frame != null }
        fun description() = compose.onNode(hasContentDescription("Driveway", substring = true)).fetchSemanticsNode()
            .config[SemanticsProperties.ContentDescription].single()
        assertTrue(description(), "last seen" !in description())

        down.set(true)
        now += 90_000
        compose.mainClock.advanceTimeBy(5_000)
        // The tile's own description replaces its children's, so the tag on the picture is said this way.
        compose.awaitMain { vm.snapshots["driveway"].staleMs != null && "last seen" in description() }
        assertTrue(description(), description().startsWith("Driveway, picture last seen 1m ago"))
        assertFalse(description(), "offline" in description())
    }

    @Test
    fun oversizedSnapshotsAreSubsampledAndBoundedToTheTileSize() = runTest {
        val oversized = ByteArrayOutputStream().also { out ->
            val raw = Bitmap.createBitmap(4_000, 3_000, Bitmap.Config.RGB_565)
            try {
                raw.compress(Bitmap.CompressFormat.JPEG, 60, out)
            } finally {
                raw.recycle()
            }
        }.toByteArray()

        val snapshots = Snapshots(clock = { now })
        snapshots.refresh("yard", 5_000) { PreviewFrame(oversized, offline = false, maxHeight = 360) }

        val frame = requireNotNull(snapshots["yard"].frame)
        assertEquals(480, frame.width)
        assertEquals(360, frame.height)
        assertEquals(Bitmap.Config.RGB_565, frame.asAndroidBitmap().config)

        assertNull(decodeFrame(byteArrayOf(1, 2, 3), maxHeight = 360))
        assertNull(decodeBoundedBitmap(png, maxWidth = 960, maxHeight = 360, requireJpeg = true))
        val nonJpeg = requireNotNull(decodeBoundedBitmap(png, maxWidth = 960, maxHeight = 360, requireJpeg = false))
        assertEquals(4, nonJpeg.width)
        assertEquals(4, nonJpeg.height)
    }
}
