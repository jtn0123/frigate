package com.jtn.frigateviewer.ui

import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.TunnelSettings
import com.jtn.frigateviewer.tunnel.FakeBackend
import com.jtn.frigateviewer.tunnel.FakeRoute
import com.jtn.frigateviewer.tunnel.Reach
import com.jtn.frigateviewer.tunnel.RemoteAccess
import com.jtn.frigateviewer.tunnel.tunnelFile
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import mockwebserver3.junit4.MockWebServerRule
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Verifies that full-screen overlays keep their newest rows and edge controls clear of
 * non-zero navigation bar, status bar, and display cutout insets.
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
class SystemBarInsetsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @get:Rule val serverRule = MockWebServerRule()

    @get:Rule val temp = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val main = CoroutineScope(Dispatchers.Main + SupervisorJob())

    @After
    fun tearDown() {
        main.cancel()
        scope.cancel()
    }

    @Test
    @Config(qualifiers = "w411dp-h891dp-xxhdpi")
    fun tunnelLogListKeepsNewestEntryClearOfNavigationBar() {
        val store = testSettingsStore(File(temp.root, "tunnel-insets.preferences_pb"), scope)
        runBlocking {
            store.save(ServerSettings(baseUrl = "http://192.168.1.20:5000/"))
            store.saveTunnel(TunnelSettings(tunnelFile(), "home", enabled = true))
        }
        val remote = RemoteAccess(main, store, FakeBackend(), FakeRoute(Reach.NOT_DIRECT), "com.jtn.frigateviewer", handshakeMs = 100)
            .also { it.start() }
        remote.foreground()
        compose.setContent { TunnelLogScreen(remote, "http://192.168.1.20:5000/", onBack = {}) }
        compose.awaitText("Away from home, connected through the tunnel.")

        val navBottomPx = 120
        dispatchInsets(navBottom = navBottomPx)
        compose.runOnIdle { repeat(FULL_LOG_ENTRIES) { remote.log.add("Inset entry $it") } }
        compose.onNodeWithText("Inset entry ${FULL_LOG_ENTRIES - 1}", substring = true).assertIsDisplayed()

        val newest = compose.onNodeWithText("Inset entry ${FULL_LOG_ENTRIES - 1}", substring = true).fetchSemanticsNode()
        val window = compose.onRoot().fetchSemanticsNode().boundsInRoot
        assertTrue(
            "Newest log entry (${newest.boundsInRoot.bottom}) must stay above navigation bar (${window.bottom - navBottomPx})",
            newest.boundsInRoot.bottom <= window.bottom - navBottomPx,
        )
    }

    @Test
    @Config(qualifiers = "w891dp-h411dp-land-xxhdpi")
    fun landscapeLiveControlsClearSystemBarsAndCutouts() {
        // Wide camera fills the landscape viewport horizontally and vertically so edge insets directly constrain controls.
        val wideConfig =
            """{"cameras":{"driveway":{"friendly_name":"Driveway","detect":{"width":2673,"height":1233}}},"go2rtc":{"streams":{}}}"""
        val vm = compose.showApp(serverRule.server, temp.root, scope, content = { Phone(true) { FrigateTheme { App(it) } } }) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/config" -> json(wideConfig)
                "/api/driveway/latest.jpg" -> drivewayResponse()
                else -> null
            }
        }
        compose.runOnIdle { vm.nav.openCamera("driveway") }
        compose.onNodeWithContentDescription("Exit fullscreen").assertIsDisplayed()

        val topInset = 72
        val bottomInset = 96
        val leftInset = 84
        val rightInset = 108
        dispatchInsets(statusTop = topInset, navBottom = bottomInset, navRight = rightInset, cutoutLeft = leftInset)

        val window = compose.onRoot().fetchSemanticsNode().boundsInRoot
        val exitBounds = compose.onNodeWithContentDescription("Exit fullscreen").fetchSemanticsNode().boundsInRoot
        val statusBounds = compose.onNodeWithText("Snapshot · No live stream configured").fetchSemanticsNode().boundsInRoot
        val backBounds = compose.onNodeWithContentDescription("Back").fetchSemanticsNode().boundsInRoot

        assertTrue(
            "Bottom control row (${exitBounds.bottom}) must clear bottom bar (${window.bottom - bottomInset})",
            exitBounds.bottom <= window.bottom - bottomInset,
        )
        assertTrue(
            "Bottom control row (${exitBounds.right}) must clear right bar/cutout (${window.right - rightInset})",
            exitBounds.right <= window.right - rightInset,
        )
        assertTrue(
            "Top status pill (${statusBounds.top}) must clear status bar ($topInset)",
            statusBounds.top >= topInset,
        )
        assertTrue(
            "Top status pill (${statusBounds.right}) must clear right bar/cutout (${window.right - rightInset})",
            statusBounds.right <= window.right - rightInset,
        )
        assertTrue(
            "Top-left Back button (${backBounds.left}) must clear left cutout ($leftInset)",
            backBounds.left >= leftInset,
        )
    }

    @Test
    @Config(qualifiers = "w411dp-h891dp-xxhdpi")
    fun expandedPortraitLiveControlsClearSystemBarsAndCloseButton() {
        // Portrait-aspect camera fills the screen vertically when expanded, testing top and bottom safeDrawing clearance.
        val portraitConfig =
            """{"cameras":{"porch":{"friendly_name":"Porch","detect":{"width":411,"height":891}}},"go2rtc":{"streams":{}}}"""
        val vm = compose.showApp(
            serverRule.server,
            temp.root,
            scope,
            content = { model ->
                CompositionLocalProvider(LocalSnapshots provides model.snapshots) {
                    Phone(false) { FrigateTheme { App(model) } }
                }
            },
        ) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/config" -> json(portraitConfig)
                "/api/porch/latest.jpg" -> drivewayResponse()
                else -> null
            }
        }
        compose.runOnIdle { vm.nav.openCamera("porch") }
        compose.onNodeWithContentDescription("Snapshot of Porch").performClick()
        compose.onNodeWithContentDescription("Close").assertIsDisplayed()

        val topInset = 90
        val bottomInset = 110
        dispatchInsets(statusTop = topInset, navBottom = bottomInset)

        val window = compose.onRoot().fetchSemanticsNode().boundsInRoot
        val fullscreenBounds = compose.onNodeWithContentDescription("Fullscreen").fetchSemanticsNode().boundsInRoot
        val statusBounds = compose.onNodeWithText("Snapshot · No live stream configured").fetchSemanticsNode().boundsInRoot
        val closeBounds = compose.onNodeWithContentDescription("Close").fetchSemanticsNode().boundsInRoot

        assertTrue(
            "Expanded bottom control row (${fullscreenBounds.bottom}) must clear bottom bar (${window.bottom - bottomInset})",
            fullscreenBounds.bottom <= window.bottom - bottomInset,
        )
        assertTrue(
            "Expanded top status pill (${statusBounds.top}) must clear status bar ($topInset)",
            statusBounds.top >= topInset,
        )
        assertTrue(
            "Expanded status pill (${statusBounds.left}) must sit clear of Close button (${closeBounds.right})",
            statusBounds.left >= closeBounds.right,
        )
    }

    @Test
    @Config(qualifiers = "w891dp-h411dp-land-xxhdpi")
    fun pillarboxedLandscapeLiveControlsAreNotDoublePaddedBySystemBars() {
        // Standard 16:9 camera on a 20:9 landscape screen has ~80 dp pillarboxes on each side.
        val standardConfig =
            """{"cameras":{"driveway":{"friendly_name":"Driveway","detect":{"width":1920,"height":1080}}},"go2rtc":{"streams":{}}}"""
        val vm = compose.showApp(serverRule.server, temp.root, scope, content = { Phone(true) { FrigateTheme { App(it) } } }) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/config" -> json(standardConfig)
                "/api/driveway/latest.jpg" -> drivewayResponse()
                else -> null
            }
        }
        compose.runOnIdle { vm.nav.openCamera("driveway") }
        compose.onNodeWithContentDescription("Exit fullscreen").assertIsDisplayed()

        val exitBefore = compose.onNodeWithContentDescription("Exit fullscreen").fetchSemanticsNode().boundsInRoot
        val statusBefore = compose.onNodeWithText("Snapshot · No live stream configured").fetchSemanticsNode().boundsInRoot

        val navRight = 108
        val navBottom = 96
        val statusTop = 72
        dispatchInsets(statusTop = statusTop, navBottom = navBottom, navRight = navRight)

        val window = compose.onRoot().fetchSemanticsNode().boundsInRoot
        val videoBounds = compose.onNodeWithContentDescription("Snapshot of Driveway").fetchSemanticsNode().boundsInRoot
        val exitAfter = compose.onNodeWithContentDescription("Exit fullscreen").fetchSemanticsNode().boundsInRoot
        val statusAfter = compose.onNodeWithText("Snapshot · No live stream configured").fetchSemanticsNode().boundsInRoot

        // 16:9 video is already >36 dp clear of the right bar, so horizontal position must not shift inward at all.
        assertTrue("16:9 video must be pillarboxed clear of right bar", videoBounds.right < window.right - navRight)
        org.junit.Assert.assertEquals(
            "Exit fullscreen must not be pushed inward horizontally when pillarbox already clears right bar",
            exitBefore.right,
            exitAfter.right,
            1f,
        )
        org.junit.Assert.assertEquals(
            "Status pill must not be pushed inward horizontally when pillarbox already clears right bar",
            statusBefore.right,
            statusAfter.right,
            1f,
        )
        // Top and bottom of the 16:9 video touch the screen edges, so vertical insets still apply.
        assertTrue(
            "Exit fullscreen (${exitAfter.bottom}) must clear bottom bar (${window.bottom - navBottom})",
            exitAfter.bottom <= window.bottom - navBottom,
        )
        assertTrue(
            "Status pill (${statusAfter.top}) must clear top bar ($statusTop)",
            statusAfter.top >= statusTop,
        )
    }

    @Test
    @Config(qualifiers = "w411dp-h891dp-xxhdpi")
    fun letterboxedExpandedPortraitControlsAreNotPushedInwardWhenVideoBandClearsBars() {
        // 16:9 camera expanded in portrait leaves large black letterboxes above and below the video.
        val standardConfig =
            """{"cameras":{"driveway":{"friendly_name":"Driveway","detect":{"width":1920,"height":1080}}},"go2rtc":{"streams":{}}}"""
        val vm = compose.showApp(serverRule.server, temp.root, scope, content = { Phone(false) { FrigateTheme { App(it) } } }) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/config" -> json(standardConfig)
                "/api/driveway/latest.jpg" -> drivewayResponse()
                else -> null
            }
        }
        compose.runOnIdle { vm.nav.openCamera("driveway") }
        compose.onNodeWithContentDescription("Snapshot of Driveway").performClick()
        compose.onNodeWithContentDescription("Close").assertIsDisplayed()

        val statusBefore = compose.onNodeWithText("Snapshot · No live stream configured").fetchSemanticsNode().boundsInRoot
        val fullscreenBefore = compose.onNodeWithContentDescription("Fullscreen").fetchSemanticsNode().boundsInRoot

        val statusTop = 90
        val navBottom = 110
        dispatchInsets(statusTop = statusTop, navBottom = navBottom)

        val window = compose.onRoot().fetchSemanticsNode().boundsInRoot
        val statusAfter = compose.onNodeWithText("Snapshot · No live stream configured").fetchSemanticsNode().boundsInRoot
        val fullscreenAfter = compose.onNodeWithContentDescription("Fullscreen").fetchSemanticsNode().boundsInRoot

        assertTrue("Status pill (${statusAfter.top}) must clear status bar ($statusTop)", statusAfter.top >= statusTop)
        assertTrue(
            "Bottom controls (${fullscreenAfter.bottom}) must clear navigation bar (${window.bottom - navBottom})",
            fullscreenAfter.bottom <= window.bottom - navBottom,
        )
        org.junit.Assert.assertEquals(
            "Status pill must not shift downward inside letterboxed video band already clear of status bar",
            statusBefore.top,
            statusAfter.top,
            1f,
        )
        org.junit.Assert.assertEquals(
            "Bottom controls must not shift upward inside letterboxed video band already clear of navigation bar",
            fullscreenBefore.bottom,
            fullscreenAfter.bottom,
            1f,
        )
    }

    private fun dispatchInsets(
        statusTop: Int = 0,
        navBottom: Int = 0,
        navRight: Int = 0,
        cutoutLeft: Int = 0,
    ) {
        val insets = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, statusTop, 0, 0))
            .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, navRight, navBottom))
            .setInsets(WindowInsetsCompat.Type.displayCutout(), Insets.of(cutoutLeft, 0, 0, 0))
            .build()
        compose.runOnIdle {
            dispatchRecursively(compose.activity.window.decorView, insets)
        }
        compose.waitForIdle()
    }

    private fun dispatchRecursively(view: View, insets: WindowInsetsCompat) {
        ViewCompat.dispatchApplyWindowInsets(view, insets)
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                dispatchRecursively(view.getChildAt(index), insets)
            }
        }
    }

    private companion object {
        const val FULL_LOG_ENTRIES = 120
    }
}
