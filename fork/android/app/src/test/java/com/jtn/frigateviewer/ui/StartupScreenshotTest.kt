package com.jtn.frigateviewer.ui

import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.github.takahirom.roborazzi.captureRoboImage
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.Camera
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.SettingsStore
import com.jtn.frigateviewer.data.StartupGrid
import com.jtn.frigateviewer.data.pictureOwner
import com.jtn.frigateviewer.tunnel.FakeBackend
import com.jtn.frigateviewer.tunnel.FakeRoute
import com.jtn.frigateviewer.tunnel.Reach
import com.jtn.frigateviewer.tunnel.RemoteAccess
import com.jtn.frigateviewer.waitOnMain
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.plus
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h891dp-xxhdpi")
class StartupScreenshotTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val temp = TemporaryFolder()

    private val storeScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val routeScope = storeScope + Dispatchers.Main.immediate

    private fun viewModel(store: SettingsStore, remote: RemoteAccess) =
        AppViewModel(SavedStateHandle(), store, remoteAccess = remote).also { vm ->
            storeScope.coroutineContext.job.invokeOnCompletion { vm.viewModelScope.cancel() }
        }

    @After
    fun tearDown() {
        storeScope.cancel()
    }

    @Test
    fun signInRouteHelp() {
        val store = testSettingsStore(File(temp.root, "login.preferences_pb"), storeScope)
        runBlocking {
            store.save(ServerSettings(baseUrl = "https://frigate.example/", signedOut = true))
            store.tunnelPreferences.setExternalVpn(true)
        }
        val remote = RemoteAccess(routeScope, store, FakeBackend(), FakeRoute(Reach.NOT_DIRECT), "test.viewer")
        remote.foreground()
        val vm = viewModel(store, remote)
        compose.setContent { FrigateTheme { App(vm) } }
        compose.awaitText("Frigate is unreachable.", substring = true)
        val retry = compose.onNodeWithText("Retry", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val log = compose.onNodeWithText("Tunnel log", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        org.junit.Assert.assertEquals(log.left, retry.left, 1f)
        val status = compose.onNodeWithText("Frigate is unreachable.", substring = true).fetchSemanticsNode().boundsInRoot
        org.junit.Assert.assertEquals(status.left, retry.left, 1f)
        compose.onRoot().captureRoboImage(roborazziOptions = ScreenshotTest.options)
    }

    @Test
    fun confirmedCameraRouteNotice() = cameraRouteOutage(restored = false)

    @Test
    fun restoredCameraGridKeepsFullRouteHelp() = cameraRouteOutage(restored = true)

    @Test
    fun confirmedCameraGridOffersPermission() = cameraRouteOutage(false, otherVpn = false)

    @Test
    fun confirmedCameraGridOffersVpnTakeover() = cameraRouteOutage(false, otherVpn = true)

    private fun assertGridConsent(otherVpn: Boolean) {
        val label = if (otherVpn) R.string.set_wg_use_app_tunnel else R.string.set_wg_allow_vpn
        val text = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>().getString(label)
        compose.awaitText(text)
        compose.onNodeWithText(text).assertHasClickAction()
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val fullStatus = if (otherVpn) R.string.set_status_other_vpn_in_the_way else R.string.set_status_needs_permission
        compose.onNodeWithText(context.getString(fullStatus)).assertDoesNotExist()
        val notice = compose.onNodeWithText("Camera list update failed", substring = true).fetchSemanticsNode().boundsInRoot
        val labels = listOfNotNull(text, if (otherVpn) context.getString(R.string.wg_android_settings) else null, "Retry")
        for (action in labels) {
            val bounds = compose.onNodeWithText(action, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            org.junit.Assert.assertEquals(action, notice.left, bounds.left, 1f)
        }
        compose.onRoot().captureRoboImage(roborazziOptions = ScreenshotTest.options)
    }

    private fun showCameraGrid(store: SettingsStore, remote: RemoteAccess, restored: Boolean): AppViewModel {
        remote.foreground()
        // The screenshot starts on a known route. Finish its check before starting the camera reads.
        waitOnMain("initial camera route") { remote.routeDecision.value.isSettled }
        val vm = viewModel(store, remote)
        if (!restored) waitOnMain("confirmed driveway camera") { vm.startup.confirmed?.any { it.name == "driveway" } == true }
        compose.setContent { FrigateTheme { App(vm) } }
        return vm
    }

    private fun cameraRouteOutage(restored: Boolean, otherVpn: Boolean? = null) {
        MockWebServer().use { server ->
            val offline = AtomicBoolean(restored)
            server.dispatcher = object : mockwebserver3.Dispatcher() {
                override fun dispatch(request: mockwebserver3.RecordedRequest) = when (request.url.encodedPath) {
                    "/api/fork/app/config" -> if (offline.get()) {
                        json("{}", 503)
                    } else {
                        json("""{"cameras":{"driveway":{"friendly_name":"Driveway"}}}""")
                    }
                    "/api/review" -> json("[]")
                    "/api/driveway/latest.jpg" -> MockResponse.Builder().body(Buffer().write(ScreenshotTest.driveway)).build()
                    "/api/version" -> json("0.17.0")
                    else -> json("{}")
                }
            }
            server.start()
            val store = testSettingsStore(File(temp.root, "teleport.preferences_pb"), storeScope)
            runBlocking {
                val owner = store.save(ServerSettings(baseUrl = server.url("/").toString()))
                if (otherVpn == null) {
                    store.tunnelPreferences.setExternalVpn(true)
                } else {
                    store.saveTunnel(
                        com.jtn.frigateviewer.data.TunnelSettings(com.jtn.frigateviewer.tunnel.tunnelFile(), "home", enabled = true),
                    )
                }
                if (restored) {
                    val camera = Camera("driveway", "Driveway", 1, true, emptyMap(), 16, 9)
                    store.startup.save(owner, StartupGrid(owner.pictureOwner, System.currentTimeMillis(), listOf(camera)))
                }
            }
            val route = FakeRoute(if (restored) Reach.NOT_DIRECT else Reach.DIRECT)
            val remote = RemoteAccess(routeScope, store, FakeBackend().apply { permitted = false }, route, "test.viewer")
            val vm = showCameraGrid(store, remote, restored)
            if (!restored) {
                compose.awaitMain(what = "first driveway preview") { vm.snapshots["driveway"].frame != null }
                offline.set(true)
                route.otherVpn = otherVpn == true
                route.reach = Reach.NOT_DIRECT
                compose.runOnIdle { remote.check() }
            }
            compose.awaitText("Camera list update failed", substring = true)
            compose.awaitText("Open WiFiman")
            compose.onNode(hasContentDescription("Driveway", substring = true)).assertExists()
            val fullHelp = compose.onNodeWithText("Frigate is unreachable.", substring = true)
            if (otherVpn != null) {
                assertGridConsent(otherVpn)
            } else if (restored) {
                fullHelp.assertExists()
            } else {
                fullHelp.assertDoesNotExist()
                val notice = compose.onNodeWithText("Camera list update failed", substring = true).fetchSemanticsNode().boundsInRoot
                val retry = compose.onNodeWithText("Retry", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
                org.junit.Assert.assertEquals(notice.left, retry.left, 1f)
                compose.onRoot().captureRoboImage(roborazziOptions = ScreenshotTest.options)
            }
            // Only the route check sees this change. A plain camera refresh cannot recover it.
            val prior = remote.routeDecision.value.settledGeneration
            route.otherVpn = false
            route.reach = Reach.DIRECT
            offline.set(false)
            compose.onNodeWithText("Retry").performClick()
            compose.awaitMain {
                remote.routeDecision.value.settledGeneration > prior && remote.routeReady &&
                    vm.cameraStatus.cachedAt == null
            }
            compose.onNodeWithText("Open WiFiman").assertDoesNotExist()
        }
    }
}
