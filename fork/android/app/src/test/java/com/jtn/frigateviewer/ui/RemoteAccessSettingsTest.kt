package com.jtn.frigateviewer.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import com.jtn.frigateviewer.awaitValue
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.TunnelSettings
import com.jtn.frigateviewer.tunnel.DirectRoute
import com.jtn.frigateviewer.tunnel.FakeBackend
import com.jtn.frigateviewer.tunnel.FakeRoute
import com.jtn.frigateviewer.tunnel.Probe
import com.jtn.frigateviewer.tunnel.Reach
import com.jtn.frigateviewer.tunnel.RemoteAccess
import com.jtn.frigateviewer.tunnel.TunnelStatus
import com.jtn.frigateviewer.tunnel.startTunnel
import com.jtn.frigateviewer.tunnel.tunnelFile
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.SocketEffect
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowVpnService

/** The Remote access rows in Settings, over a fake tunnel. */
@RunWith(RobolectricTestRunner::class)
class RemoteAccessSettingsTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val temp = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    /** The tunnel's state changes on the main thread, as in the app, so the screen follows it. */
    private val main = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val store by lazy { testSettingsStore(File(temp.root, "server.preferences_pb"), scope) }

    @After
    fun tearDown() {
        main.cancel()
        scope.cancel()
    }

    private val backend = FakeBackend()

    private fun show(
        tunnel: TunnelSettings?,
        reach: Reach = Reach.NOT_DIRECT,
        answers: Boolean = true,
        otherVpn: Boolean = false,
    ): RemoteAccess {
        runBlocking {
            store.save(ServerSettings(baseUrl = "http://192.168.1.20:5000/"))
            store.saveTunnel(tunnel)
        }
        val remote = RemoteAccess(
            main,
            store,
            backend.also {
                it.answers = answers
            },
            FakeRoute(reach, otherVpn),
            "com.jtn.frigateviewer",
            handshakeMs = 100,
        ).also { it.start() }
        remote.foreground()
        compose.setContent { Column { RemoteAccessSettings(remote, onShowLog = {}) } }
        return remote
    }

    @Test
    fun cameraHelpOffersRetryAndWiFimanWhilePermissionIsBlockingTheLoad() {
        runBlocking {
            store.save(ServerSettings(baseUrl = "http://192.0.2.1/", signedOut = true))
            store.saveTunnel(TunnelSettings(tunnelFile(), "home", enabled = true))
        }
        backend.permitted = false
        val remote = RemoteAccess(main, store, backend, FakeRoute(Reach.NOT_DIRECT), "test.app")
        val vm = AppViewModel(androidx.lifecycle.SavedStateHandle(), store, remoteAccess = remote)
        try {
            remote.foreground()
            compose.setContent { Column { showCameraRemoteHelp(vm) } }
            compose.awaitText("Open WiFiman")
            compose.onNodeWithText("Retry").assertExists()
            assertEquals(com.jtn.frigateviewer.data.Remote.Loading, vm.cameras)
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    @Test
    fun withoutATunnelItOffersToImportOne() {
        show(tunnel = null)
        compose.onNodeWithText("Set up WireGuard").assertExists()
        compose.onNodeWithText("Use away from home").assertDoesNotExist()
    }

    @Test
    fun awayItSaysTheTunnelIsUsedAndCanBeTurnedOff() {
        show(TunnelSettings(tunnelFile(), "home", enabled = true))
        compose.awaitText("Away from home, connected through the tunnel.")
        compose.onNodeWithText("home · Server vpn.example.com:51820").assertExists()
        compose.onNodeWithText("Use away from home").assertIsOn().performClick()

        compose.awaitText("Off. The app only connects directly.")
        compose.onNodeWithText("Use away from home").assertIsOff()
        assertFalse(store.tunnel.awaitValue("saved tunnel")!!.enabled)
    }

    @Test
    fun atHomeItSaysTheTunnelIsNotNeeded() {
        show(TunnelSettings(tunnelFile(), "home", enabled = true), reach = Reach.DIRECT)
        compose.awaitText("The server answers directly, so the tunnel is off.")
    }

    @Test
    fun aSilentServerGetsThingsToCheck() {
        show(TunnelSettings(tunnelFile(), "home", enabled = true), answers = false)
        compose.awaitText("Things to check:")
        compose.onNodeWithText("UDP port 51820", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Things to check:").performClick()
        compose.onNodeWithText("UDP port 51820", substring = true).assertExists()
    }

    @Test
    fun aServerAddressTheInternetCannotReachIsCalledOut() {
        val checks = noAnswerChecks("100.72.9.14" to 51820).map { it.english() }
        assertTrue(checks.any { "carrier-grade NAT" in it && "The internet cannot reach it" in it })
        assertFalse(noAnswerChecks("203.0.113.4" to 51820).any { "cannot reach" in it.english() })
    }

    @Test
    fun theFileCanBeRemoved() {
        show(TunnelSettings(tunnelFile(), "home", enabled = true))
        // The saved tunnel loads after the first frame.
        compose.awaitText("Away from home, connected through the tunnel.")
        compose.onNodeWithText("Tunnel file").performClick()
        compose.onNodeWithText("Remove").performClick()
        // It deletes the private key, so it asks first.
        compose.onNodeWithText("Remove the tunnel file?").assertExists()
        assertTrue(store.tunnel.awaitValue("saved tunnel") != null)
        compose.onNodeWithText("Remove").performClick()
        compose.awaitText("Set up WireGuard")
        assertNull(store.tunnel.awaitValue("saved tunnel"))
    }

    @Test
    fun cancelKeepsTheFile() {
        show(TunnelSettings(tunnelFile(), "home", enabled = true))
        compose.awaitText("Away from home, connected through the tunnel.")

        compose.onNodeWithText("Tunnel file").performClick()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Replace").assertDoesNotExist()

        compose.onNodeWithText("Tunnel file").performClick()
        compose.onNodeWithText("Remove").performClick()
        compose.onNodeWithText("Cancel").performClick()

        compose.onNodeWithText("Remove the tunnel file?").assertDoesNotExist()
        compose.onNodeWithText("Tunnel file").assertExists()
        assertEquals("home", store.tunnel.awaitValue("saved tunnel")?.name)
    }

    @Test
    fun theChecksIncludeAClientTheServerNoLongerKnows() {
        val checks = noAnswerChecks("203.0.113.4" to 51820).joinToString("\n") { it.english() }
        assertTrue(checks, "not deleted or re-created since" in checks)
        assertTrue(checks, "The VPN server is on" in checks)
    }

    @Test
    fun eachRowSaysWhatATapDoes() {
        val remote = show(tunnel = null)
        assertEquals("Choose the WireGuard file", clickLabel("Set up WireGuard"))
        compose.onNodeWithText("Connection log").assertDoesNotExist()
        compose.runOnIdle { remote.log.add("Checked route") }
        compose.awaitText("Connection log")
        assertEquals("Show Connection log", clickLabel("Connection log"))
    }

    @Test
    fun theTunnelFileRowSaysItCanBeReplacedOrRemoved() {
        show(TunnelSettings(tunnelFile(), "home", enabled = true))
        compose.awaitText("Tunnel file")
        assertEquals("Replace or remove the tunnel file", clickLabel("Tunnel file"))
    }

    @Test
    fun aFileProblemIsAnnounced() {
        compose.setContent { ImportProblem("This is not a WireGuard configuration file.") }
        val node = compose.onNodeWithText("This is not a WireGuard configuration file.").fetchSemanticsNode()
        assertEquals(LiveRegionMode.Polite, node.config[SemanticsProperties.LiveRegion])
    }

    @Test
    fun aFileFarTooBigSaysSoRatherThanUnreadable() {
        val big = File(temp.root, "photo.jpg").apply { writeBytes(ByteArray(70 * 1024)) }
        val tooBig = read(big) as? PickedFile.Unreadable
        assertTrue("$tooBig", tooBig?.problem.orEmpty().startsWith("That file is too big to be a WireGuard file"))

        val small = File(temp.root, "home.conf").apply { writeText(tunnelFile()) }
        val usable = read(small) as? PickedFile.Read
        assertTrue("$usable", usable?.text.orEmpty().startsWith("[Interface]"))
    }

    @Test
    fun aUtf16FileFromNotepadIsRead() {
        val text = tunnelFile()
        val utf16 = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + text.toByteArray(Charsets.UTF_16LE)
        assertEquals(text, decodeTunnelFile(utf16))
        val bigEndian = byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + text.toByteArray(Charsets.UTF_16BE)
        assertEquals(text, decodeTunnelFile(bigEndian))
        assertEquals(text, decodeTunnelFile(text.toByteArray()))
    }

    @Test
    fun throughAnotherVpnItSaysTheTunnelIsNotNeeded() {
        show(TunnelSettings(tunnelFile(), "home", enabled = true), reach = Reach.DIRECT, otherVpn = true)
        compose.awaitText("The server answers through another VPN, so the tunnel is off.")
        compose.onNodeWithText("Use the app's tunnel instead").assertDoesNotExist()
    }

    @Test
    fun anotherVpnInTheWayCanBeSwappedForTheTunnel() {
        ShadowVpnService.setPrepareResult(null)
        show(TunnelSettings(tunnelFile(), "home", enabled = true), otherVpn = true)
        compose.awaitText("Another VPN is on but does not reach the server.", substring = true)
        assertTrue(backend.ups.isEmpty())

        compose.onNodeWithText("Use the app's tunnel instead").performClick()

        compose.awaitText("Away from home, connected through the tunnel.")
        assertEquals(1, backend.ups.size)
    }

    @Test
    fun manualStartUsesTheTunnelOnHomeWifiWithAutomaticUseTurnedOff() {
        ShadowVpnService.setPrepareResult(null)
        val remote = show(TunnelSettings(tunnelFile(), "home", enabled = false), reach = Reach.DIRECT)
        compose.awaitText("Start the tunnel anyway")
        compose.onNodeWithText("Start the tunnel anyway").performClick()
        compose.awaitText("Away from home, connected through the tunnel.")
        assertEquals(1, backend.ups.size)
        assertFalse(store.tunnel.awaitValue("saved tunnel")!!.enabled)
        compose.onNodeWithText("Start the tunnel anyway").assertDoesNotExist()
        compose.runOnIdle {
            remote.background()
            remote.foreground()
        }
        compose.awaitText("Off. The app only connects directly.")
        assertEquals(1, backend.downs.get())
    }

    @Test
    fun aTunnelStoppedOutsideTheAppCanBeStartedAgain() {
        ShadowVpnService.setPrepareResult(null)
        show(TunnelSettings(tunnelFile(), "home", enabled = true))
        compose.awaitText("Away from home, connected through the tunnel.")
        compose.runOnIdle { backend.stopOutside() }
        compose.awaitText("The tunnel was turned off outside the app, so it stays off for now.")

        compose.onNodeWithText("Start the tunnel anyway").performClick()

        compose.awaitText("Away from home, connected through the tunnel.")
        assertEquals(2, backend.ups.size)
    }

    @Test
    fun turningItOnWithAnotherVpnOnDoesNotAskAndroid() {
        // Asking Android, even with the permission given, would turn the other VPN off.
        ShadowVpnService.setPrepareResult(Intent("android.net.vpn.PREPARE"))
        val app = shadowOf(ApplicationProvider.getApplicationContext<Application>())
        show(TunnelSettings(tunnelFile(), "home", enabled = false), reach = Reach.DIRECT, otherVpn = true)
        compose.awaitText("Off. The app only connects directly.")

        compose.onNodeWithText("Use away from home").performClick()

        compose.awaitText("The server answers through another VPN, so the tunnel is off.")
        assertNull(app.nextStartedActivity)
    }

    @Test
    fun enablingOnHomeWifiNeverStartsConsent() {
        ShadowVpnService.setPrepareResult(Intent("android.net.vpn.PREPARE"))
        val app = shadowOf(ApplicationProvider.getApplicationContext<Application>())
        show(TunnelSettings(tunnelFile(), "home", enabled = false), reach = Reach.DIRECT)
        compose.awaitText("Off. The app only connects directly.")

        compose.onNodeWithText("Use away from home").performClick()

        compose.awaitText("The server answers directly, so the tunnel is off.")
        assertNull(app.nextStartedActivity)
    }

    @Test
    fun explicitTakeoverLaunchesConsentOnceAndOffersVpnSettings() {
        ShadowVpnService.setPrepareResult(Intent("android.net.vpn.PREPARE"))
        val app = shadowOf(ApplicationProvider.getApplicationContext<Application>())
        backend.permitted = false
        show(TunnelSettings(tunnelFile(), "home", enabled = true), otherVpn = true)
        compose.awaitText("Use the app's tunnel instead")
        compose.onNodeWithText("Use the app's tunnel instead").performClick()
        assertEquals("android.net.vpn.PREPARE", app.nextStartedActivity.action)
        assertNull(app.nextStartedActivity)
        compose.onNodeWithText("Open Android VPN settings").performClick()
        assertEquals(android.provider.Settings.ACTION_VPN_SETTINGS, app.nextStartedActivity.action)
    }

    @Test
    fun anExternalVpnCanBeChosenWithoutImportingAnything() {
        val route = FakeRoute(Reach.DIRECT, otherVpn = true)
        runBlocking { store.save(ServerSettings(baseUrl = "http://192.168.1.20:5000/")) }
        val remote = RemoteAccess(main, store, backend, route, "com.jtn.frigateviewer", handshakeMs = 100).also { it.start() }
        remote.foreground()
        compose.setContent { Column { RemoteAccessSettings(remote, onShowLog = {}) } }
        compose.onNodeWithText("Use another VPN app").performClick()
        compose.awaitText("Frigate is reachable through your VPN.")
        compose.onNodeWithText("Retry").assertDoesNotExist()
        route.reach = Reach.NOT_DIRECT
        compose.runOnIdle { remote.check() }
        compose.awaitText("Frigate is unreachable. Check your VPN connection.")
        val checksBefore = route.checkedWithTunnel.size
        compose.onNodeWithText("Retry").performClick()
        compose.awaitMain { route.checkedWithTunnel.size > checksBefore }
        assertNull(remote.tunnel)
        assertEquals(0, backend.permissionAsks.get())
    }

    @Test
    fun enablingExternalVpnShowsCheckingImmediatelyInsteadOfOffStatus() {
        runBlocking {
            store.save(ServerSettings(baseUrl = "http://192.168.1.20:5000/"))
            store.saveTunnel(null)
        }
        val inner = FakeRoute(Reach.DIRECT, otherVpn = false)
        var gate: CompletableDeferred<Unit>? = null
        val route = object : DirectRoute by inner {
            override suspend fun check(baseUrl: String, ownTunnelUp: Boolean, fingerprint: String?): Probe {
                gate?.await()
                return inner.check(baseUrl, ownTunnelUp, fingerprint)
            }
        }
        val remote = RemoteAccess(main, store, backend, route, "com.jtn.frigateviewer", handshakeMs = 100).also { it.start() }
        remote.foreground()
        compose.setContent { Column { RemoteAccessSettings(remote, onShowLog = {}) } }
        compose.awaitMain { remote.status == TunnelStatus.NotSetUp }

        // Hold the direct probe in flight while toggling "Use another VPN app" ON:
        // Settings must show the checking state immediately, never "Off. The app only connects directly.".
        val probeGate = CompletableDeferred<Unit>()
        gate = probeGate
        compose.onNodeWithText("Use another VPN app").performClick()
        compose.awaitMain { remote.externalVpn }
        compose.onNodeWithText("Off. The app only connects directly.").assertDoesNotExist()
        compose.awaitText("Checking whether Frigate is reachable…")

        probeGate.complete(Unit)
        compose.awaitText("Frigate is reachable.")

        // Also check when toggling ON from an imported-but-off WireGuard tunnel (TunnelStatus.Off).
        gate = null
        compose.onNodeWithText("Use another VPN app").performClick()
        compose.awaitMain { !remote.externalVpn }
        runBlocking { store.saveTunnel(TunnelSettings(tunnelFile(), "home", enabled = false)) }
        compose.awaitText("Off. The app only connects directly.")

        val secondGate = CompletableDeferred<Unit>()
        gate = secondGate
        compose.onNodeWithText("Use another VPN app").performClick()
        compose.awaitMain { remote.externalVpn }
        compose.onNodeWithText("Off. The app only connects directly.").assertDoesNotExist()
        compose.awaitText("Checking whether Frigate is reachable…")

        secondGate.complete(Unit)
        compose.awaitText("Frigate is reachable.")
    }

    @Test
    fun externalVpnWithBlankServerUrlDoesNotStayChecking() {
        runBlocking {
            store.save(ServerSettings(baseUrl = ""))
            store.saveTunnel(null)
            store.tunnelPreferences.setExternalVpn(true)
        }
        val remote = RemoteAccess(main, store, backend, FakeRoute(Reach.DIRECT), "com.jtn.frigateviewer", handshakeMs = 100)
            .also { it.start() }
        remote.foreground()
        compose.setContent { Column { RemoteAccessSettings(remote, onShowLog = {}) } }
        compose.awaitMain { remote.externalVpn && remote.status == TunnelStatus.NotSetUp }
        compose.onNodeWithText("Checking whether Frigate is reachable…").assertDoesNotExist()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "w411dp-h891dp-xxhdpi")
    fun externalVpnStatusAndRetryAlignWithOtherRowTitles() {
        show(tunnel = null, reach = Reach.NOT_DIRECT)
        compose.onNodeWithText("Use another VPN app").performClick()
        compose.awaitText("Frigate is unreachable. Check your VPN connection.")
        val toggleTitle = compose.onNodeWithText("Use another VPN app", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val status = compose.onNodeWithText(
            "Frigate is unreachable. Check your VPN connection.",
            useUnmergedTree = true,
        ).fetchSemanticsNode().boundsInRoot
        val retry = compose.onNodeWithText("Retry", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertEquals(toggleTitle.left, status.left, 1f)
        assertEquals(toggleTitle.left, retry.left, 1f)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "w411dp-h891dp-xxhdpi")
    fun firstRowAlignsWithOtherRowsAndFitsOnOneLine() {
        show(tunnel = null)
        compose.awaitText("Set up WireGuard")
        val firstTitle = compose.onNodeWithText("Use another VPN app", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val secondTitle = compose.onNodeWithText("Set up WireGuard", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertEquals(secondTitle.left, firstTitle.left, 1f)
        assertEquals(secondTitle.height, firstTitle.height, 1f)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "w411dp-h891dp-xxhdpi")
    fun idlePreferenceSitsUnderUseAwayFromHomeAndAlignsWithRowTitles() {
        show(TunnelSettings(tunnelFile(), "home", enabled = true), reach = Reach.NO_NETWORK)
        compose.awaitText("Keep the tunnel open after leaving: 1 minute")
        val useAway = compose.onNodeWithText("Use away from home", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val idle = compose.onNodeWithText("Keep the tunnel open after leaving: 1 minute", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot
        assertTrue("Idle preference should sit below Use away from home", idle.top >= useAway.bottom)
        assertEquals(useAway.left, idle.left, 1f)
    }

    @Test
    fun manualStartWarnsAboutOtherVpnOnlyWhenOneIsActive() {
        show(TunnelSettings(tunnelFile(), "home", enabled = false), reach = Reach.DIRECT, otherVpn = false)
        compose.awaitText("Start the tunnel anyway")
        compose.onNodeWithText("Android may disconnect your other VPN.", substring = true).assertDoesNotExist()
    }

    @Test
    fun manualStartWarnsAboutOtherVpnWhenAnotherVpnIsActive() {
        show(TunnelSettings(tunnelFile(), "home", enabled = false), reach = Reach.DIRECT, otherVpn = true)
        compose.awaitText("Start the tunnel anyway")
        compose.onNodeWithText("Android may disconnect your other VPN.", substring = true).assertExists()
    }

    @Test
    fun otherVpnComingUpWhileSettingsIsOpenUpdatesWarningAndStartsTunnel() {
        ShadowVpnService.setPrepareResult(null)
        runBlocking {
            store.save(ServerSettings(baseUrl = "http://192.168.1.20:5000/"))
            store.saveTunnel(TunnelSettings(tunnelFile(), "home", enabled = false))
        }
        val route = FakeRoute(Reach.DIRECT, otherVpn = false)
        val remote = RemoteAccess(main, store, backend, route, "com.jtn.frigateviewer", handshakeMs = 100).also { it.start() }
        remote.foreground()
        compose.setContent { Column { RemoteAccessSettings(remote, onShowLog = {}) } }
        compose.awaitText("Start the tunnel anyway")
        compose.onNodeWithText("Android may disconnect your other VPN.", substring = true).assertDoesNotExist()

        // Another VPN comes up while Settings stays open and status remains Off.
        route.otherVpn = true
        compose.runOnIdle { remote.check() }
        compose.awaitText("Android may disconnect your other VPN.", substring = true)

        compose.onNodeWithText("Start the tunnel anyway").performClick()
        compose.awaitText("Away from home, connected through the tunnel.")
        assertEquals(1, backend.ups.size)
    }

    @Test
    fun manualStartReadsOtherVpnLiveAtTapTimeEvenBeforeRecomposition() {
        ShadowVpnService.setPrepareResult(null)
        runBlocking {
            store.save(ServerSettings(baseUrl = "http://192.168.1.20:5000/"))
            store.saveTunnel(TunnelSettings(tunnelFile(), "home", enabled = false))
        }
        val route = FakeRoute(Reach.DIRECT, otherVpn = false)
        val remote = RemoteAccess(main, store, backend, route, "com.jtn.frigateviewer", handshakeMs = 100).also { it.start() }
        remote.foreground()
        compose.setContent { Column { RemoteAccessSettings(remote, onShowLog = {}) } }
        compose.awaitText("Start the tunnel anyway")

        // Flip another VPN on without triggering a recheck first; the tap must still take over.
        route.otherVpn = true
        compose.onNodeWithText("Start the tunnel anyway").performClick()
        compose.awaitText("Away from home, connected through the tunnel.")
        assertEquals(1, backend.ups.size)
    }

    @Test
    fun tunnelLogStaysHiddenWithoutTunnelOrEntriesAndAppearsWithTunnel() {
        val remote = show(tunnel = null)
        compose.awaitText("Set up WireGuard")
        compose.onNodeWithText("Connection log").assertDoesNotExist()

        runBlocking { store.saveTunnel(TunnelSettings(tunnelFile(), "home", enabled = false)) }
        compose.awaitText("Use away from home")
        compose.runOnIdle { remote.log.clear() }
        compose.onNodeWithText("Connection log").assertExists()
    }

    @Test
    fun freshSignInHidesConnectionLogAndOffersWiFimanWhenUnreachableWithNetwork() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse.Builder().onRequestStart(SocketEffect.CloseSocket()).build())
            server.start()
            val url = server.url("/").toString().replaceFirst("http://", "https://")
            val route = FakeRoute(Reach.NOT_DIRECT)
            val remote = RemoteAccess(main, store, backend, route, "test.app").also { it.start() }
            remote.foreground()
            val vm = AppViewModel(androidx.lifecycle.SavedStateHandle(), store, remoteAccess = remote)
            try {
                compose.setContent {
                    Column {
                        LoginRemoteHelp(vm, retry = {})
                    }
                }
                compose.awaitMain { remote.status == TunnelStatus.NotSetUp }
                compose.onNodeWithText("Connection log").assertDoesNotExist()
                compose.onNodeWithText("Open WiFiman").assertDoesNotExist()
                compose.onNodeWithText("Retry").assertDoesNotExist()

                // A real failed sign-in with no tunnel shows Open WiFiman and the VPN hint,
                // without a duplicate Retry, Connection log, or "Off".
                compose.runOnIdle { vm.login(url, "admin", "secret", selfSignedCert = false) }
                compose.awaitMain { vm.loginError != null }
                compose.awaitText("Open WiFiman")
                compose.onNodeWithText("Check your VPN connection.").assertExists()
                compose.onNodeWithText("Retry").assertDoesNotExist()
                compose.onNodeWithText("Connection log").assertDoesNotExist()
                compose.onNodeWithText("Off. The app only connects directly.").assertDoesNotExist()

                // With no network, Open WiFiman and the VPN hint hide; LoginScreen keeps Connect as the single action.
                route.reach = Reach.NO_NETWORK
                compose.runOnIdle { remote.check() }
                compose.awaitMain { !remote.hasNetwork }
                compose.onNodeWithText("Open WiFiman").assertDoesNotExist()
                compose.onNodeWithText("Check your VPN connection.").assertDoesNotExist()
                compose.onNodeWithText("Retry").assertDoesNotExist()

                // Once the log has an entry, Connection log appears.
                compose.runOnIdle { remote.log.add("Direct check failed") }
                compose.awaitText("Connection log")
            } finally {
                vm.viewModelScope.cancel()
            }
        }
    }

    @Test
    fun wifiManFollowsNetworkAndHidesWhileTunnelIsConnected() {
        val route = FakeRoute(Reach.NOT_DIRECT)
        val remote = RemoteAccess(main, store, backend, route, "test.app", handshakeMs = 100).also { it.start() }
        runBlocking {
            store.save(ServerSettings(baseUrl = "https://frigate.example/"))
            store.saveTunnel(null)
        }
        remote.foreground()
        compose.setContent { Column { RouteHelp(remote, centered = false) } }

        // NotSetUp with network: Open WiFiman is offered (Teleport user without the toggle).
        compose.awaitMain { remote.status == TunnelStatus.NotSetUp }
        compose.onNodeWithText("Open WiFiman").assertExists()

        // Tunnel imported but Off with network: Open WiFiman is still offered.
        runBlocking { store.saveTunnel(TunnelSettings(tunnelFile(), "home", enabled = false)) }
        compose.awaitText("Off. The app only connects directly.")
        compose.onNodeWithText("Open WiFiman").assertExists()

        // While the app's own tunnel is Connected, hide Open WiFiman so Teleport does not knock it off.
        runBlocking { store.saveTunnel(TunnelSettings(tunnelFile(), "home", enabled = true)) }
        compose.awaitText("Away from home, connected through the tunnel.")
        compose.onNodeWithText("Open WiFiman").assertDoesNotExist()

        // StoppedOutside with network: Open WiFiman is offered again.
        compose.runOnIdle { backend.stopOutside() }
        compose.awaitText("The tunnel was turned off outside the app, so it stays off for now.")
        compose.onNodeWithText("Open WiFiman").assertExists()

        // In-flight retry stays stable while transitioning into Connecting.
        backend.answers = false
        backend.upMs = 200
        compose.runOnIdle { remote.startTunnel() }
        compose.awaitMain { remote.status == TunnelStatus.Connecting }
        compose.onNodeWithText("Open WiFiman").assertExists()

        // NoNetwork hides Open WiFiman for both tunnel and external VPN modes.
        backend.upMs = 0
        route.reach = Reach.NO_NETWORK
        compose.runOnIdle { remote.check() }
        compose.awaitText("No network connection. The app connects when you are back online.")
        compose.onNodeWithText("Open WiFiman").assertDoesNotExist()

        runBlocking {
            store.saveTunnel(null)
            store.tunnelPreferences.setExternalVpn(true)
        }
        compose.runOnIdle { remote.check() }
        compose.awaitText("No network connection. The app connects when you are back online.")
        compose.onNodeWithText("Open WiFiman").assertDoesNotExist()

        route.reach = Reach.NOT_DIRECT
        compose.runOnIdle { remote.check() }
        compose.awaitText("Frigate is unreachable. Check your VPN connection.")
        compose.onNodeWithText("Open WiFiman").assertExists()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "w411dp-h891dp-xxhdpi")
    fun retryAndOpenWiFimanGapIsTight() {
        val remote = RemoteAccess(main, store, backend, FakeRoute(Reach.NOT_DIRECT), "test.app").also { it.start() }
        runBlocking {
            store.save(ServerSettings(baseUrl = "https://frigate.example/"))
            store.tunnelPreferences.setExternalVpn(true)
        }
        remote.foreground()
        var density = 1f
        compose.setContent {
            density = LocalDensity.current.density
            Column { RouteHelp(remote, centered = false) }
        }
        compose.awaitText("Open WiFiman")
        val retryText = compose.onNodeWithText("Retry", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val openText = compose.onNodeWithText("Open WiFiman", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val gapDp = (openText.left - retryText.right) / density
        assertTrue("Expected tight gap between Retry and Open WiFiman, was ${gapDp}dp", gapDp in 4f..28f)
    }

    @Test
    fun tunnelFileDialogExplainsReplacingOrRemovingSavedFile() {
        show(TunnelSettings(tunnelFile(), "home", enabled = true))
        compose.awaitText("Tunnel file")
        compose.onNodeWithText("Tunnel file").performClick()
        compose.onNodeWithText("Replace this saved tunnel file with a new one, or remove it from this phone.").assertExists()
    }

    @Test
    fun changingIdleGracePersistsTheSelectedMinutes() {
        show(TunnelSettings(tunnelFile(), "home", true))
        compose.awaitText("Keep the tunnel open after leaving", substring = true)
        compose.onNodeWithText("Keep the tunnel open after leaving", substring = true).performClick()
        compose.onNodeWithText("15 minutes").performClick()
        compose.awaitText("Keep the tunnel open after leaving: 15 minutes")
        assertEquals(15, store.tunnelPreferences.idleMinutes.awaitValue("saved idle timeout"))
    }

    @Test
    fun returningFromWiFimanRechecksTheNetworkAndReplaysPendingLoginOnce() {
        val route = FakeRoute(Reach.NOT_DIRECT)
        val remote = RemoteAccess(main, store, backend, route, "test.app")
        runBlocking {
            store.save(ServerSettings(baseUrl = "https://frigate.example/"))
            store.tunnelPreferences.setExternalVpn(true)
        }
        remote.start()
        remote.foreground()
        val owner = object : LifecycleOwner {
            val registry = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
            override val lifecycle: Lifecycle get() = registry
        }
        var attempts = 0
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                RouteHelp(remote, centered = false) { attempts++ }
            }
        }
        compose.awaitText("Frigate is unreachable.", substring = true)
        compose.onNodeWithText("Open WiFiman").performClick()
        val intent = shadowOf(ApplicationProvider.getApplicationContext<Application>()).nextStartedActivity
        assertEquals("https://play.google.com/store/apps/details?id=com.ubnt.usurvey", intent.dataString)
        compose.runOnIdle {
            owner.registry.currentState = Lifecycle.State.CREATED
            route.otherVpn = true
            route.reach = Reach.DIRECT
        }
        assertEquals(0, attempts)
        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.RESUMED }
        compose.awaitMain { attempts == 1 && remote.routeReady }
        compose.runOnIdle {
            owner.registry.currentState = Lifecycle.State.CREATED
            owner.registry.currentState = Lifecycle.State.RESUMED
        }
        assertEquals(1, attempts)
        assertEquals(0, backend.permissionAsks.get())
    }

    private fun read(file: File): PickedFile = runBlocking {
        readTunnelFile(ApplicationProvider.getApplicationContext(), Uri.fromFile(file))
    }

    private fun clickLabel(text: String): String? =
        compose.onNodeWithText(text).fetchSemanticsNode().config[SemanticsActions.OnClick].label
}
