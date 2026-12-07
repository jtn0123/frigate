package com.jtn.frigateviewer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.TunnelSettings
import com.jtn.frigateviewer.tunnel.FakeBackend
import com.jtn.frigateviewer.tunnel.FakeRoute
import com.jtn.frigateviewer.tunnel.ObservedOutage
import com.jtn.frigateviewer.tunnel.Reach
import com.jtn.frigateviewer.tunnel.RemoteAccess
import com.jtn.frigateviewer.tunnel.tunnelFile
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Golden images for the Remote access Settings card states. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h891dp-xxhdpi")
class RemoteAccessScreenshotTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val temp = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val main = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val store by lazy { testSettingsStore(File(temp.root, "remote.preferences_pb"), scope) }

    @After
    fun tearDown() {
        main.cancel()
        scope.cancel()
    }

    @Test
    fun remoteAccessTunnelOffline() {
        captureCard(
            tunnel = TunnelSettings(tunnelFile(), "home", enabled = true),
            externalVpn = false,
            reach = Reach.NO_NETWORK,
            awaitText = "Keep the tunnel open after leaving: 1 minute",
        )
    }

    @Test
    fun remoteAccessExternalVpnOffline() {
        captureCard(
            tunnel = null,
            externalVpn = true,
            reach = Reach.NO_NETWORK,
            awaitText = "No network connection. The app connects when you are back online.",
        )
    }

    @Test
    fun remoteAccessUnmanagedUnreachable() {
        captureCard(
            tunnel = null,
            externalVpn = false,
            reach = Reach.NOT_DIRECT,
            awaitText = "Frigate is unreachable. Check your VPN connection.",
            afterForeground = { it.outage.reportObserved(ObservedOutage.UNREACHABLE, it.networkGeneration) },
        )
    }

    private fun captureCard(
        tunnel: TunnelSettings?,
        externalVpn: Boolean,
        reach: Reach,
        awaitText: String,
        afterForeground: (RemoteAccess) -> Unit = {},
    ) {
        runBlocking {
            store.save(ServerSettings(baseUrl = "https://frigate.example/"))
            store.saveTunnel(tunnel)
            store.tunnelPreferences.setExternalVpn(externalVpn)
        }
        val remote = RemoteAccess(main, store, FakeBackend(), FakeRoute(reach), "com.jtn.frigateviewer").also { it.start() }
        remote.foreground()
        afterForeground(remote)
        compose.setContent {
            FrigateTheme {
                Surface(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxSize().background(Palette.Chrome).padding(12.dp)) {
                        Column {
                            Group(stringResource(R.string.set_group_remote_access)) {
                                RemoteAccessSettings(remote, onShowLog = {})
                            }
                        }
                    }
                }
            }
        }
        compose.awaitText(awaitText)
        compose.onRoot().captureRoboImage(roborazziOptions = ScreenshotTest.options)
    }
}
