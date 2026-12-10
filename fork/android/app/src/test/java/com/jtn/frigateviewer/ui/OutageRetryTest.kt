package com.jtn.frigateviewer.ui

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import com.jtn.frigateviewer.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Tests [rememberOutageRetry] semantics for plain VOD players versus Timeline players. */
@RunWith(RobolectricTestRunner::class)
class OutageRetryTest {
    @get:Rule val compose = createComposeRule()

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun vodOutageRetryResumesWhenOutageClearsAndReRaisesBeforeNextComposition() {
        val real = ExoPlayer.Builder(context).build()
        try {
            var outageRaw by mutableStateOf(false)
            var stops = 0
            var prepares = 0
            lateinit var playback: VodPlayback
            val spy = object : ExoPlayer by real {
                override fun stop() {
                    stops++
                }

                override fun prepare() {
                    prepares++
                    // Re-raise the outage synchronously during the first resume before any composition
                    // can observe !outageActive / fullyRecovered.
                    if (prepares == 1) {
                        outageRaw = true
                        playback.playbackState = Player.STATE_BUFFERING
                    }
                }
            }
            playback = VodPlayback(spy).apply { playbackState = Player.STATE_BUFFERING }
            compose.setContent {
                val outage = SharedOutageControl(raw = outageRaw, dismissed = false, retry = {})
                rememberOutageRetry(playback, outage)
            }
            compose.waitForIdle()

            // First outage pauses buffering.
            compose.runOnIdle { outageRaw = true }
            compose.waitForIdle()
            assertTrue(playback.outagePaused)
            assertEquals(1, stops)

            // Outage clears -> resumes (prepare #1) -> immediately re-raises outage -> pauses again (stop #2).
            compose.runOnIdle { outageRaw = false }
            compose.waitForIdle()
            assertEquals("First clear must resume VOD playback", 1, prepares)
            assertEquals("Immediate re-raised outage must pause VOD playback again", 2, stops)
            assertTrue(playback.outagePaused)

            // Second clear must still resume VOD playback without getting stuck behind a once-per-outage guard.
            compose.runOnIdle { outageRaw = false }
            compose.waitForIdle()
            assertEquals("Second clear must resume VOD playback", 2, prepares)
            assertFalse(playback.outagePaused)
        } finally {
            real.release()
        }
    }

    @OptIn(UnstableApi::class)
    @Test
    fun vodAndTimelineOutageRetryKeepDistinctRecoverySemantics() {
        val real = ExoPlayer.Builder(context).build()
        try {
            var vodOutageRaw by mutableStateOf(true)
            var vodPrepares = 0
            val vodSpy = object : ExoPlayer by real {
                override fun stop() = Unit
                override fun prepare() {
                    vodPrepares++
                }
            }
            val missingCause = HttpDataSource.InvalidResponseCodeException(
                404,
                null,
                null,
                emptyMap(),
                DataSpec(Uri.parse("http://localhost/vod/cam/index.m3u8")),
                ByteArray(0),
            )
            val vodPlayback = VodPlayback(vodSpy).apply {
                outagePaused = true
                error = uiText(R.string.cam_vod_not_found)
                playerError = PlaybackException("404", missingCause, PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS)
            }
            var vodRetryState: OutageRetry? = null
            var timelineOutageRaw by mutableStateOf(false)
            var timelineRecoverCalls = 0
            var timelinePrepares = 0
            val timelineSpy = object : ExoPlayer by real {
                override fun stop() = Unit
                override fun prepare() {
                    timelinePrepares++
                }
            }
            val timelinePlayback = VodPlayback(timelineSpy).apply { playbackState = Player.STATE_BUFFERING }

            compose.setContent {
                vodRetryState = rememberOutageRetry(vodPlayback, SharedOutageControl(vodOutageRaw, false, {}))
                rememberOutageRetry(
                    playback = timelinePlayback,
                    outage = SharedOutageControl(timelineOutageRaw, false, {}),
                    recoverOncePerOutage = true,
                    onRecover = { timelineRecoverCalls++ },
                )
            }
            compose.waitForIdle()

            // Missing playlist (404) is not unreachable; clearing outage clears outagePaused without clearing error.
            assertTrue(checkNotNull(vodRetryState).missing)
            assertFalse(checkNotNull(vodRetryState).playerUnreachable)
            compose.runOnIdle { vodOutageRaw = false }
            compose.waitForIdle()
            assertFalse(vodPlayback.outagePaused)
            assertNotNull("Non-outage 404 error must remain until user acts", vodPlayback.error)
            assertEquals("Pause-effect clear with non-outage error must not call prepare()", 0, vodPrepares)

            // Timeline recovery guard fires onRecover once when both pause-clear and shared-outage-clear trigger.
            compose.runOnIdle { timelineOutageRaw = true }
            compose.waitForIdle()
            compose.runOnIdle { timelineOutageRaw = false }
            compose.waitForIdle()
            assertEquals("Timeline recovery runs once per outage", 1, timelineRecoverCalls)
            assertEquals(1, timelinePrepares)
            assertFalse(timelinePlayback.outagePaused)
        } finally {
            real.release()
        }
    }
}
