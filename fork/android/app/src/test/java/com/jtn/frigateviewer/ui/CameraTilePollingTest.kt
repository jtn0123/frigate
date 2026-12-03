package com.jtn.frigateviewer.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.performScrollToIndex
import com.jtn.frigateviewer.data.Camera
import com.jtn.frigateviewer.data.FrigateApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import mockwebserver3.junit4.MockWebServerRule
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

/** Camera tiles poll their pictures only while they are on screen. */
// Real bitmaps, so the test's decoder can make a picture.
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
class CameraTilePollingTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val serverRule = MockWebServerRule()

    @get:Rule val temp = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @Volatile private var now = 1_000L
    private val picture = ImageBitmap(1, 1)
    private val snapshots = Snapshots(clock = { now }, decode = { _, _ -> picture })

    @After
    fun tearDown() = scope.cancel()

    @Test
    fun scrollingTransfersPollingToVisibleCameras() {
        val names = ('a'..'z').map { "camera_$it" }
        val cameras = names.joinToString { """"$it":{}""" }
        compose.showApp(serverRule.server, temp.root, scope, snapshots = snapshots) { request ->
            if (request.url.encodedPath == "/api/fork/app/config") json("""{"cameras":{$cameras}}""") else null
        }
        val first = names.first()
        val last = names.last()
        compose.awaitMain { snapshots[first].checkedAt == now }
        val polled = names.filter { snapshots[it].checkedAt != 0L }
        assertTrue("Only the first screen of $polled", last !in polled && polled.size < names.size)

        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(names.lastIndex)
        compose.awaitMain { snapshots[last].checkedAt == now }
        now = 2_000L
        compose.mainClock.advanceTimeBy(SnapshotIntervals.DIRECT.tile)
        compose.awaitMain { snapshots[last].checkedAt == now }
        assertEquals("The old tile stopped polling", 1_000L, snapshots[first].checkedAt)
    }

    @Test
    fun aTileOffScreenKeepsItsPictureButStopsPolling() {
        // Every picture request gets a body; the test's decoder turns it into a picture.
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("picture".toResponseBody()).build()
        }.build()
        val api = FrigateApi(client, "http://frigate.invalid/")
        var secondVisible by mutableStateOf(false)
        compose.setContent {
            CompositionLocalProvider(LocalSnapshots provides snapshots) {
                Column {
                    for ((name, visible) in listOf("front" to true, "back" to secondVisible)) {
                        CameraTile(
                            api,
                            Camera(name, name, 0, true, emptyMap(), 16, 9),
                            CameraSummary.NONE,
                            null,
                            now = null,
                            compact = true,
                            trackReviews = false,
                            visible = visible,
                        ) {}
                    }
                }
            }
        }
        compose.awaitMain { snapshots["front"].checkedAt == now }
        assertEquals("Composed but off screen, it is not fetched", 0L, snapshots["back"].checkedAt)

        compose.runOnIdle { secondVisible = true }
        compose.awaitMain { snapshots["back"].checkedAt == now }
        assertTrue(snapshots["back"].frame != null)

        compose.runOnIdle { secondVisible = false }
        now = 2_000L
        compose.mainClock.advanceTimeBy(SnapshotIntervals.DIRECT.tile)
        compose.awaitMain { snapshots["front"].checkedAt == now }
        assertEquals("Off screen again, it stopped polling", 1_000L, snapshots["back"].checkedAt)
        assertTrue("and kept its picture", snapshots["back"].frame != null)
    }
}
