package com.jtn.frigateviewer.tunnel

import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.SettingsStore
import com.jtn.frigateviewer.data.TunnelSettings
import com.jtn.frigateviewer.ui.testSettingsStore
import java.io.File
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import org.junit.Rule
import org.junit.rules.TemporaryFolder

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
abstract class RemoteAccessFixture {
    @get:Rule val temp = TemporaryFolder()

    private var made: SettingsStore? = null

    /** The store on the test's dispatcher, reads included, closed with the test's background scope. */
    protected val TestScope.store: SettingsStore
        get() = made ?: testSettingsStore(
            File(temp.root, "server.preferences_pb"),
            backgroundScope,
            StandardTestDispatcher(testScheduler),
        ).also { made = it }
    internal val backend = FakeBackend()
    internal val route = FakeRoute(Reach.NOT_DIRECT)

    protected suspend fun TestScope.remote(
        tunnel: TunnelSettings? = TunnelSettings(
            tunnelFile(),
            "home",
            enabled = true,
        ),
        idleMs: Long = 60_000,
        handshakeMs: Long = 15_000,
        reportMs: Long = 5_000,
    ): RemoteAccess {
        store.save(ServerSettings(baseUrl = "http://192.168.1.20:5000/"))
        store.saveTunnel(tunnel)
        // The log and the wait for an answer both on virtual time.
        val clock = { testScheduler.currentTime }
        val wallClock = { FIXED_HANDSHAKE_MS + testScheduler.currentTime }
        backend.handshakeClock = wallClock
        return RemoteAccess(
            backgroundScope,
            store,
            backend,
            route,
            "com.jtn.frigateviewer",
            idleMs,
            handshakeMs,
            reportMs,
            log = TunnelLog(clock = clock),
            clock = clock,
            wallClock = wallClock,
        ).also { it.start() }
    }
}
