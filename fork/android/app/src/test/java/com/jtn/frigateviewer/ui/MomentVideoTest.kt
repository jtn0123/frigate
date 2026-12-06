package com.jtn.frigateviewer.ui

import android.graphics.Bitmap
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import coil3.ImageLoader
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import com.jtn.frigateviewer.data.ReviewItem
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.Session
import com.jtn.frigateviewer.nextRequest
import com.jtn.frigateviewer.waitOnMain
import java.io.ByteArrayOutputStream
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import mockwebserver3.junit4.MockWebServerRule
import okhttp3.OkHttpClient
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class MomentVideoTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val serverRule = MockWebServerRule()
    private val server get() = serverRule.server
    private var player: ExoPlayer? = null
    private val session by lazy { Session(ServerSettings(baseUrl = server.url("/").toString())) }
    private val jpeg by lazy {
        ByteArrayOutputStream().use { out ->
            Bitmap.createBitmap(32, 18, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.JPEG, 95, out)
            out.toByteArray()
        }
    }

    private fun loader(client: OkHttpClient) = ImageLoader.Builder(ApplicationProvider.getApplicationContext())
        .components { add(OkHttpNetworkFetcherFactory(callFactory = { client })) }.diskCache(null).build()

    private fun showVideo(coverage: () -> MockResponse, playlist: () -> MockResponse) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.url.encodedPath.endsWith("/coverage") -> coverage()
                request.url.encodedPath.endsWith(".m3u8") -> playlist()
                request.url.encodedPath.endsWith(".jpg") -> MockResponse.Builder().body(Buffer().write(jpeg)).build()
                else -> MockResponse.Builder().code(404).build()
            }
        }
        val loader = loader(session.client)
        compose.setContent {
            CompositionLocalProvider(LocalPlayerFactory provides { it.build().also { opened -> player = opened } }) {
                MomentVideo(session, "yard", 100, loader)
            }
        }
    }

    private fun available() = json("""{"timelines":{"auto":[{"start_time":100,"end_time":160,"duration":62500}]}}""")

    private fun waitForPlayerError() {
        compose.awaitMain { player != null }
        waitOnMain("Media3's final HTTP error", stepMs = 250) { player?.playerError != null }
    }

    private fun awaitPicture() = compose.awaitMain {
        compose.onAllNodes(hasContentDescription("Recorded picture")).fetchSemanticsNodes().isNotEmpty()
    }

    @Test
    fun footageOpensAtTheEventSecondAndAMissingSegmentKeepsRetry() {
        showVideo(::available) {
            MockResponse.Builder().body("#EXTM3U\n#EXT-X-TARGETDURATION:10\n#EXTINF:10,\nchunk.ts\n#EXT-X-ENDLIST\n").build()
        }
        waitForPlayerError()
        compose.runOnIdle {
            assertEquals("/vod/yard/start/100/end/160/index.m3u8", player!!.currentMediaItem!!.localConfiguration!!.uri.path)
            assertEquals(2500L, player!!.currentPosition)
        }
        compose.awaitText("Retry")
        awaitPicture()
        compose.onNodeWithText("No video at this time").assertDoesNotExist()
    }

    @Test
    fun missingPlaylistShowsStillAndServerErrorOffersAWorkingRetry() {
        val calls = AtomicInteger()
        val response = AtomicInteger(500)
        showVideo(::available) {
            calls.incrementAndGet()
            MockResponse.Builder().code(response.get()).build()
        }
        waitForPlayerError()
        compose.awaitText("The server could not send this recording.")
        awaitPicture()
        val before = calls.get()
        response.set(404)
        compose.onNodeWithText("Retry").performClick()
        waitOnMain("the retried playlist", stepMs = 250) { calls.get() > before && missingPlaylist(player?.playerError) }
        compose.awaitText("No video at this time")
        awaitPicture()
        compose.onNodeWithText("Retry").assertDoesNotExist()
    }

    @Test
    fun coverageFailureCanRetryAndAGapShowsThePictureWithoutOpeningLaterFootage() {
        val fail = AtomicBoolean(true)
        showVideo({
            if (fail.get()) json("{}", 503) else json("""{"timelines":{"auto":[{"start_time":110,"end_time":120,"duration":10000}]}}""")
        }) { error("A gap must not open a player") }
        compose.awaitText("Retry")
        fail.set(false)
        compose.onNodeWithText("Retry").performClick()
        compose.awaitText("No video at this time")
        awaitPicture()
        assertEquals(null, player)
    }

    @Test
    fun failedPictureRetriesTransportAndServerErrorsAndStopsOnForbidden() {
        val requests = AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            if (requests.incrementAndGet() == 1) throw SocketTimeoutException()
            chain.proceed(chain.request())
        }.build()
        server.enqueue(MockResponse.Builder().code(503).build())
        server.enqueue(MockResponse.Builder().code(403).build())
        val loader = loader(client)
        val urls = listOf(server.url("/frame.jpg").toString(), server.url("/thumbnail.jpg").toString())
        compose.setContent { HistoricalPicture(urls, loader) }
        compose.awaitText("Could not load the picture")
        compose.awaitText("Retry")
        compose.onNodeWithText("Retry").performClick()
        compose.awaitMain { requests.get() == 2 }
        compose.awaitText("Retry")
        compose.onNodeWithText("Retry").performClick()
        compose.awaitText("No access to this camera")
        compose.onNodeWithText("Retry").assertDoesNotExist()
        assertEquals(3, requests.get())
        assertEquals("/frame.jpg", server.nextRequest().url.encodedPath)
        assertEquals("/frame.jpg", server.nextRequest().url.encodedPath)
    }

    @Test
    fun aMissingPictureTriesItsThumbnailAndA401EndsTheSession() {
        server.enqueue(MockResponse.Builder().code(404).build())
        server.enqueue(MockResponse.Builder().code(401).build())
        val loader = loader(session.client)
        var lost = 0
        val urls = listOf(server.url("/frame.jpg").toString(), server.url("/thumbnail.jpg").toString())
        compose.setContent {
            CompositionLocalProvider(LocalSessionLost provides { lost++ }) { HistoricalPicture(urls, loader) }
        }
        compose.awaitMain { lost == 1 }
        assertEquals("/frame.jpg", server.nextRequest().url.encodedPath)
        assertEquals("/thumbnail.jpg", server.nextRequest().url.encodedPath)
        compose.onNodeWithText("Picture unavailable").assertDoesNotExist()
    }

    @Test
    fun onlyAnEndedEventOutsideTheRecordingGracePeriodUsesTheDeletedStill() {
        val item = ReviewItem("id", "yard", 100.0, 110.0, severity = "alert", thumbPath = "")
        assertFalse(item.canShowExpiredStill(219999))
        assertTrue(item.canShowExpiredStill(220000))
        assertFalse(item.copy(endTime = null).canShowExpiredStill(500000))
    }
}
