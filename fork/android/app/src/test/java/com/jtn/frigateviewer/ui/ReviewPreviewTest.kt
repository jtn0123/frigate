package com.jtn.frigateviewer.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import mockwebserver3.junit4.MockWebServerRule
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ReviewPreviewTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val server = MockWebServerRule()

    @get:Rule val temp = TemporaryFolder()
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @After
    fun done() = scope.cancel()

    @Test
    fun onlyTheOwningRowCanOpenOrReleaseThePreview() {
        val peek = ReviewPeek()
        val first = Any()
        val second = Any()
        peek.open(first, held = true)
        peek.open(second, held = false)
        peek.release(second)
        assertEquals(first, peek.owner)
        peek.release(first)
        peek.open(second, held = false)
        peek.release(second)
        assertEquals(second, peek.owner)
        peek.close(second)
        assertEquals(null, peek.owner)
    }

    @Test
    fun closingCancelsOutstandingAndRacingCallsOnlyForThisPreview() {
        val client = OkHttpClient()
        val calls = PreviewCalls(client)
        val req = Request.Builder().url(server.server.url("/")).build()
        val other = client.newCall(req)
        val active = calls.newCall(req)
        calls.close()
        assertTrue(active.isCanceled())
        assertTrue(calls.newCall(req).isCanceled())
        assertFalse(other.isCanceled())
    }

    private class PreviewPlayer(player: ExoPlayer) : ExoPlayer by player {
        val listeners = mutableSetOf<Player.Listener>()
        override fun prepare() = Unit
        override fun addListener(listener: Player.Listener) {
            listeners += listener
        }
        override fun removeListener(listener: Player.Listener) {
            listeners -= listener
        }
    }

    @Test
    fun aHeldRowPlaysTheMutedPreviewAndReleaseDoesNotOpenOrMarkIt() {
        val players = mutableListOf<PreviewPlayer>()
        val vm = compose.showApp(server.server, temp.root, scope, content = {
            CompositionLocalProvider(
                LocalPlayerFactory provides { builder ->
                    PreviewPlayer(builder.build()).also(players::add)
                },
            ) { App(it) }
        }) { request ->
            when (request.url.encodedPath) {
                "/api/review" -> json(
                    """[{"id":"r","camera":"yard","start_time":${Instant.now().epochSecond},
                    "severity":"alert","thumb_path":"t.webp","data":{"objects":["person"]}}]""",
                )
                else -> null
            }
        }
        compose.runOnIdle { vm.nav.tab = Tab.REVIEW }
        val row = compose.onNode(hasContentDescription("Person alert", substring = true))
        row.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(600)
        compose.onNode(isPopup()).assertExists()
        row.performTouchInput { up() }
        compose.onNode(isPopup()).assertDoesNotExist()
        assertTrue(players.isEmpty())

        row.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(1000)
        compose.awaitMain { players.isNotEmpty() }
        val player = players.single()
        compose.runOnIdle {
            assertTrue(player.playWhenReady)
            assertEquals(0f, player.volume)
            assertTrue(player.currentMediaItem!!.localConfiguration!!.uri.toString().endsWith("/api/review/r/preview?format=mp4"))
        }
        val progress = SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)
        compose.onNode(progress).assertExists()
        compose.runOnIdle { player.listeners.forEach { it.onPlaybackStateChanged(Player.STATE_READY) } }
        compose.onNode(progress).assertDoesNotExist()
        row.performTouchInput { up() }
        compose.awaitMain { player.isReleased }
        row.performSemanticsAction(SemanticsActions.OnLongClick)
        compose.onNode(isPopup()).assertExists()
        compose.mainClock.advanceTimeBy(400)
        compose.awaitMain { players.size == 2 }
        compose.runOnIdle {
            val error = PlaybackException("preview", null, PlaybackException.ERROR_CODE_UNSPECIFIED)
            players.last().listeners.forEach { it.onPlayerError(error) }
        }
        compose.onNodeWithText("Preview unavailable").assertExists()
        compose.onNode(progress).assertDoesNotExist()
        compose.onNodeWithContentDescription("Close").performClick()
        compose.awaitMain { players.size == 2 && players.last().isReleased }
        compose.onNodeWithContentDescription("Preview", useUnmergedTree = true).performClick()
        compose.onNode(isPopup()).assertExists()
        compose.onNodeWithContentDescription("Close").performClick()
        compose.runOnIdle {
            assertTrue(vm.nav.overlays.isEmpty())
            assertFalse(vm.reviewById("r")!!.reviewed)
        }
    }
}
