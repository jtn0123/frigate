package com.jtn.frigateviewer.ui

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.jtn.frigateviewer.data.MediaFiles
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.ReviewItem
import com.jtn.frigateviewer.data.SettingsStore
import com.jtn.frigateviewer.tunnel.RemoteAccess
import com.jtn.frigateviewer.waitUntil
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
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
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import mockwebserver3.junit4.MockWebServerRule
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.rules.TemporaryFolder

/** Sign-in, sign-out and navigation as the screens drive them, against a fake Frigate. */
@OptIn(ExperimentalCoroutinesApi::class)
abstract class ViewerSessionFixture {
    @get:Rule val serverRule = MockWebServerRule()

    @get:Rule val temp = TemporaryFolder()
    protected val server: MockWebServer get() = serverRule.server

    protected val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    protected val storeScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    protected lateinit var file: File
    protected val marker by lazy { testSessionMarker(temp.newFolder(), storeScope) }
    protected lateinit var store: SettingsStore

    /** Paths requested, in order; read while the app is still making requests. */
    protected val paths = CopyOnWriteArrayList<String>()

    /** The Cookie header of each request, in the same order. */
    protected val cookies = CopyOnWriteArrayList<String>()

    /** Status per path, for the responses that should fail. */
    protected val failing = mutableMapOf<String, Int>()

    /** Body per path, in place of the default answer. */
    protected val bodies = mutableMapOf<String, String>()

    /** Answers per path that come before all others; null falls through to them. */
    protected val hooks = ConcurrentHashMap<String, (RecordedRequest) -> MockResponse?>()

    protected val item =
        ReviewItem(id = "r1", camera = "driveway", startTime = 1.0, endTime = 2.0, severity = "alert", thumbPath = "/t.webp")

    @Before
    fun setUp() {
        Dispatchers.setMain(main)
        file = File(temp.root, "server.preferences_pb")
        store = testSettingsStore(file, storeScope)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                cookies += request.headers["Cookie"].orEmpty()
                paths += path
                return hooks[path]?.let { hook -> hook(request) }
                    ?: failing[path]?.let { MockResponse.Builder().code(it).build() }
                    ?: bodies[path]?.let { MockResponse.Builder().body(it).build() }
                    ?: defaultAnswer(path)
            }

            private fun defaultAnswer(path: String): MockResponse = when (path) {
                "/api/login" -> MockResponse.Builder().addHeader("Set-Cookie", "frigate_token=jwt1; Path=/").body("{}").build()
                "/api/fork/app/config" -> MockResponse.Builder().body("""{"cameras": {}}""").build()
                "/api/review" -> MockResponse.Builder().body("[]").build()
                "/api/profile" -> MockResponse.Builder().body("""{"username":"admin"}""").build()
                "/api/version" -> MockResponse.Builder().body("0.17.0").build()
                else -> MockResponse.Builder().code(200).body("{}").build()
            }
        }
    }

    /** View models made by the test, whose work must stop before the main dispatcher goes. */
    protected val viewModels = mutableListOf<AppViewModel>()

    @After
    fun tearDown() {
        runBlocking {
            viewModels.forEach { it.viewModelScope.coroutineContext.job.cancelAndJoin() }
            storeScope.coroutineContext.job.cancelAndJoin()
        }
        Dispatchers.resetMain()
        main.close()
    }

    protected fun url() = server.url("/").toString()

    protected val elapsed = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) }

    protected fun viewModel(
        saved: SavedStateHandle = SavedStateHandle(),
        media: MediaFiles? = null,
        remoteAccess: RemoteAccess? = null,
        isMainThread: () -> Boolean = { false },
    ) = AppViewModel(
        saved,
        store,
        media = media,
        remoteAccess = remoteAccess,
        elapsed = elapsed,
        isMainThread = isMainThread,
    ).also { vm ->
        viewModels += vm
        await("settings load") { vm.loaded }
    }

    /** Waits for the app's background work to reach [condition]. */
    protected fun await(what: String, condition: () -> Boolean) = waitUntil(what) { runOnMain(condition) }

    protected fun <T> runOnMain(block: () -> T): T = runBlocking(main) { block() }

    protected fun signIn(vm: AppViewModel) {
        runOnMain { vm.login(url(), "admin", "secret", selfSignedCert = false, consentKey = com.jtn.frigateviewer.data.OWN_TUNNEL) }
        await("session") { vm.session != null }
    }

    protected fun readySession(): AppViewModel {
        bodies["/api/profile"] = """{"username":"admin","role":"admin"}"""
        val vm = viewModel()
        signIn(vm)
        await("startup reads") { vm.cameras is Remote.Ready && vm.serverVersion is Remote.Ready && vm.reviews is Remote.Ready }
        return vm
    }
}
