package com.jtn.frigateviewer.ui

import android.app.Activity
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResult
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.TunnelSettings
import com.jtn.frigateviewer.tunnel.DirectRoute
import com.jtn.frigateviewer.tunnel.FakeBackend
import com.jtn.frigateviewer.tunnel.FakeRoute
import com.jtn.frigateviewer.tunnel.Probe
import com.jtn.frigateviewer.tunnel.Reach
import com.jtn.frigateviewer.tunnel.RemoteAccess
import com.jtn.frigateviewer.tunnel.TunnelStatus
import com.jtn.frigateviewer.tunnel.tunnelFile
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowVpnService

/**
 * Verifies that WireGuard file picker and VPN consent ActivityResult callbacks are dropped
 * while the app is locked (or when delivered before onStart() locks the app on return),
 * and that the user is told to retry after unlocking.
 */
@RunWith(RobolectricTestRunner::class)
class RemoteAccessLockResultTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val temp = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val main = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val store by lazy { testSettingsStore(File(temp.root, "lock-results.preferences_pb"), scope) }

    @After
    fun tearDown() {
        main.cancel()
        scope.cancel()
    }

    private class CapturingRegistry : ActivityResultRegistry() {
        var lastRequestCode: Int? = null

        override fun <I, O> onLaunch(
            requestCode: Int,
            contract: ActivityResultContract<I, O>,
            input: I,
            options: ActivityOptionsCompat?,
        ) {
            lastRequestCode = requestCode
        }
    }

    private class FakeLifecycleOwner(initial: Lifecycle.State = Lifecycle.State.RESUMED) : LifecycleOwner {
        val registry = LifecycleRegistry(this).apply { currentState = initial }
        override val lifecycle: Lifecycle get() = registry
    }

    private class GatedRoute(private val delegate: FakeRoute) : DirectRoute by delegate {
        @Volatile var holdCheck: CompletableDeferred<Unit>? = null

        override suspend fun check(baseUrl: String, ownTunnelUp: Boolean, fingerprint: String?): Probe {
            holdCheck?.await()
            return delegate.check(baseUrl, ownTunnelUp, fingerprint)
        }
    }

    private fun startRemote(
        tunnel: TunnelSettings?,
        backend: FakeBackend = FakeBackend(),
        reach: Reach = Reach.NOT_DIRECT,
        route: DirectRoute = FakeRoute(reach),
    ): RemoteAccess {
        runBlocking {
            store.save(ServerSettings(baseUrl = "http://192.168.1.20:5000/"))
            store.saveTunnel(tunnel)
        }
        return RemoteAccess(main, store, backend, route, "com.jtn.frigateviewer", handshakeMs = 100)
            .also {
                it.start()
                it.foreground()
            }
    }

    private fun mountSettings(
        remote: RemoteAccess,
        registry: CapturingRegistry,
        owner: FakeLifecycleOwner,
        isLocked: () -> Boolean,
    ) {
        val resultOwner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry: ActivityResultRegistry = registry
        }
        compose.setContent {
            CompositionLocalProvider(
                LocalActivityResultRegistryOwner provides resultOwner,
                LocalLifecycleOwner provides owner,
            ) {
                LockGate(isLocked = isLocked, lock = { Text("Locked") }) {
                    Column { RemoteAccessSettings(remote, onShowLog = {}) }
                }
            }
        }
    }

    @Test
    fun fileImportResultIsDroppedWhileLockedAndTellsUserAfterUnlock() {
        val remote = startRemote(tunnel = null)
        val registry = CapturingRegistry()
        val owner = FakeLifecycleOwner()
        var locked by mutableStateOf(false)
        mountSettings(remote, registry, owner) { locked }

        compose.onNodeWithText("Set up WireGuard").performClick()
        val requestCode = requireNotNull(registry.lastRequestCode)

        val conf = File(temp.root, "home.conf").apply { writeText(tunnelFile()) }
        compose.runOnIdle { locked = true }
        compose.waitForIdle()
        compose.runOnIdle { registry.dispatchResult(requestCode, Uri.fromFile(conf)) }
        compose.waitForIdle()
        assertNull("Locked app must not import a picked WireGuard file", remote.tunnel)

        // Unlocking reveals the drop notice rather than silently leaving Settings unchanged or importing the dropped file.
        compose.runOnIdle { locked = false }
        compose.awaitText(IMPORT_LOCKED_MESSAGE)
        assertNull("Dropped file picker result must not apply after unlocking", remote.tunnel)
    }

    @Test
    fun fileImportResultDeliveredBeforeOnStartIsDroppedIfReturnLocksAppAndRetrySucceeds() {
        val remote = startRemote(tunnel = null)
        val registry = CapturingRegistry()
        val owner = FakeLifecycleOwner()
        var locked by mutableStateOf(false)
        mountSettings(remote, registry, owner) { locked }

        compose.onNodeWithText("Set up WireGuard").performClick()
        val requestCode = requireNotNull(registry.lastRequestCode)

        // Activity stops while file picker is open; result arrives before onStart() locks the app (e.g. >30s grace).
        val conf = File(temp.root, "late.conf").apply { writeText(tunnelFile()) }
        compose.runOnIdle {
            owner.registry.currentState = Lifecycle.State.CREATED
            registry.dispatchResult(requestCode, Uri.fromFile(conf))
        }
        compose.waitForIdle()
        assertNull("Stopped activity must wait for STARTED before importing", remote.tunnel)

        // Returning after grace period sets locked = true before super.onStart() moves lifecycle to STARTED.
        compose.runOnIdle {
            locked = true
            owner.registry.currentState = Lifecycle.State.RESUMED
        }
        compose.waitForIdle()
        assertNull("App locking on return must drop pending file import", remote.tunnel)

        // Unlocking shows the drop message and keeps the dropped file unimported.
        compose.runOnIdle { locked = false }
        compose.awaitText(IMPORT_LOCKED_MESSAGE)
        assertNull("Dropped pre-start import must remain dropped after unlock", remote.tunnel)

        // Retrying while unlocked imports the file cleanly and clears the message.
        compose.onNodeWithText("Set up WireGuard").performClick()
        val retryCode = requireNotNull(registry.lastRequestCode)
        compose.runOnIdle { registry.dispatchResult(retryCode, Uri.fromFile(conf)) }
        compose.awaitMain(what = "unlocked retry imports tunnel") { remote.tunnel != null }
        compose.awaitMain(what = "import locked notice clears after retry") {
            compose.onAllNodes(hasText(IMPORT_LOCKED_MESSAGE)).fetchSemanticsNodes().isEmpty()
        }
    }

    @Test
    fun fileImportResultAppliesNormallyWhenUnlocked() {
        val remote = startRemote(tunnel = null)
        val registry = CapturingRegistry()
        val owner = FakeLifecycleOwner()
        mountSettings(remote, registry, owner) { false }

        compose.onNodeWithText("Set up WireGuard").performClick()
        val requestCode = requireNotNull(registry.lastRequestCode)

        val conf = File(temp.root, "home.conf").apply { writeText(tunnelFile()) }
        compose.runOnIdle { registry.dispatchResult(requestCode, Uri.fromFile(conf)) }
        compose.awaitMain(what = "unlocked file import saves tunnel") { remote.tunnel != null }
        assertNotNull(remote.tunnel)
        compose.onNodeWithText(IMPORT_LOCKED_MESSAGE).assertDoesNotExist()
    }

    @Test
    fun vpnConsentResultIsDroppedWhileLockedAndOnPreStartLockAndTellsUser() {
        ShadowVpnService.setPrepareResult(Intent("android.net.vpn.PREPARE"))
        val backend = FakeBackend().apply { permitted = false }
        val remote = startRemote(TunnelSettings(tunnelFile(), "home", enabled = true), backend)
        val registry = CapturingRegistry()
        val owner = FakeLifecycleOwner()
        var locked by mutableStateOf(false)
        mountSettings(remote, registry, owner) { locked }

        compose.awaitText("Allow the VPN connection")
        compose.onNodeWithText("Allow the VPN connection").performClick()
        val requestCode = requireNotNull(registry.lastRequestCode)

        // Result arrives while locked: dropped and explained after unlock.
        backend.permitted = true
        compose.runOnIdle { locked = true }
        compose.waitForIdle()
        compose.runOnIdle { registry.dispatchResult(requestCode, ActivityResult(Activity.RESULT_OK, null)) }
        compose.waitForIdle()
        assertTrue("Locked app must not start the tunnel from VPN consent result", backend.ups.isEmpty())
        assertEquals(TunnelStatus.NeedsPermission, remote.status)

        compose.runOnIdle { locked = false }
        compose.awaitText(CONSENT_LOCKED_MESSAGE)
        assertTrue("Dropped VPN consent result must not apply after unlock", backend.ups.isEmpty())
        assertEquals(TunnelStatus.NeedsPermission, remote.status)

        // Launch again, stop activity, deliver RESULT_CANCELED before onStart() locks the app.
        compose.onNodeWithText("Allow the VPN connection").performClick()
        compose.onNodeWithText(CONSENT_LOCKED_MESSAGE).assertDoesNotExist()
        val secondCode = requireNotNull(registry.lastRequestCode)
        compose.runOnIdle {
            owner.registry.currentState = Lifecycle.State.CREATED
            registry.dispatchResult(secondCode, ActivityResult(Activity.RESULT_CANCELED, null))
            locked = true
            owner.registry.currentState = Lifecycle.State.RESUMED
        }
        compose.waitForIdle()
        compose.runOnIdle { locked = false }
        compose.awaitText(CONSENT_LOCKED_MESSAGE)
        compose.onNodeWithText("Open Android VPN settings").assertDoesNotExist()
        assertTrue(backend.ups.isEmpty())

        // While unlocked, retrying applies VPN consent normally, clears the notice, and starts the tunnel.
        compose.onNodeWithText("Allow the VPN connection").performClick()
        val thirdCode = requireNotNull(registry.lastRequestCode)
        compose.runOnIdle { registry.dispatchResult(thirdCode, ActivityResult(Activity.RESULT_OK, null)) }
        compose.awaitText("Away from home, connected through the tunnel.")
        compose.onNodeWithText(CONSENT_LOCKED_MESSAGE).assertDoesNotExist()
        assertEquals(1, backend.ups.size)
    }

    @Test
    fun droppedVpnConsentNoticeClearsWhenTunnelConnectsViaForegroundCheck() {
        ShadowVpnService.setPrepareResult(Intent("android.net.vpn.PREPARE"))
        val backend = FakeBackend().apply { permitted = false }
        val remote = startRemote(TunnelSettings(tunnelFile(), "home", enabled = true), backend)
        val registry = CapturingRegistry()
        val owner = FakeLifecycleOwner()
        var locked by mutableStateOf(false)
        mountSettings(remote, registry, owner) { locked }

        compose.awaitText("Allow the VPN connection")
        compose.onNodeWithText("Allow the VPN connection").performClick()
        val requestCode = requireNotNull(registry.lastRequestCode)

        // OS permission was granted, but the app locked before the result applied.
        backend.permitted = true
        compose.runOnIdle { locked = true }
        compose.waitForIdle()
        compose.runOnIdle { registry.dispatchResult(requestCode, ActivityResult(Activity.RESULT_OK, null)) }
        compose.waitForIdle()
        assertEquals(TunnelStatus.NeedsPermission, remote.status)

        // Unlocking while permission is still needed shows the drop notice.
        compose.runOnIdle { locked = false }
        compose.awaitText(CONSENT_LOCKED_MESSAGE)

        // A foreground/route check finds the OS permission and connects the tunnel; the stale notice must clear.
        compose.runOnIdle { remote.check() }
        compose.awaitText("Away from home, connected through the tunnel.")
        compose.onNodeWithText(CONSENT_LOCKED_MESSAGE).assertDoesNotExist()
        assertEquals(1, backend.ups.size)

        // Losing permission later must not revive the cleared notice.
        backend.permitted = false
        compose.runOnIdle { remote.check() }
        compose.awaitText("Allow the VPN connection")
        compose.onNodeWithText(CONSENT_LOCKED_MESSAGE).assertDoesNotExist()
    }

    @Test
    fun droppedVpnConsentDenialSurvivesBackgroundAndForegroundProbe() {
        ShadowVpnService.setPrepareResult(Intent("android.net.vpn.PREPARE"))
        val backend = FakeBackend().apply { permitted = false }
        val route = GatedRoute(FakeRoute(Reach.NOT_DIRECT))
        val remote = startRemote(TunnelSettings(tunnelFile(), "home", enabled = true), backend, route = route)
        val registry = CapturingRegistry()
        val owner = FakeLifecycleOwner()
        var locked by mutableStateOf(false)
        mountSettings(remote, registry, owner) { locked }

        compose.awaitText("Allow the VPN connection")
        compose.onNodeWithText("Allow the VPN connection").performClick()
        val requestCode = requireNotNull(registry.lastRequestCode)

        // Activity stops while the consent dialog is open, moving RemoteAccess to Inactive.
        compose.runOnIdle { remote.background() }
        compose.waitForIdle()
        assertEquals(TunnelStatus.Inactive, remote.status)

        // Returning after the lock grace period locks the app and starts a foreground check (Checking).
        val releaseProbe = CompletableDeferred<Unit>()
        route.holdCheck = releaseProbe
        compose.runOnIdle {
            locked = true
            remote.foreground()
        }
        compose.awaitMain(what = "foreground check enters Checking") { remote.status == TunnelStatus.Checking }

        // Consent denial is dropped while locked during the transient Checking status.
        compose.runOnIdle { registry.dispatchResult(requestCode, ActivityResult(Activity.RESULT_CANCELED, null)) }
        compose.waitForIdle()

        // Probe finishes and settles back on NeedsPermission; unlocking must still show the drop notice.
        releaseProbe.complete(Unit)
        compose.awaitMain(what = "foreground check settles on NeedsPermission") {
            remote.status == TunnelStatus.NeedsPermission
        }
        compose.runOnIdle { locked = false }
        compose.awaitText(CONSENT_LOCKED_MESSAGE)
        assertTrue(backend.ups.isEmpty())
    }

    @Test
    fun droppedManualStartConsentAtHomeShowsNoticeAfterUnlock() {
        ShadowVpnService.setPrepareResult(Intent("android.net.vpn.PREPARE"))
        val backend = FakeBackend().apply { permitted = false }
        val remote = startRemote(TunnelSettings(tunnelFile(), "home", enabled = true), backend, reach = Reach.DIRECT)
        val registry = CapturingRegistry()
        val owner = FakeLifecycleOwner()
        var locked by mutableStateOf(false)
        mountSettings(remote, registry, owner) { locked }

        compose.awaitMain(what = "remote access settles on Home") { remote.status == TunnelStatus.Home }
        compose.awaitText("Start the tunnel anyway")
        compose.onNodeWithText("Start the tunnel anyway").performClick()
        val requestCode = requireNotNull(registry.lastRequestCode)

        // App locks while the manual-start consent dialog is open; result is dropped and status stays Home.
        backend.permitted = true
        compose.runOnIdle { locked = true }
        compose.waitForIdle()
        compose.runOnIdle { registry.dispatchResult(requestCode, ActivityResult(Activity.RESULT_OK, null)) }
        compose.waitForIdle()
        assertTrue("Dropped manual-start consent must not start the tunnel", backend.ups.isEmpty())
        assertEquals(TunnelStatus.Home, remote.status)

        // Unlocking must explain why "Start the tunnel anyway" did not run.
        compose.runOnIdle { locked = false }
        compose.awaitText(CONSENT_LOCKED_MESSAGE)

        // Retrying while unlocked connects the tunnel and clears the notice.
        compose.onNodeWithText("Start the tunnel anyway").performClick()
        val retryCode = requireNotNull(registry.lastRequestCode)
        compose.runOnIdle { registry.dispatchResult(retryCode, ActivityResult(Activity.RESULT_OK, null)) }
        compose.awaitText("Away from home, connected through the tunnel.")
        compose.onNodeWithText(CONSENT_LOCKED_MESSAGE).assertDoesNotExist()
        assertEquals(1, backend.ups.size)
    }

    private companion object {
        const val IMPORT_LOCKED_MESSAGE =
            "The app locked before the file was imported. Unlock and choose the file again."
        const val CONSENT_LOCKED_MESSAGE =
            "The app locked before the VPN permission was applied. Unlock and try again."
    }
}
