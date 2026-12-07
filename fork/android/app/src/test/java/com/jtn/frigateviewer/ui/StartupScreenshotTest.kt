package com.jtn.frigateviewer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.github.takahirom.roborazzi.captureRoboImage
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.Camera
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.SettingsStore
import com.jtn.frigateviewer.data.StartupGrid
import com.jtn.frigateviewer.data.TunnelSettings
import com.jtn.frigateviewer.data.pictureOwner
import com.jtn.frigateviewer.tunnel.FakeBackend
import com.jtn.frigateviewer.tunnel.FakeRoute
import com.jtn.frigateviewer.tunnel.Reach
import com.jtn.frigateviewer.tunnel.RemoteAccess
import com.jtn.frigateviewer.tunnel.tunnelFile
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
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

    private fun viewModel(store: SettingsStore, remote: RemoteAccess) =
        AppViewModel(SavedStateHandle(), store, remoteAccess = remote).also { vm ->
            storeScope.coroutineContext.job.invokeOnCompletion { vm.viewModelScope.cancel() }
        }

    @After
    fun tearDown() {
        storeScope.cancel()
    }

    @Test
    fun certificateError() = certificateErrorAtScale(1f)

    @Test
    fun certificateErrorLargeText() = certificateErrorAtScale(2f)

    private fun certificateErrorAtScale(fontScale: Float) {
        MockWebServer().use { server ->
            server.startWithUntrustedCertificate()
            compose.showApp(server, temp.root, storeScope, settings = { it.copy(username = "admin", token = "fixture") }, content = { vm ->
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                    FrigateTheme { App(vm) }
                }
            })
            compose.awaitText("Could not verify the server's certificate")
            compose.onNodeWithText("Retry").assertHasClickAction()
            compose.onNodeWithText("Sign out").assertHasClickAction()
            compose.onRoot().captureRoboImage(roborazziOptions = ScreenshotTest.options)
        }
    }

    private fun MockWebServer.startWithUntrustedCertificate() {
        val certificate = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        useHttps(HandshakeCertificates.Builder().heldCertificate(certificate).build().sslSocketFactory())
        start()
    }

    @Test
    fun cameraCertificateErrorKeepsRouteRetryAndVpnConsent() {
        MockWebServer().use { server ->
            server.startWithUntrustedCertificate()
            val store = testSettingsStore(File(temp.root, "vpn.preferences_pb"), storeScope)
            runBlocking {
                store.save(ServerSettings(baseUrl = server.url("/").toString(), username = "admin", token = "fixture"))
                store.saveTunnel(TunnelSettings(tunnelFile(), "home", enabled = true))
            }
            val route = FakeRoute(Reach.NOT_DIRECT)
            val remote = RemoteAccess(storeScope, store, FakeBackend().apply { permitted = false }, route, "test.viewer")
            remote.foreground()
            val vm = viewModel(store, remote)
            compose.setContent { FrigateTheme { App(vm) } }

            val certificateTitle = "Could not verify the server's certificate"
            val rejected = Remote.Failed(Failure.CertificateRejected)
            compose.awaitMain(what = "rejected camera and review certificates") { vm.cameras == rejected && vm.reviews == rejected }
            compose.awaitText(certificateTitle)
            compose.awaitText("Waiting for Android to allow the VPN connection.")
            compose.onNodeWithText("Allow the VPN connection").assertHasClickAction()
            compose.onNodeWithText("Open WiFiman").assertHasClickAction()
            compose.onNodeWithText("Sign out").assertHasClickAction()
            val retries = compose.onAllNodesWithText("Retry")
            retries.assertCountEquals(2)
            route.reach = Reach.DIRECT
            retries[0].performClick()
            compose.awaitMain(what = "route Retry to find the direct connection") { remote.routeReady }
            compose.awaitText(certificateTitle)
            compose.onNodeWithText("Open WiFiman").assertDoesNotExist()
            compose.onNodeWithText("Retry").assertHasClickAction()
        }
    }

    @Test
    fun signInRouteHelp() {
        val store = testSettingsStore(File(temp.root, "login.preferences_pb"), storeScope)
        runBlocking {
            store.save(ServerSettings(baseUrl = "https://frigate.example/", signedOut = true))
            store.tunnelPreferences.setExternalVpn(true)
        }
        val remote = RemoteAccess(storeScope, store, FakeBackend(), FakeRoute(Reach.NOT_DIRECT), "test.viewer")
        remote.foreground()
        val vm = viewModel(store, remote)
        compose.setContent { FrigateTheme { App(vm) } }
        compose.awaitText("Frigate is unreachable.", substring = true)
        compose.onNodeWithText("Retry").assertDoesNotExist()
        val wifiMan = compose.onNodeWithText("Open WiFiman", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val log = compose.onNodeWithText("Connection log", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        org.junit.Assert.assertEquals(log.left, wifiMan.left, 1f)
        val status = compose.onNodeWithText("Frigate is unreachable.", substring = true).fetchSemanticsNode().boundsInRoot
        org.junit.Assert.assertEquals(status.left, wifiMan.left, 1f)
        compose.onRoot().captureRoboImage(roborazziOptions = ScreenshotTest.options)
    }

    @Test
    fun unreachableCameraTile() {
        val client = OkHttpClient.Builder().addInterceptor { throw IOException("offline") }.build()
        val api = FrigateApi(client, "http://camera.invalid/")
        var now = 1_000_000L
        val snapshots = Snapshots(clock = { now })
        runBlocking {
            snapshots.refresh("driveway", 5_000) { PreviewFrame(ScreenshotTest.driveway, offline = false) }
            now += 150_000
            snapshots.refresh("driveway", 5_000) { throw IOException("offline") }
        }
        compose.setContent {
            CompositionLocalProvider(LocalSnapshots provides snapshots) {
                FrigateTheme {
                    Box(Modifier.fillMaxSize().background(Palette.Chrome)) {
                        Column(Modifier.padding(12.dp)) {
                            CameraTile(
                                api,
                                Camera("driveway", "Driveway", 0, true, emptyMap(), 16, 9),
                                CameraSummary.NONE,
                                uiText(R.string.status_cant_reach),
                                now = "Motion",
                                compact = false,
                                trackReviews = true,
                                visible = false,
                                outage = true,
                            ) {}
                        }
                    }
                }
            }
        }
        compose.onNode(hasContentDescription("last seen", substring = true)).assertDoesNotExist()
        compose.onNodeWithText("Last seen", substring = true, useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText("MOTION", useUnmergedTree = true).assertDoesNotExist()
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
        val notice = compose.onNodeWithText("Can't reach Frigate", substring = true).fetchSemanticsNode().boundsInRoot
        val labels = listOfNotNull(text, if (otherVpn) context.getString(R.string.wg_android_settings) else null, "Retry")
        for (action in labels) {
            val bounds = compose.onNodeWithText(action, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            org.junit.Assert.assertEquals(action, notice.left, bounds.left, 1f)
        }
        compose.onRoot().captureRoboImage(roborazziOptions = ScreenshotTest.options)
    }

    private fun awaitConfirmedPreview(vm: AppViewModel, remote: RemoteAccess) {
        try {
            compose.awaitMain(what = "confirmed camera roster and first driveway preview") {
                val preview = vm.snapshots["driveway"]
                org.junit.Assert.assertFalse("The first driveway preview failed before the simulated outage", preview.failed)
                vm.startup.confirmed != null && preview.frame != null
            }
        } catch (error: AssertionError) {
            val preview = vm.snapshots["driveway"]
            val state = "routeSettled=${remote.routeDecision.value.isSettled}, rosterConfirmed=${vm.startup.confirmed != null}, " +
                "previewReceived=${preview.frame != null}, previewFailed=${preview.failed}"
            error.addSuppressed(AssertionError("Camera startup state: $state"))
            throw error
        }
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
                        TunnelSettings(tunnelFile(), "home", enabled = true),
                    )
                }
                if (restored) {
                    val camera = Camera("driveway", "Driveway", 1, true, emptyMap(), 16, 9)
                    store.startup.save(owner, StartupGrid(owner.pictureOwner, System.currentTimeMillis(), listOf(camera)))
                }
            }
            val route = FakeRoute(if (restored) Reach.NOT_DIRECT else Reach.DIRECT)
            val remote = RemoteAccess(storeScope, store, FakeBackend().apply { permitted = false }, route, "test.viewer")
            remote.foreground()
            val vm = viewModel(store, remote)
            compose.setContent { FrigateTheme { App(vm) } }
            if (!restored) {
                awaitConfirmedPreview(vm, remote)
                offline.set(true)
                route.otherVpn = otherVpn == true
                route.reach = Reach.NOT_DIRECT
                compose.runOnIdle { remote.check() }
            }
            compose.awaitText("Can't reach Frigate", substring = true)
            compose.awaitText("Open WiFiman")
            compose.onNode(hasContentDescription("Driveway", substring = true)).assertExists()
            val fullHelp = compose.onNodeWithText("Check your VPN connection.")
            if (otherVpn != null) {
                assertGridConsent(otherVpn)
            } else if (restored) {
                fullHelp.assertExists()
            } else {
                fullHelp.assertExists()
                val notice = compose.onNodeWithText("Can't reach Frigate", substring = true).fetchSemanticsNode().boundsInRoot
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
