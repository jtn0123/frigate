package com.jtn.frigateviewer.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioManager
import android.net.Uri
import android.os.Looper
import android.provider.MediaStore
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import androidx.annotation.OptIn
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.click
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.dp
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import androidx.test.core.app.ApplicationProvider
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.jtn.frigateviewer.data.AndroidMediaFiles
import com.jtn.frigateviewer.data.AuthException
import com.jtn.frigateviewer.data.FakeMediaStore
import com.jtn.frigateviewer.data.MediaFiles
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.Session
import com.jtn.frigateviewer.nextRequest
import com.jtn.frigateviewer.runMainLooper
import com.jtn.frigateviewer.waitOnMain
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import kotlinx.coroutines.CompletableDeferred
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import mockwebserver3.junit4.MockWebServerRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowToast

/**
 * Video keeps the screen on only while it plays, shares the sound with other
 * apps, carries a recording on from where it was, and ends a session the
 * server no longer accepts.
 */
@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
class PlaybackTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val serverRule = MockWebServerRule()

    /** Every player the screen made, in order. */
    private val players = mutableListOf<ExoPlayer>()

    /** How many times the session was ended. */
    private var lost = 0

    private fun session() = Session(ServerSettings(baseUrl = serverRule.server.url("/").toString()), onTokenRenewed = {})

    /** The server answers everything with [code]. */
    private fun answer(code: Int) {
        serverRule.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = MockResponse.Builder().code(code).build()
        }
    }

    /** The server never answers, so a player stays loading. */
    private fun hang() {
        serverRule.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse.Builder().onResponseStart(SocketEffect.Stall).build()
        }
    }

    @Test
    fun onlyAnUnauthorizedAnswerEndsTheSession() {
        assertTrue(refusesSession(ExoPlaybackException.createForSource(AuthException("401"), 0)))
        assertTrue(refusesSession(httpError(401)))
        assertFalse("A permission, not the login", refusesSession(httpError(403)))
        assertFalse(refusesSession(httpError(500)))
        assertFalse(refusesSession(IOException("down")))
    }

    @Test
    fun anExpiredLoginIsWordedAsOneAndAForbiddenRecordingAsRefused() {
        assertEquals("Session expired, please sign in again", playbackError(httpError(401)).english())
        assertEquals("The server refused this recording.", playbackError(httpError(403)).english())
    }

    @Test
    fun isPlayingFollowsThePlayer() {
        val player = FakePlayer()
        var playing: Boolean? = null
        compose.setContent { playing = rememberIsPlaying(player) }
        compose.runOnIdle { assertEquals(false, playing) }

        compose.runOnIdle { player.playing = true }
        idleMain()
        compose.runOnIdle { assertEquals(true, playing) }

        compose.runOnIdle { player.playing = false }
        idleMain()
        compose.runOnIdle { assertEquals(false, playing) }
    }

    @Test
    fun pinchingAndPanningOnlyTransformTheRecordedPictureAndDoubleTapResetsIt() {
        val player = ExoPlayer.Builder(ApplicationProvider.getApplicationContext()).build()
        val playback = VodPlayback(player)
        lateinit var root: View
        compose.setContent {
            root = LocalView.current
            VodVideo(playback, Modifier.size(360.dp, 203.dp).testTag("recording"))
        }
        val view = compose.runOnIdle {
            root.find<PlayerView>()!!.apply {
                setControllerAnimationEnabled(false)
                controllerShowTimeoutMs = 0
                showController()
                assertTrue(isControllerFullyVisible)
            }
        }
        val video = compose.onNodeWithTag("recording")
        video.performTouchInput {
            val center = Offset(width / 2f, height / 4f)
            val delta = Offset(width / 8f, 0f)
            down(0, center - delta)
            down(1, center + delta)
            updatePointerTo(0, center - delta * 2f)
            updatePointerTo(1, center + delta * 2f)
            move()
            up(1)
            up(0)
        }
        compose.runOnIdle {
            assertTrue("Video zooms", view.videoSurfaceView!!.scaleX > 1f)
            assertEquals("Controls keep their size", 1f, view.scaleX)
        }
        video.performTouchInput { swipe(Offset(width * .4f, height * .25f), Offset(width * .65f, height * .25f)) }
        compose.runOnIdle { assertTrue(view.videoSurfaceView!!.translationX > 0f) }
        video.performTouchInput { doubleClick(Offset(width * .5f, height * .25f)) }
        compose.runOnIdle {
            assertEquals(1f, view.videoSurfaceView!!.scaleX)
            assertEquals(0f, view.videoSurfaceView!!.translationX)
            view.showController()
            assertTrue(view.isControllerFullyVisible)
        }
        // At normal zoom the tap toggles controls on release, before a double-tap timeout could elapse.
        compose.mainClock.autoAdvance = false
        video.performTouchInput { click(Offset(width * .5f, height * .25f)) }
        compose.mainClock.advanceTimeByFrame()
        compose.runOnIdle {
            assertFalse(view.isControllerFullyVisible)
            player.release()
        }
    }

    @Test
    fun anUnmappedFrameKeepsTheCameraAndOffsetWithoutInventingARecordingTime() {
        assertEquals("玄関_南 1250ms.jpg", frameFileName("玄関/南", null, null, 1250))
    }

    @Test
    fun savingAPausedFrameUsesThePositionAtTheTapAndPublishesToPictures() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = org.robolectric.Robolectric.setupContentProvider(
            FakeMediaStore::class.java,
            MediaStore.AUTHORITY,
        )
        val url = serverRule.server.url("/vod/porch/start/100/end/105/index.m3u8").toString()
        val api = session().api
        val player = FakePlayer(url)
        val view = PlayerView(context)
        serverRule.server.enqueue(json("""{"timelines":{"auto":[{"start_time":100,"end_time":105,"duration":5000}]}}"""))
        val frame = byteArrayOf(-1, -40, 1, 2, -1, -39)
        serverRule.server.enqueue(MockResponse.Builder().body(okio.Buffer().write(frame)).build())
        compose.setContent {
            SavePausedFrame(api, view.videoSurfaceView as? TextureView, player, AndroidMediaFiles(context), cameraLabel = "Front door")
        }
        compose.onNodeWithText("Save this frame").performClick()
        compose.awaitMain {
            ShadowToast.getTextOfLatestToast() ==
                "Frame saved to Pictures/Frigate"
        }
        org.junit.Assert.assertArrayEquals(frame, store.file.readBytes())
        assertTrue(serverRule.server.nextRequest().url.encodedPath.endsWith("/coverage"))
        assertEquals("/api/porch/recordings/101.25/snapshot.jpg", serverRule.server.nextRequest().url.encodedPath)
        assertEquals("${clipName("Front door", 101.25)}.jpg", store.values.getAsString(MediaStore.MediaColumns.DISPLAY_NAME))
        assertEquals("Pictures/Frigate", store.values.getAsString(MediaStore.MediaColumns.RELATIVE_PATH))
        compose.runOnIdle { player.playing = true }
        idleMain()
        compose.onNodeWithText("Save this frame").assertDoesNotExist()
    }

    @Test
    fun savePausedFrameCanBeDismissedAndReturnsAfterPlaybackResumes() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val url = serverRule.server.url("/vod/porch/start/100/end/105/index.m3u8").toString()
        val api = session().api
        val player = FakePlayer(url)
        compose.setContent { SavePausedFrame(api, null, player, AndroidMediaFiles(context)) }
        compose.onNodeWithText("Save this frame").assertHeightIsAtLeast(48.dp)
        val dismiss = compose.onNodeWithContentDescription("Hide Save this frame")
        dismiss.assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp).performClick()
        compose.onNodeWithText("Save this frame").assertDoesNotExist()

        compose.runOnIdle { player.playing = true }
        idleMain()
        compose.runOnIdle { player.playing = false }
        idleMain()
        compose.onNodeWithText("Save this frame").assertExists()
    }

    @Test
    fun savePausedFrameReturnsAfterSeekingWhilePaused() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val url = serverRule.server.url("/vod/porch/start/100/end/105/index.m3u8").toString()
        val api = session().api
        val player = FakePlayer(url)
        compose.setContent { SavePausedFrame(api, null, player, AndroidMediaFiles(context)) }
        compose.onNodeWithContentDescription("Hide Save this frame").performClick()
        compose.onNodeWithText("Save this frame").assertDoesNotExist()

        // Fast seek inside the buffer keeps STATE_READY and playWhenReady == false.
        compose.runOnIdle { player.seekTo(2_500L) }
        idleMain()
        compose.onNodeWithText("Save this frame").assertExists()
    }

    @Test
    fun failedServerFrameSavesTheFullSizeTextureAndShowsProgressUntilPublished() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val url = serverRule.server.url("/vod/porch/start/100/end/105/index.m3u8").toString()
        serverRule.server.enqueue(json("{}", code = 503))
        val texture = object : TextureView(context) {
            override fun getBitmap(width: Int, height: Int): Bitmap {
                assertEquals(320, width)
                assertEquals(180, height)
                return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            }
        }
        val release = CompletableDeferred<Unit>()
        val bytes = ByteArrayOutputStream()
        val media = object : MediaFiles by AndroidMediaFiles(context) {
            override suspend fun savePicture(name: String, write: suspend (OutputStream) -> Unit): String {
                assertEquals("${clipName("porch", 100.0)} +1250ms.jpg", name)
                release.await()
                write(bytes)
                return "content://pictures/frame"
            }
        }
        val player = FakePlayer(url)
        val api = session().api
        compose.setContent { SavePausedFrame(api, texture, player, media) }
        compose.onNodeWithText("Save this frame").performClick()
        compose.onNodeWithText("Saving frame…").assertIsNotEnabled()
        release.complete(Unit)
        compose.awaitMain {
            ShadowToast.getTextOfLatestToast() ==
                "Frame saved to Pictures/Frigate"
        }
        val jpeg = bytes.toByteArray()
        val saved = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
        assertEquals(320 to 180, saved.width to saved.height)
    }

    @Test
    fun mediaStoreFailuresShowTheFailureToastAndReenableSave() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        var failure: RuntimeException = SecurityException()
        val media = object : MediaFiles by AndroidMediaFiles(context) {
            override suspend fun savePicture(name: String, write: suspend (OutputStream) -> Unit): String = throw failure
        }
        val player = FakePlayer(serverRule.server.url("/export/clip.mp4").toString())
        val api = session().api
        compose.setContent { SavePausedFrame(api, null, player, media) }
        for (exception in listOf(
            SecurityException(),
            IllegalArgumentException(),
            IllegalStateException(),
            UnsupportedOperationException(),
        )) {
            failure = exception
            val before = ShadowToast.shownToastCount()
            compose.onNodeWithText("Save this frame").performClick()
            compose.awaitMain { ShadowToast.shownToastCount() == before + 1 }
            assertEquals("Could not save this frame", ShadowToast.getTextOfLatestToast())
        }
    }

    @Test
    fun aPausedOrFailedRecordingLetsTheScreenTimeOut() {
        val player = ExoPlayer.Builder(ApplicationProvider.getApplicationContext()).build()
        val playback = VodPlayback(player)
        lateinit var root: View
        compose.setContent {
            root = LocalView.current
            VodVideo(playback)
        }
        val view = compose.runOnIdle { root.find<PlayerView>()!! }
        compose.runOnIdle { assertFalse("Not playing", view.keepScreenOn) }
        compose.runOnIdle { playback.error = UiText.Plain("down") }
        compose.runOnIdle { assertFalse("Failed", view.keepScreenOn) }
        compose.runOnIdle { player.release() }
    }

    @Test
    fun liveVideoThatIsNotPlayingYetLetsTheScreenTimeOut() {
        hang()
        lateinit var root: View
        compose.setContent {
            root = LocalView.current
            Live(session(), muted = true)
        }
        compose.runOnIdle { assertFalse(root.find<TextureView>()!!.keepScreenOn) }
    }

    @Test
    fun aRecordingCarriesOnFromWhereItWasWhenItsPlayerIsMadeAgain() {
        hang()
        val session = session()
        val url = serverRule.server.url("/vod/clip/index.m3u8").toString()
        val restoration = StateRestorationTester(compose)
        var playback: VodPlayback? = null
        restoration.setContent {
            CompositionLocalProvider(LocalPlayerFactory provides { it.build().also(players::add) }) {
                playback = rememberVodPlayback(session, url)
            }
        }
        val first = compose.runOnIdle {
            playback!!.player.also {
                it.seekTo(42_000)
                it.pause()
            }
        }

        // As after a dark mode change, or coming back from another screen.
        restoration.emulateSavedInstanceStateRestore()

        compose.runOnIdle {
            val again = playback!!.player
            assertNotSame("A new player", first, again)
            assertEquals(42_000L, again.currentPosition)
            assertFalse(again.playWhenReady)
        }
    }

    @Test
    fun anUnauthorizedRecordingEndsTheSession() {
        answer(401)
        val playback = showRecording()
        awaitError()
        compose.runOnIdle {
            assertEquals(1, lost)
            assertEquals("Session expired, please sign in again", playback.error?.english())
        }
    }

    @Test
    fun aForbiddenRecordingKeepsTheSession() {
        answer(403)
        val playback = showRecording()
        awaitError()
        compose.runOnIdle {
            assertEquals(0, lost)
            assertEquals("The server refused this recording.", playback.error?.english())
        }
    }

    @Test
    fun unauthorizedLiveVideoEndsTheSession() {
        answer(401)
        compose.setContent { Live(session(), muted = true) }
        awaitError()
        // Here nothing signs out, so the video retries and is refused again.
        compose.runOnIdle { assertTrue("Ended, not just retried", lost > 0) }
    }

    @Test
    fun forbiddenLiveVideoKeepsTheSession() {
        answer(403)
        compose.setContent { Live(session(), muted = true) }
        awaitError()
        compose.runOnIdle { assertEquals(0, lost) }
    }

    @Test
    fun mutedLiveVideoLeavesOtherAppsTheirSoundAndUnmutedTakesIt() {
        hang()
        val muted = mutableStateOf(true)
        compose.setContent { Live(session(), muted = muted.value) }
        compose.runOnIdle {
            val player = players.single()
            player.awaitPlaybackThread()
            assertEquals(C.USAGE_MEDIA, player.audioAttributes.usage)
            assertEquals(C.AUDIO_CONTENT_TYPE_MOVIE, player.audioAttributes.contentType)
            assertNull("A muted tile asks for nothing", audio().lastAudioFocusRequest)
        }

        compose.runOnIdle { muted.value = false }
        compose.runOnIdle {
            players.single().awaitPlaybackThread()
            assertTrue("Sound asks for focus", audio().lastAudioFocusRequest != null)
        }
    }

    @Test
    fun aRecordingAsksForTheSound() {
        hang()
        showRecording()
        compose.runOnIdle {
            players.single().awaitPlaybackThread()
            assertEquals(C.USAGE_MEDIA, players.single().audioAttributes.usage)
            assertTrue(audio().lastAudioFocusRequest != null)
        }
    }

    @Composable
    private fun Live(session: Session, muted: Boolean) {
        CompositionLocalProvider(
            LocalPlayerFactory provides { it.build().also(players::add) },
            LocalSessionLost provides { lost++ },
        ) { LiveVideo(session, "driveway", "driveway", muted = muted) }
    }

    private fun showRecording(): VodPlayback {
        val session = session()
        val url = serverRule.server.url("/vod/clip/index.m3u8").toString()
        var playback: VodPlayback? = null
        compose.setContent {
            CompositionLocalProvider(
                LocalPlayerFactory provides { it.build().also(players::add) },
                LocalSessionLost provides { lost++ },
            ) { playback = rememberVodPlayback(session, url) }
        }
        return compose.runOnIdle { playback!! }
    }

    private fun audio() = shadowOf(
        ApplicationProvider.getApplicationContext<Context>().getSystemService(Context.AUDIO_SERVICE) as AudioManager,
    )

    /** Runs the main looper until the first player has failed. */
    private fun awaitError() {
        waitOnMain("the player to fail", stepMs = MAIN_STEP_MS) { players.firstOrNull()?.playerError != null }
        compose.waitForIdle()
    }

    /**
     * Waits until the player's playback thread has handled everything sent to
     * it so far. Audio focus is requested there, not on the main thread, so a
     * check straight after the effect that changed it could run first.
     */
    private fun ExoPlayer.awaitPlaybackThread() {
        createMessage { _, _ -> }.send().blockUntilDelivered(TIMEOUT_MS)
    }

    private fun idleMain() = runMainLooper(MAIN_STEP_MS)

    private inline fun <reified T : View> View.find(): T? = all().filterIsInstance<T>().firstOrNull()

    private fun View.all(): Sequence<View> = sequence {
        yield(this@all)
        if (this@all is ViewGroup) (0 until childCount).forEach { yieldAll(getChildAt(it).all()) }
    }

    private fun httpError(code: Int) = PlaybackException(
        "bad status",
        HttpDataSource.InvalidResponseCodeException(code, null, null, emptyMap(), DataSpec(Uri.EMPTY), ByteArray(0)),
        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
    )

    /** A player that plays when told, with nothing to load. */
    private class FakePlayer(private val url: String? = null) : SimpleBasePlayer(Looper.getMainLooper()) {
        private var positionMs = 1250L
        var playing = false
            set(value) {
                field = value
                invalidateState()
            }

        override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
            this.positionMs = positionMs
            return Futures.immediateVoidFuture()
        }

        override fun getState(): State = State.Builder()
            .setAvailableCommands(Player.Commands.Builder().addAllCommands().build())
            .setPlaylist(
                listOf(
                    MediaItemData.Builder(
                        "clip",
                    ).setDurationUs(5_000_000L).setMediaItem(url?.let(MediaItem::fromUri) ?: MediaItem.EMPTY).build(),
                ),
            )
            .setContentPositionMs(positionMs)
            .setVideoSize(androidx.media3.common.VideoSize(320, 180))
            .setPlayWhenReady(playing, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackState(if (playing || url != null) Player.STATE_READY else Player.STATE_IDLE)
            .build()
    }

    private companion object {
        const val TIMEOUT_MS = 5_000L

        /** How far the main looper's clock moves each time, so the player's own retries come round. */
        const val MAIN_STEP_MS = 100L
    }
}
