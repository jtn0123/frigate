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
import com.jtn.frigateviewer.tunnel.FakeBackend
import com.jtn.frigateviewer.tunnel.FakeRoute
import com.jtn.frigateviewer.tunnel.Reach
import com.jtn.frigateviewer.tunnel.RemoteAccess
import com.jtn.frigateviewer.tunnel.TunnelStatus
import com.jtn.frigateviewer.tunnel.tunnelFile
import java.io.File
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
 * while the app is locked (or when delivered before onStart() locks the app on return).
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

    private fun startRemote(
        tunnel: TunnelSettings?,
        backend: FakeBackend = FakeBackend(),
        reach: Reach = Reach.NOT_DIRECT,
    ): RemoteAccess {
        runBlocking {
            store.save(ServerSettings(baseUrl = "http://192.168.1.20:5000/"))
            store.saveTunnel(tunnel)
        }
        return RemoteAccess(main, store, backend, FakeRoute(reach), "com.jtn.frigateviewer", handshakeMs = 100)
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
    fun fileImportResultIsDroppedWhileLockedAndNotAppliedAfterUnlock() {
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

        compose.runOnIdle { locked = false }
        compose.waitForIdle()
        assertNull("Dropped file picker result must not apply after unlocking", remote.tunnel)
    }

    @Test
    fun fileImportResultDeliveredBeforeOnStartIsDroppedIfReturnLocksApp() {
        val remote = startRemote(tunnel = null)
        val registry = CapturingRegistry()
        val owner = FakeLifecycleOwner()
        var locked by mutableStateOf(false)
        mountSettings(remote, registry, owner) { locked }

        compose.onNodeWithText("Set up WireGuard").performClick()
        val requestCode = requireNotNull(registry.lastRequestCode)

        // Activity stops while file picker is open; result arrives before onStart() locks the app.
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

        // Unlocking afterward must not replay the dropped import.
        compose.runOnIdle { locked = false }
        compose.waitForIdle()
        assertNull("Dropped pre-start import must remain dropped after unlock", remote.tunnel)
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
    }

    @Test
    fun vpnConsentResultIsDroppedWhileLockedAndOnPreStartLock() {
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

        // Result arrives while locked: neither consentResult nor consentUnavailable should apply.
        backend.permitted = true
        compose.runOnIdle { locked = true }
        compose.waitForIdle()
        compose.runOnIdle { registry.dispatchResult(requestCode, ActivityResult(Activity.RESULT_OK, null)) }
        compose.waitForIdle()
        assertTrue("Locked app must not start the tunnel from VPN consent result", backend.ups.isEmpty())
        assertEquals(TunnelStatus.NeedsPermission, remote.status)

        compose.runOnIdle { locked = false }
        compose.waitForIdle()
        assertTrue("Dropped VPN consent result must not apply after unlock", backend.ups.isEmpty())
        assertEquals(TunnelStatus.NeedsPermission, remote.status)

        // Launch again, stop activity, deliver RESULT_CANCELED before onStart() locks the app.
        compose.onNodeWithText("Allow the VPN connection").performClick()
        val secondCode = requireNotNull(registry.lastRequestCode)
        compose.runOnIdle {
            owner.registry.currentState = Lifecycle.State.CREATED
            registry.dispatchResult(secondCode, ActivityResult(Activity.RESULT_CANCELED, null))
            locked = true
            owner.registry.currentState = Lifecycle.State.RESUMED
        }
        compose.waitForIdle()
        compose.runOnIdle { locked = false }
        compose.waitForIdle()
        compose.onNodeWithText("Open Android VPN settings").assertDoesNotExist()
        assertTrue(backend.ups.isEmpty())

        // While unlocked, VPN consent applies normally and starts the tunnel.
        compose.onNodeWithText("Allow the VPN connection").performClick()
        val thirdCode = requireNotNull(registry.lastRequestCode)
        compose.runOnIdle { registry.dispatchResult(thirdCode, ActivityResult(Activity.RESULT_OK, null)) }
        compose.awaitText("Away from home, connected through the tunnel.")
        assertEquals(1, backend.ups.size)
    }
}
