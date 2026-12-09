package com.jtn.frigateviewer.ui

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.WAIT_MS
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.Session
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import mockwebserver3.MockResponse
import mockwebserver3.SocketEffect
import mockwebserver3.junit4.MockWebServerRule
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Focused unit tests for [VodPlayback.isApproachingEnd], [isConfirmedTimelineUnreachable],
 * [VodPlayback.appendUrl], [VodPlayback.recoverFromError], and [rememberSharedOutageControl].
 */
@RunWith(RobolectricTestRunner::class)
class VodAndOutageDecisionsTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val server = MockWebServerRule()

    @get:Rule val temp = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @After
    fun tearDown() = scope.cancel()

    private data class ApproachingEndCase(
        val label: String,
        val prefetchLeadMs: Long = 25_000L,
        val duration: Long = 60_000L,
        val position: Long = 35_000L,
        val speed: Float = 1f,
        val playWhenReady: Boolean = true,
        val hasNext: Boolean = false,
        val hasError: Boolean = false,
        val outagePaused: Boolean = false,
        val expected: Boolean,
    )

    @Test
    fun isApproachingEndBoundariesAndGuards() {
        val cases = listOf(
            ApproachingEndCase(label = "1 ms before 25 s lead", position = 34_999L, expected = false),
            ApproachingEndCase(label = "exactly 25 s before end", position = 35_000L, expected = true),
            ApproachingEndCase(label = "inside 25 s lead", position = 35_001L, expected = true),
            ApproachingEndCase(label = "at exact end", position = 60_000L, expected = true),
            ApproachingEndCase(label = "2x speed doubles lead (1 ms before 50 s)", position = 9_999L, speed = 2f, expected = false),
            ApproachingEndCase(label = "2x speed doubles lead (at 50 s)", position = 10_000L, speed = 2f, expected = true),
            ApproachingEndCase(label = "0.5x speed clamps to 1x (before 25 s)", position = 34_999L, speed = 0.5f, expected = false),
            ApproachingEndCase(label = "0.5x speed clamps to 1x (at 25 s)", position = 35_000L, speed = 0.5f, expected = true),
            ApproachingEndCase(label = "zero lead disabled", prefetchLeadMs = 0L, position = 59_000L, expected = false),
            ApproachingEndCase(label = "negative lead disabled", prefetchLeadMs = -1L, position = 59_000L, expected = false),
            ApproachingEndCase(label = "paused player", position = 55_000L, playWhenReady = false, expected = false),
            ApproachingEndCase(label = "already has next item", position = 55_000L, hasNext = true, expected = false),
            ApproachingEndCase(label = "player has error", position = 55_000L, hasError = true, expected = false),
            ApproachingEndCase(label = "paused for outage", position = 55_000L, outagePaused = true, expected = false),
            ApproachingEndCase(label = "zero duration", duration = 0L, position = 0L, expected = false),
            ApproachingEndCase(label = "unset duration", duration = C.TIME_UNSET, position = 55_000L, expected = false),
        )
        val real = ExoPlayer.Builder(context).build()
        try {
            cases.forEach { c ->
                val fake = object : ExoPlayer by real {
                    override fun getPlayWhenReady() = c.playWhenReady
                    override fun hasNextMediaItem() = c.hasNext
                    override fun getDuration() = c.duration
                    override fun getPlaybackParameters() = PlaybackParameters(c.speed)
                }
                val playback = VodPlayback(fake).apply {
                    if (c.hasError) error = uiText(R.string.status_cant_reach)
                    outagePaused = c.outagePaused
                }
                assertEquals(c.label, c.expected, playback.isApproachingEnd(c.prefetchLeadMs, c.position))
            }
        } finally {
            real.release()
        }
    }

    private data class TimelineUnreachableCase(
        val label: String,
        val failure: Failure?,
        val confirmedTimeout: Boolean = false,
        val timeoutCount: Int = 0,
        val expected: Boolean,
    )

    @Test
    fun isConfirmedTimelineUnreachableTable() {
        val cases = listOf(
            TimelineUnreachableCase("null failure", failure = null, confirmedTimeout = true, timeoutCount = 5, expected = false),
            TimelineUnreachableCase("forbidden", failure = Failure.Forbidden, confirmedTimeout = true, timeoutCount = 5, expected = false),
            TimelineUnreachableCase(
                "http 404",
                failure = Failure.Http(404, "/api/front/recordings"),
                confirmedTimeout = true,
                timeoutCount = 5,
                expected = false,
            ),
            TimelineUnreachableCase(
                "bad response",
                failure = Failure.BadResponse,
                confirmedTimeout = true,
                timeoutCount = 3,
                expected = false,
            ),
            TimelineUnreachableCase("cert rejected", failure = Failure.CertificateRejected, confirmedTimeout = true, expected = false),
            TimelineUnreachableCase("offline immediate", failure = Failure.Offline, expected = true),
            TimelineUnreachableCase("server not found immediate", failure = Failure.ServerNotFound, expected = true),
            TimelineUnreachableCase("http 502 immediate", failure = Failure.Http(502, "/api/front/recordings"), expected = true),
            TimelineUnreachableCase("http 503 immediate", failure = Failure.Http(503, "/api/front/recordings"), expected = true),
            TimelineUnreachableCase("http 504 immediate", failure = Failure.Http(504, "/api/front/recordings"), expected = true),
            TimelineUnreachableCase("timeout unconfirmed count 0", failure = Failure.Timeout, timeoutCount = 0, expected = false),
            TimelineUnreachableCase("single slow timeout stays quiet", failure = Failure.Timeout, timeoutCount = 1, expected = false),
            TimelineUnreachableCase(
                "two timeouts confirm outage",
                failure = Failure.Timeout,
                timeoutCount = OUTAGE_CONFIRM_TIMEOUTS,
                expected = true,
            ),
            TimelineUnreachableCase("three timeouts confirm outage", failure = Failure.Timeout, timeoutCount = 3, expected = true),
            TimelineUnreachableCase("confirmed timeout count 0", failure = Failure.Timeout, confirmedTimeout = true, expected = true),
            TimelineUnreachableCase(
                "confirmed timeout count 1",
                failure = Failure.Timeout,
                confirmedTimeout = true,
                timeoutCount = 1,
                expected = true,
            ),
        )
        cases.forEach { c ->
            assertEquals(c.label, c.expected, isConfirmedTimelineUnreachable(c.failure, c.confirmedTimeout, c.timeoutCount))
        }
    }

    @Test
    fun appendUrlDelegatesToAppendSourceAndAppendsClippedPlaylistItem() {
        val real = ExoPlayer.Builder(context).build()
        try {
            val recorded = mutableListOf<Pair<String, Long>>()
            val wired = VodPlayback(real, appendSource = { url, start -> recorded += url to start })
            wired.appendUrl("https://frigate.example/vod/a/index.m3u8")
            wired.appendUrl("https://frigate.example/vod/b/index.m3u8", clipStartMs = 4_200L)
            assertEquals(
                listOf(
                    "https://frigate.example/vod/a/index.m3u8" to 0L,
                    "https://frigate.example/vod/b/index.m3u8" to 4_200L,
                ),
                recorded,
            )
            // Safe no-op when no appendSource callback is wired.
            VodPlayback(real).appendUrl("https://frigate.example/vod/c/index.m3u8", clipStartMs = 1_000L)
        } finally {
            real.release()
        }

        // Wired through rememberVodPlayback: appends a second clipped media source to the player's playlist.
        server.server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest) =
                MockResponse.Builder().onResponseStart(SocketEffect.Stall).build()
        }
        val session = Session(ServerSettings(baseUrl = server.server.url("/").toString()), onTokenRenewed = {})
        val firstUrl = server.server.url("/vod/first/index.m3u8").toString()
        val secondUrl = server.server.url("/vod/second/index.m3u8").toString()
        var playback: VodPlayback? = null
        val players = mutableListOf<ExoPlayer>()
        compose.setContent {
            CompositionLocalProvider(LocalPlayerFactory provides { it.build().also(players::add) }) {
                playback = rememberVodPlayback(session, firstUrl, timelineCamera = "driveway")
            }
        }
        compose.waitForIdle()
        compose.runOnIdle {
            assertEquals(1, players.single().mediaItemCount)
            requireNotNull(playback).appendUrl(secondUrl, clipStartMs = 5_000L)
        }
        compose.runOnIdle {
            val player = players.single()
            assertEquals(2, player.mediaItemCount)
            assertTrue(player.hasNextMediaItem())
            val appended = player.getMediaItemAt(1)
            assertEquals(secondUrl, appended.localConfiguration?.uri.toString())
            assertEquals(5_000L, appended.clippingConfiguration.startPositionMs)
        }
    }

    @Test
    fun recoverFromErrorPreservesPausedStateUnlikeRetry() {
        val real = ExoPlayer.Builder(context).build()
        try {
            val seeks = mutableListOf<Long>()
            var prepares = 0
            var plays = 0
            val spy = object : ExoPlayer by real {
                override fun seekTo(positionMs: Long) {
                    seeks += positionMs
                }

                override fun prepare() {
                    prepares++
                }

                override fun play() {
                    plays++
                }
            }
            val playback = VodPlayback(spy)
            val failure = PlaybackException("network lost", null, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
            playback.recordPosition(12_345L)
            playback.captureRecoveryPosition()
            playback.error = uiText(R.string.status_cant_reach)
            playback.playerError = failure
            playback.outagePaused = true
            playback.errorDuringOutage = true

            playback.recoverFromError()
            assertNull(playback.error)
            assertNull(playback.playerError)
            assertFalse(playback.outagePaused)
            assertFalse(playback.errorDuringOutage)
            assertEquals(listOf(12_345L), seeks)
            assertEquals(1, prepares)
            assertEquals("recoverFromError must not force play() when paused", 0, plays)

            // Without a recorded resume position, recoverFromError prepares without seeking.
            playback.resetPositions()
            playback.error = uiText(R.string.status_cant_reach)
            playback.recoverFromError()
            assertEquals(listOf(12_345L), seeks)
            assertEquals(2, prepares)
            assertEquals(0, plays)

            // Contrast with retry(): seeks, prepares, and calls play().
            playback.recordPosition(9_000L)
            playback.captureRecoveryPosition()
            playback.error = uiText(R.string.status_cant_reach)
            playback.playerError = failure
            playback.outagePaused = true
            playback.errorDuringOutage = true
            playback.retry()
            assertNull(playback.error)
            assertNull(playback.playerError)
            assertFalse(playback.outagePaused)
            assertFalse(playback.errorDuringOutage)
            assertEquals(listOf(12_345L, 9_000L), seeks)
            assertEquals(3, prepares)
            assertEquals(1, plays)
        } finally {
            real.release()
        }
    }

    private class OutageRetryHarness {
        val down = AtomicBoolean(false)
        val configCalls = AtomicInteger()
        val holdRetry = AtomicReference<CountDownLatch?>(null)
        val retryEntered = AtomicReference<CountDownLatch?>(null)
        val controlRef = AtomicReference<SharedOutageControl?>(null)
        val retryStarts = AtomicInteger()

        fun respond(path: String): MockResponse? = when (path) {
            "/api/fork/app/config" -> {
                configCalls.incrementAndGet()
                retryEntered.get()?.countDown()
                holdRetry.get()?.await(WAIT_MS, TimeUnit.MILLISECONDS)
                if (down.get()) {
                    json("{}", 503)
                } else {
                    json("""{"cameras":{"front":{"friendly_name":"Front"}},"go2rtc":{"streams":{}}}""")
                }
            }
            "/api/review" -> json("[]")
            else -> null
        }
    }

    @Test
    fun rememberSharedOutageControlIgnoresSecondQuickTapWhileRetryIsRunning() {
        val harness = OutageRetryHarness()
        val vm = compose.showApp(
            server.server,
            temp.root,
            scope,
            waitForReviews = false,
            content = { model ->
                FrigateTheme {
                    App(model)
                    model.session?.let { activeSession ->
                        harness.controlRef.set(rememberSharedOutageControl(model, activeSession) { harness.retryStarts.incrementAndGet() })
                    }
                }
            },
        ) { request -> harness.respond(request.url.encodedPath) }
        compose.awaitMain { vm.startup.confirmed != null && harness.controlRef.get() != null }

        // Enter an unreachable camera outage.
        harness.down.set(true)
        compose.runOnIdle { vm.refreshCameras() }
        compose.awaitMain { vm.hasUnreachableCameraLoad && harness.controlRef.get()?.active == true }

        // Block the retry's camera refresh in flight, then tap retry() twice in quick succession.
        val gate = CountDownLatch(1)
        val entered = CountDownLatch(1)
        harness.holdRetry.set(gate)
        harness.retryEntered.set(entered)
        val callsBefore = harness.configCalls.get()
        try {
            compose.runOnIdle {
                val control = requireNotNull(harness.controlRef.get())
                control.retry()
                control.retry()
            }
            compose.awaitMain(what = "first retry started camera refresh") { entered.count == 0L }
            compose.waitForIdle()
            val whileRunning = requireNotNull(harness.controlRef.get())
            assertTrue("Outage notice stays dismissed while retry is running", whileRunning.dismissed)
            assertFalse(whileRunning.active)
            assertEquals("Screen's own onRetryStart still runs while shared retry is in flight", 2, harness.retryStarts.get())
            assertEquals("Second quick tap must not start a duplicate camera read", callsBefore + 1, harness.configCalls.get())
        } finally {
            harness.holdRetry.set(null)
            harness.retryEntered.set(null)
            gate.countDown()
        }

        // Once the first retry finishes (still failing), dismissed clears and a subsequent tap launches a fresh shared retry.
        compose.awaitMain(what = "retry finishes and restores active outage") {
            val c = harness.controlRef.get()
            c != null && !c.dismissed && c.active
        }
        compose.runOnIdle { requireNotNull(harness.controlRef.get()).retry() }
        compose.awaitMain { harness.retryStarts.get() == 3 && harness.configCalls.get() == callsBefore + 2 }
    }
}
