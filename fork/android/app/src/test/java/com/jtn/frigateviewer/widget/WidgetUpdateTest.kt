package com.jtn.frigateviewer.widget

import android.app.Application
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.view.View
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.awaitIo
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.SnapshotTooLargeException
import com.jtn.frigateviewer.data.buildHttpClient
import com.jtn.frigateviewer.installTestContainer
import com.jtn.frigateviewer.ui.json
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import mockwebserver3.junit4.MockWebServerRule
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.GraphicsMode

/** One update for every placed widget: within one time limit, one alert count, the frames side by side. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WidgetUpdateTest {
    @get:Rule val serverRule = MockWebServerRule()

    @get:Rule val folder = TemporaryFolder()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(Dispatchers.IO + Job())
    private val paths: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val cameras = listOf(WidgetChoice("front", "Front"), WidgetChoice("yard", "Yard"), WidgetChoice("side", "Side"))

    @After
    fun tearDown() {
        scope.cancel()
    }

    /** Optionally keep frames waiting until every camera request has arrived. */
    private fun serve(frames: CountDownLatch? = null) {
        serverRule.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                paths += request.url.encodedPath + "?" + request.url.encodedQuery
                return when {
                    request.url.encodedPath.endsWith("/latest.jpg") -> {
                        frames?.countDown()
                        check(frames == null || frames.await(2_500, TimeUnit.MILLISECONDS))
                        MockResponse.Builder().body(Buffer().write(jpegBytes())).build()
                    }
                    request.url.encodedPath == "/api/review" ->
                        json(ALERT)
                    else -> json("{}")
                }
            }
        }
    }

    private fun api() = FrigateApi(buildHttpClient(null, null), serverRule.server.url("/").toString())

    @Test
    fun onlyCertificateFailuresShowACertificateWarningOnTheWidget() = runTest {
        for ((exception, reason) in listOf(
            SSLException("Read error: Connection reset by peer") to Failure.Offline,
            SSLException("TLS stream closed", java.io.EOFException()) to Failure.Offline,
            SSLPeerUnverifiedException("hostname") to Failure.CertificateRejected,
        )) {
            val client = buildHttpClient(null, null).newBuilder().addInterceptor { throw exception }.build()
            val api = FrigateApi(client, serverRule.server.url("/").toString())
            val frame = api.loadFrame("front") as WidgetContent.Failed
            assertEquals(reason, frame.reason)
            assertEquals(reason == Failure.Offline, frame.transient)
        }
    }

    @Test
    fun theAlertCountIsFetchedOnceForAllWidgetsAndOnlyAsFarAsTheBadgeGoes() {
        serve()
        val contents = runBlocking { api().widgetContents(cameras, ServerSettings()) }

        assertEquals(listOf(1, 1, 1), contents.map { (it as WidgetContent.Ready).toReview })
        val reviews = paths.filter { it.startsWith("/api/review?") }
        assertEquals(1, reviews.size)
        assertTrue(reviews.single(), "limit=100" in reviews.single() && "reviewed=0" in reviews.single())
        assertEquals(3, paths.count { "latest.jpg" in it })
    }

    @Test
    fun theFramesAreFetchedSideBySide() {
        serve(frames = CountDownLatch(cameras.size))
        val contents = runBlocking { api().widgetContents(cameras, ServerSettings(), timeoutMs = 2_500) }

        assertTrue(contents.toString(), contents.all { it is WidgetContent.Ready })
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun theWholeUpdateIsBoundedNotEachWidget() = runTest {
        // Nothing is ever answered: the three frames and the alert count all wait on the one limit.
        repeat(cameras.size + 1) { serverRule.server.enqueue(MockResponse.Builder().onResponseStart(SocketEffect.Stall).build()) }
        val update = async { api().widgetContents(cameras, ServerSettings(), timeoutMs = 400) }
        testScheduler.runCurrent()
        repeat(cameras.size + 1) { assertNotNull("Request reached the server", serverRule.server.takeRequest(3, TimeUnit.SECONDS)) }
        testScheduler.advanceTimeBy(399)
        assertFalse(update.isCompleted)

        assertEquals(List(3) { WidgetContent.Failed(Failure.Timeout) }, update.await())
        assertEquals(400L, testScheduler.currentTime)
    }

    @Test
    fun theCameraTilesAlsoReceiveAnIoFailureForAnOversizedBody() {
        val body = Buffer().write(ByteArray(8 * 1024 * 1024 + 1))
        serverRule.server.enqueue(MockResponse.Builder().chunkedBody(body, 16 * 1024).build())
        val error = assertThrows(IOException::class.java) { runBlocking { api().latestFrame("front", 180) } }
        assertTrue(error is SnapshotTooLargeException)
    }

    @Test
    fun truncatedJpegIsAnIoFailureEvenWithACorrectContentLength() {
        val jpeg = jpegBytes()
        serverRule.server.enqueue(MockResponse.Builder().body(Buffer().write(jpeg, 0, jpeg.size - 2)).build())
        assertThrows(java.io.EOFException::class.java) { runBlocking { api().latestFrame("front", 180) } }
    }

    @Test
    fun countErrorsAndMalformedJsonOnlyHideTheBadge() {
        for (response in listOf(json("{}", 500), json("{broken"))) {
            val bytes = jpegBytes()
            serverRule.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) =
                    if (request.url.encodedPath == "/api/review") response else MockResponse.Builder().body(Buffer().write(bytes)).build()
            }
            val result = runBlocking { api().widgetContents(cameras.take(1), ServerSettings()).single() }
            assertTrue(result is WidgetContent.Ready && result.toReview == null)
        }
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun aSlowSiblingAndSlowBadgeDoNotDelayOrDiscardTheCompletedFrame() = runTest {
        val bytes = jpegBytes()
        serverRule.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = when (request.url.encodedPath) {
                "/api/front/latest.jpg" -> MockResponse.Builder().body(Buffer().write(bytes)).build()
                else -> json("[]").newBuilder().onResponseStart(SocketEffect.Stall).build()
            }
        }
        val publications = mutableListOf<Pair<String, WidgetContent>>()
        val update = async {
            api().widgetContents(cameras.take(2), ServerSettings(), timeoutMs = 1500) { camera, frame -> publications += camera to frame }
        }
        // Virtual time stands still while the front frame arrives; then the limit ends the rest.
        testScheduler.awaitIo("the front frame") { publications.isNotEmpty() }
        update.await()

        assertEquals(listOf("front", "yard"), publications.map { it.first })
        assertTrue(publications.first().second is WidgetContent.Ready)
        assertEquals(WidgetContent.Failed(Failure.Timeout), publications.last().second)
    }

    @Test
    fun withNoCameraChosenNothingIsAsked() {
        serve()
        assertTrue(runBlocking { api().widgetContents(emptyList(), ServerSettings()) }.isEmpty())
        assertTrue(paths.isEmpty())
    }

    private fun placeWidgets(vararg ids: Int) {
        val info = AppWidgetProviderInfo().apply { provider = ComponentName(context, CameraWidget::class.java) }
        ids.forEach { shadowOf(AppWidgetManager.getInstance(context)).addBoundWidget(it, info) }
    }

    @Test
    fun anUpdateLoadsEveryChosenWidgetTogether() {
        serve()
        val container = installTestContainer(folder.root, scope)
        runBlocking { container.settingsStore.save(ServerSettings(baseUrl = serverRule.server.url("/").toString())) }
        placeWidgets(1, 2, 3)
        val choices = WidgetChoices(context)
        choices[1] = cameras[0]
        choices[2] = cameras[1]

        runBlocking {
            WidgetUpdates(context).run {
                local(intArrayOf(1, 2, 3))
                refresh(intArrayOf(1, 2, 3))
            }
        }

        assertEquals(1, paths.count { it.startsWith("/api/review?") })
        assertEquals(2, paths.count { "latest.jpg" in it })
        assertEquals(
            "Choose a camera",
            shadowOf(AppWidgetManager.getInstance(context)).getViewFor(3).findViewById<TextView>(R.id.widget_message).text,
        )
        assertTrue("A fresh picture puts the next update off", choices.updatedWithin(1, CameraWidget.FRESH_MS))
        assertFalse("Nothing chosen, nothing fresh", choices.updatedWithin(3, CameraWidget.FRESH_MS))
    }

    @Test
    fun onlyWidgetsNotUpdatedAMomentAgoAreAskedAgain() {
        placeWidgets(7, 8)
        val choices = WidgetChoices(context)
        val now = 1_000_000L
        choices.markUpdated(7, now - 1_000)
        choices.markUpdated(8, now - CameraWidget.FRESH_MS)
        val app = shadowOf(context as Application)
        app.clearBroadcastIntents()

        CameraWidget.requestUpdate(context, ifStale = true, now = now)
        assertEquals(listOf(8), app.broadcastIntents.single().getIntArrayExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS)?.toList())

        // A time ahead of now, as after the clock was set back, is not fresh.
        assertFalse(choices.updatedWithin(7, CameraWidget.FRESH_MS, now = now - 5_000))
        app.clearBroadcastIntents()
        choices.markUpdated(8, now)
        CameraWidget.requestUpdate(context, ifStale = true, now = now)
        assertTrue("All fresh, nothing sent", app.broadcastIntents.isEmpty())

        // Asked without ifStale, as after a widget is set up, every widget updates.
        CameraWidget.requestUpdate(context, now = now)
        assertEquals(listOf(7, 8), app.broadcastIntents.single().getIntArrayExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS)?.toList())
    }

    @Test
    fun signedOutTheWidgetsAskNothingOfTheServer() {
        serve()
        installTestContainer(folder.root, scope)
        placeWidgets(4)
        WidgetChoices(context)[4] = cameras[0]

        runBlocking {
            WidgetUpdates(context).run {
                local(intArrayOf(4))
                refresh(intArrayOf(4))
            }
        }

        assertTrue(paths.isEmpty())
        assertEquals(
            "Sign in to Frigate",
            shadowOf(AppWidgetManager.getInstance(context)).getViewFor(4).findViewById<TextView>(R.id.widget_message).text,
        )
        assertFalse("A sign-in prompt is asked again next time", WidgetChoices(context).updatedWithin(4, CameraWidget.FRESH_MS))
    }

    @Test
    fun aWidgetThatCannotBeShownSaysSoAndTheOthersStillUpdate() {
        placeWidgets(5, 6)
        val manager = AppWidgetManager.getInstance(context)
        var shown = false

        CameraWidget.guarded(context, manager, 5) { error("Too large for the launcher") }
        CameraWidget.guarded(context, manager, 6) { shown = true }

        val message = shadowOf(manager).getViewFor(5).findViewById<TextView>(R.id.widget_message)
        assertEquals(context.getString(R.string.widget_failed), message.text)
        assertEquals(View.VISIBLE, message.visibility)
        assertTrue(shown)
    }

    @Test
    fun aVeryWideFrameIsNarrowedToFitTheLaunchersParcel() {
        fun jpeg(width: Int, height: Int) = ByteArrayOutputStream().also {
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.JPEG, 80, it)
        }.toByteArray()

        val wide = decodeFrame(jpeg(2_400, 360))!!
        assertEquals(MAX_FRAME_WIDTH, wide.width)
        assertEquals(144, wide.height)
        assertEquals(Bitmap.Config.RGB_565, wide.config)
        assertTrue("Inside the 1 MB parcel", wide.byteCount < 1_000_000)

        val usual = decodeFrame(jpeg(640, 360))!!
        assertEquals(640, usual.width)
        assertEquals(360, usual.height)
    }

    private companion object {
        const val ALERT = """[{"id": "a", "camera": "front", "start_time": 1, "severity": "alert", """ +
            """"has_been_reviewed": false, "thumb_path": "t.webp"}]"""
    }
}
