package com.jtn.frigateviewer.ui

import android.os.Looper
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.Session
import com.jtn.frigateviewer.runMainLooper
import com.jtn.frigateviewer.tunnel.FakeBackend
import com.jtn.frigateviewer.tunnel.FakeRoute
import com.jtn.frigateviewer.tunnel.OriginAnswer
import com.jtn.frigateviewer.tunnel.Path
import com.jtn.frigateviewer.tunnel.Reach
import com.jtn.frigateviewer.tunnel.RemoteAccess
import com.jtn.frigateviewer.tunnel.RouteDecision
import com.jtn.frigateviewer.tunnel.TunnelStatus
import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.junit4.MockWebServerRule
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class RouteEvictionTest {
    @get:Rule val server = MockWebServerRule()

    @get:Rule val folder = TemporaryFolder()

    @Test
    fun replacingTheSessionDuringEvictionDiscardsOnlyTheOldRouteCallback() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val store = testSettingsStore(File(folder.root, "prefs.preferences_pb"), scope)
        val remote = RemoteAccess(scope, store, FakeBackend(), FakeRoute(Reach.DIRECT), "test")
        val settings = ServerSettings(baseUrl = server.server.url("/").toString(), username = "first")
        var current = Session(settings)
        val replacement = Session(settings.copy(username = "second"))
        assertSame(current.client.connectionPool, replacement.client.connectionPool)
        val pending = LinkedBlockingQueue<Runnable>()
        val io = Executor { pending.add(it) }.asCoroutineDispatcher()
        val observed = mutableListOf<RouteDecision>()
        try {
            scope.launch {
                remote.observeCameraRoutes({ current }, {}, io) { decision, _ -> observed += decision }
            }
            remote.observations.settled(TunnelStatus.Home)
            runMainLooper()
            assertEquals(1, pending.size)
            current = replacement
            runBlocking(Dispatchers.IO) { pending.remove().run() }
            runMainLooper()
            assertTrue("The previous session's route resumed reads for its replacement", observed.isEmpty())

            remote.observations.settled(TunnelStatus.Home)
            runMainLooper()
            runBlocking(Dispatchers.IO) { pending.remove().run() }
            runMainLooper()
            assertEquals(listOf(remote.routeDecision.value), observed)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun onlyTheLatestRouteRestartsReadsAfterTheIoThreadEvictsIdleConnections() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val store = testSettingsStore(File(folder.root, "prefs.preferences_pb"), scope)
        val remote = RemoteAccess(scope, store, FakeBackend(), FakeRoute(Reach.DIRECT), "test")
        val session = Session(ServerSettings(baseUrl = server.server.url("/").toString()))
        val pool = session.client.also { client ->
            server.server.enqueue(MockResponse.Builder().body("ok").build())
            val request = Request.Builder().url(server.server.url("/")).build()
            runBlocking(Dispatchers.IO) {
                client.connectionPool.evictAll()
                client.newCall(request).execute().use { assertEquals("ok", it.body.string()) }
            }
        }.connectionPool
        val pending = LinkedBlockingQueue<Runnable>()
        val io = Executor { pending.add(it) }.asCoroutineDispatcher()
        val observed = mutableListOf<Pair<RouteDecision, Boolean>>()
        var readsCancelled = false
        try {
            scope.launch {
                remote.observeCameraRoutes({ session }, { readsCancelled = true }, io) { decision, newlyReady ->
                    assertSame(Looper.getMainLooper(), Looper.myLooper())
                    assertEquals(0, pool.connectionCount())
                    observed += decision to newlyReady
                }
            }
            remote.observations.ready(OriginAnswer.VERSION, Path.DIRECT)
            remote.observations.settled(TunnelStatus.Home)
            runMainLooper()
            repeat(10) {
                remote.observations.checking()
                remote.observations.settled(TunnelStatus.Home)
                runMainLooper()
            }
            assertEquals(1, pending.size)
            assertTrue(readsCancelled)
            assertTrue(observed.isEmpty())
            assertEquals(1, pool.idleConnectionCount())
            runBlocking(Dispatchers.IO) {
                assertNotSame(Looper.getMainLooper(), Looper.myLooper())
                pending.remove().run()
                assertEquals(0, pool.connectionCount())
            }
            runMainLooper()
            assertTrue(observed.isEmpty())
            assertEquals(1, pending.size)
            runBlocking(Dispatchers.IO) { pending.remove().run() }
            runMainLooper()
            assertEquals(listOf(remote.routeDecision.value to true), observed)
            assertTrue(pending.isEmpty())
        } finally {
            scope.cancel()
            runBlocking(Dispatchers.IO) { pool.evictAll() }
        }
    }
}
