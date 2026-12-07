package com.jtn.frigateviewer.ui

import android.os.Looper
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.tunnel.FakeBackend
import com.jtn.frigateviewer.tunnel.FakeRoute
import com.jtn.frigateviewer.tunnel.Reach
import com.jtn.frigateviewer.tunnel.RemoteAccess
import com.jtn.frigateviewer.tunnel.TunnelStatus
import com.jtn.frigateviewer.waitOnMain
import java.io.File
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicReference
import javax.net.SocketFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import mockwebserver3.junit4.MockWebServerRule
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class RouteSocketCloseTest {
    @get:Rule val server = MockWebServerRule()

    @get:Rule val folder = TemporaryFolder()

    @Test
    fun viewModelClosesTheIdleRouteSocketOffMain() {
        assertSame(Looper.getMainLooper().thread, Thread.currentThread())
        server.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = when (request.url.encodedPath) {
                    "/api/profile" -> """{"username":"viewer","role":"viewer"}"""
                    "/api/fork/app/config" -> """{"cameras":{}}"""
                    "/api/review" -> "[]"
                    "/api/version" -> "0.18.0"
                    "/idle" -> "ok"
                    else -> return MockResponse.Builder().code(404).build()
                }
                return MockResponse.Builder().body(body).build()
            }
        }
        val storeScope = CoroutineScope(Dispatchers.IO)
        val store = testSettingsStore(File(folder.root, "prefs.preferences_pb"), storeScope)
        runBlocking { store.save(ServerSettings(baseUrl = server.server.url("/").toString())) }
        val remote = RemoteAccess(storeScope, store, FakeBackend(), FakeRoute(Reach.DIRECT), "test")
        remote.observations.settled(TunnelStatus.Home)
        val vm = AppViewModel(SavedStateHandle(), store, remoteAccess = remote)
        try {
            waitOnMain("initial session reads") {
                vm.cameras is Remote.Ready && vm.reviews is Remote.Ready && vm.serverVersion is Remote.Ready
            }
            val pool = requireNotNull(vm.session).client.connectionPool
            val closedBy = AtomicReference<Thread>()
            val client = OkHttpClient.Builder().connectionPool(pool).socketFactory(CloseRecordingSockets(closedBy)).build()
            val request = Request.Builder().url(server.server.url("/idle")).build()
            runBlocking(Dispatchers.IO) {
                // A connection from startup could otherwise serve this request without ever using our socket factory.
                pool.evictAll()
                client.newCall(request).execute().use { assertEquals("ok", it.body.string()) }
            }
            assertEquals(1, pool.idleConnectionCount())
            assertNull("The recording socket must still be open at the route change", closedBy.get())
            remote.observations.checking()
            waitOnMain("route eviction closed the idle socket") { closedBy.get() != null && pool.connectionCount() == 0 }
            assertNotSame("Socket.close() ran on the Android main thread", Looper.getMainLooper().thread, closedBy.get())
        } finally {
            vm.viewModelScope.cancel()
            storeScope.cancel()
        }
    }
}

/** OkHttp requests an unconnected socket so it can select the route itself. */
private class CloseRecordingSockets(private val closedBy: AtomicReference<Thread>) : SocketFactory() {
    override fun createSocket(): Socket = object : Socket() {
        override fun close() {
            super.close()
            closedBy.compareAndSet(null, Thread.currentThread())
        }
    }

    override fun createSocket(host: String, port: Int): Socket = error("Expected an unconnected socket")
    override fun createSocket(host: InetAddress, port: Int): Socket = error("Expected an unconnected socket")
    override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket = error("Expected an unconnected socket")
    override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket =
        error("Expected an unconnected socket")
}
