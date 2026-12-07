package com.jtn.frigateviewer.ui

import androidx.compose.runtime.snapshots.Snapshot
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.jtn.frigateviewer.awaitValue
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.tunnel.FakeBackend
import com.jtn.frigateviewer.tunnel.FakeRoute
import com.jtn.frigateviewer.tunnel.Reach
import com.jtn.frigateviewer.tunnel.RemoteAccess
import com.jtn.frigateviewer.waitUntil
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import mockwebserver3.junit4.MockWebServerRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class RouteReplayTest {
    @get:Rule val temp = TemporaryFolder()

    @get:Rule val serverRule = MockWebServerRule()

    @Test
    fun readyRouteReissuesPendingConfigAndProfileOnceAndIgnoresOldUnauthorizedReads() {
        val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        Dispatchers.setMain(main)
        val scope = CoroutineScope(main + SupervisorJob())
        val release = CountDownLatch(1)
        val pending = CountDownLatch(2)
        val finished = CountDownLatch(2)
        val calls = ConcurrentHashMap<String, Int>()
        var model: AppViewModel? = null
        try {
            val server = serverRule.server
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.url.encodedPath
                    val count = calls.merge(path, 1, Int::plus)
                    if (path in setOf("/api/profile", "/api/fork/app/config") && count == 1) {
                        pending.countDown()
                        check(release.await(15, TimeUnit.SECONDS))
                        finished.countDown()
                        return MockResponse.Builder().code(401).build()
                    }
                    val body = when (path) {
                        "/api/fork/app/config" -> """{"cameras":{"front":{},"other":{}}}"""
                        "/api/profile" -> """{"username":"viewer","role":"viewer","allowed_cameras":["front"]}"""
                        "/api/review" -> "[]"
                        else -> "0.18.0"
                    }
                    return MockResponse.Builder().body(body).build()
                }
            }
            val store = testSettingsStore(File(temp.root, "prefs.preferences_pb"), scope)
            val route = FakeRoute(Reach.NOT_DIRECT, true)
            val remote = RemoteAccess(scope, store, FakeBackend(), route, "test.app")
            val vm = runBlocking(main) {
                store.save(ServerSettings(baseUrl = server.url("/").toString(), token = "test-session"))
                store.tunnelPreferences.setExternalVpn(true)
                remote.foreground()
                remote.check().join()
                AppViewModel(
                    SavedStateHandle(),
                    store,
                    remoteAccess = remote,
                    elapsed = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) },
                    isMainThread = { false },
                )
            }
            model = vm
            assertTrue(pending.await(5, TimeUnit.SECONDS))
            runBlocking(main) {
                repeat(3) { vm.refreshCameras() }
                route.reach = Reach.DIRECT
                remote.check()
            }
            waitUntil("new route camera permissions", between = Snapshot::sendApplyNotifications) {
                runBlocking(main) { (vm.cameras as? Remote.Ready)?.value?.map { it.name } == listOf("front") }
            }
            release.countDown()
            assertTrue(finished.await(5, TimeUnit.SECONDS))
            assertNotNull(runBlocking(main) { vm.session })
            assertEquals("test-session", store.settings.awaitValue("saved settings").token)
            assertEquals(2, calls["/api/profile"])
            assertEquals(2, calls["/api/fork/app/config"])
        } finally {
            release.countDown()
            runBlocking {
                model?.viewModelScope?.coroutineContext?.job?.cancelAndJoin()
                scope.coroutineContext.job.cancelAndJoin()
            }
            Dispatchers.resetMain()
            main.close()
        }
    }
}
