package com.jtn.frigateviewer.ui

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.MediaFiles
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.ReviewItem
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.SettingsStore
import com.jtn.frigateviewer.data.certificateFingerprint
import com.jtn.frigateviewer.waitUntil
import java.io.File
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import mockwebserver3.junit4.MockWebServerRule
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Sign-in, sign-out and navigation as the screens drive them, against a fake Frigate. */
@OptIn(ExperimentalCoroutinesApi::class)
class AppViewModelTest {
    @get:Rule val serverRule = MockWebServerRule()

    @get:Rule val temp = TemporaryFolder()
    private val server: MockWebServer get() = serverRule.server

    private val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val storeScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private lateinit var file: File
    private lateinit var store: SettingsStore

    /** Paths requested, in order; read while the app is still making requests. */
    private val paths = CopyOnWriteArrayList<String>()

    /** The Cookie header of each request, in the same order. */
    private val cookies = CopyOnWriteArrayList<String>()

    /** Status per path, for the responses that should fail. */
    private val failing = mutableMapOf<String, Int>()

    /** Body per path, in place of the default answer. */
    private val bodies = mutableMapOf<String, String>()

    /** Answers per path that come before all others; null falls through to them. */
    private val hooks = ConcurrentHashMap<String, (RecordedRequest) -> MockResponse?>()

    private val item = ReviewItem(id = "r1", camera = "driveway", startTime = 1.0, endTime = 2.0, severity = "alert", thumbPath = "/t.webp")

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
                "/api/config" -> MockResponse.Builder().body("""{"cameras": {}}""").build()
                "/api/review" -> MockResponse.Builder().body("[]").build()
                "/api/version" -> MockResponse.Builder().body("0.17.0").build()
                else -> MockResponse.Builder().code(200).body("{}").build()
            }
        }
    }

    /** View models made by the test, whose work must stop before the main dispatcher goes. */
    private val viewModels = mutableListOf<AppViewModel>()

    @After
    fun tearDown() {
        runBlocking { viewModels.forEach { it.viewModelScope.coroutineContext.job.cancelAndJoin() } }
        Dispatchers.resetMain()
        main.close()
        storeScope.cancel()
    }

    private fun url() = server.url("/").toString()

    private fun viewModel(saved: SavedStateHandle = SavedStateHandle(), media: MediaFiles? = null) = AppViewModel(
        saved,
        store,
        media = media,
        elapsed = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) },
    ).also { vm ->
        viewModels += vm
        await("settings load") { vm.loaded }
    }

    /** Waits for the app's background work to reach [condition]. */
    private fun await(what: String, condition: () -> Boolean) = waitUntil(what) { runOnMain(condition) }

    private fun <T> runOnMain(block: () -> T): T = runBlocking(main) { block() }

    private fun signIn(vm: AppViewModel) {
        runOnMain { vm.login(url(), "admin", "secret", selfSignedCert = false) }
        await("session") { vm.session != null }
    }

    @Test
    fun signingInStartsASessionAndSavesTheTokenEncrypted() {
        val vm = viewModel()

        signIn(vm)

        assertEquals("jwt1", runBlocking { store.settings.first() }.token)
        assertTrue("Stored encrypted", file.readBytes().decodeToString().contains("v1:"))
        assertFalse("Not stored in plain text", file.readBytes().decodeToString().contains("jwt1"))
    }

    @Test
    fun cameraFailureIsPublishedWhenGenerationMovesButNeverBecomesReady() {
        val remote = com.jtn.frigateviewer.tunnel.RemoteAccess(
            storeScope,
            store,
            com.jtn.frigateviewer.tunnel.FakeBackend(),
            com.jtn.frigateviewer.tunnel.FakeRoute(com.jtn.frigateviewer.tunnel.Reach.NO_NETWORK),
            "test.app",
        )
        val blocked = CountDownLatch(1)
        val finish = CountDownLatch(1)
        hooks["/api/config"] = {
            blocked.countDown()
            check(finish.await(5, TimeUnit.SECONDS))
            MockResponse.Builder().code(503).build()
        }
        runBlocking { store.save(ServerSettings(baseUrl = url(), token = "stored")) }
        val vm = runOnMain {
            AppViewModel(SavedStateHandle(), store, remoteAccess = remote, elapsed = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) })
        }
        viewModels += vm
        await("settings") { vm.loaded }
        try {
            assertTrue(blocked.await(5, TimeUnit.SECONDS))
            runOnMain { remote.observations.invalidate() }
        } finally {
            finish.countDown()
        }
        await("camera failure") { vm.cameras is Remote.Failed }
        assertFalse(remote.routeReady)
    }

    @Test
    fun aWrongPasswordSaysSo() {
        failing["/api/login"] = 401
        val vm = viewModel()

        runOnMain { vm.login(url(), "admin", "wrong", selfSignedCert = false) }
        await("login to finish") { !vm.loggingIn }

        assertEquals(uiText(R.string.login_wrong_password), runOnMain { vm.loginError })
        assertNull(runOnMain { vm.session })
    }

    @Test
    fun aPasswordIsNotSentOverHttpToAPublicAddress() {
        val vm = viewModel()

        runOnMain { vm.login("http://example.com:5000", "admin", "secret", selfSignedCert = false) }
        await("login to finish") { !vm.loggingIn }

        assertEquals(uiText(R.string.login_insecure_http, "example.com"), runOnMain { vm.loginError })
        assertTrue("Nothing reached a server", paths.isEmpty())
    }

    @Test
    fun aSelfSignedCertificateIsTrustedBeforeThePasswordIsSent() {
        val cert = HeldCertificate.Builder().addSubjectAlternativeName(server.hostName).build()
        server.useHttps(HandshakeCertificates.Builder().heldCertificate(cert).build().sslSocketFactory())
        val vm = viewModel()

        runOnMain { vm.login(url(), "admin", "secret", selfSignedCert = true) }
        await("trust prompt") { vm.pendingCertificate != null }

        val pending = runOnMain { vm.pendingCertificate }!!
        assertEquals(certificateFingerprint(cert.certificate), pending.fingerprint)
        assertFalse("The password stays out of logs", "secret" in pending.toString())
        assertFalse("No password before trust", "/api/login" in paths)

        runOnMain { vm.trustCertificate() }
        await("session") { vm.session != null }

        assertEquals(certificateFingerprint(cert.certificate), runBlocking { store.settings.first() }.certificatePin)
    }

    @Test
    fun signingOutClearsTheTokenAndOpenScreens() {
        val vm = viewModel()
        signIn(vm)
        runOnMain {
            vm.nav.tab = Tab.REVIEW
            vm.openEvent(item)
        }

        runOnMain { vm.logout() }
        await("sign-out") { vm.session == null }
        await("the server to end the session") { "/api/logout" in paths }

        assertEquals(emptyList<Overlay>(), runOnMain { vm.nav.overlays })
        assertEquals(Tab.CAMERAS, runOnMain { vm.nav.tab })
        assertEquals("", runBlocking { store.settings.first() }.token)
        assertEquals("The address is kept for signing in again", url(), runBlocking { store.settings.first() }.baseUrl)
    }

    @Test
    fun signingOutOfAServerWithNoLoginIsKeptAfterARestart() {
        val vm = viewModel()
        runOnMain { vm.login(url(), "", "", selfSignedCert = false) }
        await("session") { vm.session != null }

        runOnMain { vm.logout() }
        await("sign-out") { vm.session == null && runBlocking { store.settings.first() }.signedOut }

        val restarted = viewModel()
        assertNull("Port 5000 needs no login, but the user signed out", runOnMain { restarted.session })

        runOnMain { restarted.login(url(), "", "", selfSignedCert = false) }
        await("signed in again") { restarted.session != null }
        assertFalse(runBlocking { store.settings.first() }.signedOut)
    }

    @Test
    fun signingOutClearsWhatWasCachedFromTheServer() {
        val cleared = AtomicInteger()
        val media = object : MediaFiles {
            override suspend fun saveVideo(name: String, write: suspend (OutputStream) -> Unit) = ""

            override suspend fun shareable(name: String, bytes: ByteArray) = ""

            override suspend fun clearCaches() {
                cleared.incrementAndGet()
            }
        }
        val vm = viewModel(media = media)
        signIn(vm)
        assertEquals(0, cleared.get())

        runOnMain { vm.logout() }
        await("caches cleared") { cleared.get() == 1 }
    }

    @Test
    fun aPasswordOverHttpToATailscaleAddressWaitsForConsent() {
        val vm = viewModel()

        runOnMain { vm.login("http://100.101.102.103:5000", "admin", "secret", selfSignedCert = false) }
        await("consent prompt") { vm.pendingHttpLogin != null }

        val pending = runOnMain { vm.pendingHttpLogin }!!
        assertEquals("100.101.102.103", pending.host)
        assertFalse("The password stays out of logs", "secret" in pending.toString())
        assertNull(runOnMain { vm.loginError })
        assertTrue("Nothing reached a server", paths.isEmpty())

        runOnMain { vm.rejectHttpLogin() }
        assertNull(runOnMain { vm.pendingHttpLogin })
        assertFalse(runOnMain { vm.loggingIn })
    }

    @Test
    fun consentToPlainHttpGoesOnSigningIn() {
        val vm = viewModel()
        runOnMain { vm.login("http://100.101.102.103:5000", "admin", "secret", selfSignedCert = false) }
        await("consent prompt") { vm.pendingHttpLogin != null }

        runOnMain { vm.allowHttpLogin() }

        // It goes on to the server (which a test cannot reach), rather than asking again or refusing.
        assertNull(runOnMain { vm.pendingHttpLogin })
        assertTrue(runOnMain { vm.loggingIn || vm.loginError != uiText(R.string.login_insecure_http, "100.101.102.103") })
    }

    @Test
    fun aChosenThemeIsSavedAndKeptThroughSigningOut() {
        val vm = viewModel()
        signIn(vm)

        runOnMain { vm.setTheme(AppTheme.EMBER) }
        await("theme saved") { runBlocking { store.settings.first() }.theme == "ember" }
        runOnMain { vm.logout() }
        await("sign-out") { vm.session == null }

        assertEquals(AppTheme.EMBER, runOnMain { vm.theme })
        val restarted = viewModel()
        assertEquals(AppTheme.EMBER, runOnMain { restarted.theme })
    }

    @Test
    fun theLockSettingIsSavedAndKeptThroughSigningOut() {
        val vm = viewModel()
        signIn(vm)

        runOnMain { vm.setAppLock(true) }
        await("lock saved") { runBlocking { store.settings.first() }.appLock }
        runOnMain { vm.logout() }
        await("sign-out") { vm.session == null }

        assertTrue(runOnMain { vm.appLock })
        val restarted = viewModel()
        assertTrue(runOnMain { restarted.appLock && restarted.lock.locked })
    }

    @Test
    fun backClosesTheTopScreenAndOlderNewerReplaceTheEvent() {
        val vm = viewModel()
        signIn(vm)
        val newer = item.copy(id = "r2")
        runOnMain {
            vm.nav.openCamera("driveway")
            vm.openEvent(item)
            vm.showEvent(newer)
        }

        assertEquals(listOf(Overlay.CameraDetail("driveway"), Overlay.Event("r2")), runOnMain { vm.nav.overlays })
        assertTrue(runOnMain { vm.nav.back() })
        assertEquals(listOf(Overlay.CameraDetail("driveway")), runOnMain { vm.nav.overlays })
        assertTrue(runOnMain { vm.nav.back() })
        assertFalse("Nothing left to close", runOnMain { vm.nav.back() })
    }

    @Test
    fun openScreensAreRestoredAfterAndroidStopsTheApp() {
        val saved = SavedStateHandle()
        val first = viewModel(saved)
        signIn(first)
        runOnMain {
            first.nav.tab = Tab.REVIEW
            first.openEvent(item)
        }

        val restored = viewModel(saved)

        assertEquals(Tab.REVIEW, runOnMain { restored.nav.tab })
        assertEquals(listOf(Overlay.Event("r1")), runOnMain { restored.nav.overlays })
    }

    @Test
    fun aRejectedTokenSignsOut() {
        runBlocking { store.save(ServerSettings(baseUrl = url(), username = "admin", token = "revoked")) }
        failing["/api/config"] = 401
        failing["/api/review"] = 401
        failing["/api/version"] = 401

        // A refused sibling can cancel config before it reaches the server. Let the
        // config request that this scenario checks arrive before returning those replies.
        val configSeen = CountDownLatch(1)
        hooks["/api/config"] = {
            configSeen.countDown()
            null
        }
        for (path in listOf("/api/profile", "/api/review", "/api/version")) {
            hooks[path] = {
                check(configSeen.await(5, TimeUnit.SECONDS))
                null
            }
        }

        val vm = viewModel()
        await("sign-out") { vm.session == null && "/api/config" in paths }

        assertEquals("", runBlocking { store.settings.first() }.token)
        assertFalse("Nothing to revoke", "/api/logout" in paths)
        assertNotNull("Stays on the sign-in screen with the address", runOnMain { vm.savedSettings.baseUrl.ifEmpty { null } })
    }

    @Test
    fun aForbiddenRequestFailsWithoutSigningOut() {
        runBlocking { store.save(ServerSettings(baseUrl = url(), username = "viewer", token = "jwt1")) }
        failing["/api/review"] = 403

        val vm = viewModel()
        await("reviews to fail") { vm.reviews is Remote.Failed }

        assertNotNull("Still signed in", runOnMain { vm.session })
        assertEquals("jwt1", runBlocking { store.settings.first() }.token)
        assertEquals(Failure.Forbidden, (runOnMain { vm.reviews } as Remote.Failed).failure)
    }

    @Test
    fun onlyTheCamerasTheAccountMaySeeAreListed() {
        runBlocking { store.save(ServerSettings(baseUrl = url(), username = "viewer", token = "jwt1")) }
        bodies["/api/config"] = """{"cameras": {"front": {}, "back": {}, "garage": {}}}"""
        bodies["/api/profile"] = """{"username": "viewer", "role": "family", "allowed_cameras": ["front", "garage"]}"""

        val vm = viewModel()
        await("cameras") { vm.cameras is Remote.Ready }

        assertEquals(listOf("front", "garage"), (runOnMain { vm.cameras } as Remote.Ready).value.map { it.name })
    }

    @Test
    fun theProfileIsReadOnceASessionForTheCamerasAndTheControls() {
        runBlocking { store.save(ServerSettings(baseUrl = url(), username = "admin", token = "jwt1")) }
        bodies["/api/config"] = """{"cameras": {"front": {}, "back": {}}}"""
        bodies["/api/profile"] = """{"username": "admin", "role": "admin", "allowed_cameras": ["front", "side"]}"""

        val vm = viewModel()
        await("cameras and role") { vm.cameras is Remote.Ready && vm.controls.isAdmin }
        runOnMain { vm.refreshCameras() }
        // A camera added to the config shows once the second refresh has filtered it.
        bodies["/api/config"] = """{"cameras": {"front": {}, "back": {}, "side": {}}}"""
        runOnMain { vm.refreshCameras() }
        await("the last refresh") { (vm.cameras as? Remote.Ready)?.value?.map { it.name } == listOf("front", "side") }

        assertEquals("Read once, not per refresh or for the controls", 1, paths.count { it == "/api/profile" })
        assertEquals(3, paths.count { it == "/api/config" })
    }

    @Test
    fun aProfileThatCouldNotBeReachedIsReadAgainOnTheNextRefresh() {
        runBlocking { store.save(ServerSettings(baseUrl = url(), username = "admin", token = "jwt1")) }
        bodies["/api/config"] = """{"cameras": {"front": {}, "back": {}}}"""
        bodies["/api/profile"] = """{"username": "admin", "role": "admin", "allowed_cameras": ["front"]}"""
        val unreachable = AtomicBoolean(true)
        hooks["/api/profile"] = {
            if (unreachable.get()) MockResponse.Builder().onResponseStart(SocketEffect.ShutdownConnection).build() else null
        }

        val vm = viewModel()
        await("cameras") { vm.cameras is Remote.Ready }
        val listed = (runOnMain { vm.cameras } as Remote.Ready).value.map { it.name }
        assertEquals("Nothing hidden without a profile", setOf("front", "back"), listed.toSet())
        assertFalse(runOnMain { vm.controls.isAdmin })
        assertNotNull("Still signed in", runOnMain { vm.session })

        unreachable.set(false)
        runOnMain { vm.refreshCameras() }
        await("the profile read again") { (vm.cameras as? Remote.Ready)?.value?.map { it.name } == listOf("front") && vm.controls.isAdmin }
    }

    /** The first [path] request waits for [release] and is then refused as signed out. */
    private fun holdFirstThenRefuse(path: String, release: CountDownLatch) {
        val first = AtomicBoolean(true)
        hooks[path] = {
            if (first.getAndSet(false)) {
                release.await(5, TimeUnit.SECONDS)
                MockResponse.Builder().code(401).build()
            } else {
                null
            }
        }
    }

    @Test
    fun aRequestLeftFromAnEndedSessionCannotEndTheNextOne() {
        val release = CountDownLatch(1)
        holdFirstThenRefuse("/api/review", release)
        val vm = viewModel()
        signIn(vm)
        await("the first session's reviews to be asked for") { "/api/review" in paths }
        val first = runOnMain { vm.session!! }

        runOnMain { vm.logout() }
        await("sign-out") { vm.session == null }
        signIn(vm)
        val second = runOnMain { vm.session }
        release.countDown()
        // The held request is over, refused or cancelled, and what it set off on the main thread has run.
        await("the first session's requests to end") { first.client.dispatcher.runningCallsCount() == 0 }
        runOnMain {}

        assertTrue("The new session is kept", runOnMain { vm.session } === second)
        assertNull(runOnMain { vm.loginError })
        assertEquals("jwt1", runBlocking { store.settings.first() }.token)
    }

    @Test
    fun aTokenTheWidgetRenewedIsUsedAndNotOverwritten() {
        runBlocking { store.save(ServerSettings(baseUrl = url(), username = "admin", token = "jwt1")) }
        val vm = viewModel()
        await("session") { vm.session != null }

        // The widget renewed the token and saved it while the app was running.
        runBlocking { store.update { it.copy(token = "jwt2") } }
        await("the app to take it up") { vm.session?.token == "jwt2" }
        runOnMain { vm.toggleGridColumns() }
        await("the preference to be saved") { runBlocking { store.settings.first() }.gridColumns == 2 }

        assertEquals("A preference does not put the old token back", "jwt2", runBlocking { store.settings.first() }.token)
        val before = paths.size
        runOnMain { vm.refreshCameras() }
        await("a request") { paths.size > before }
        assertEquals("frigate_token=jwt2", cookies[before])
    }

    @Test
    fun anEventOpenedFromSearchIsFetchedWhenItsScreenIsRestored() {
        runBlocking { store.save(ServerSettings(baseUrl = url(), username = "admin", token = "jwt1")) }
        bodies["/api/review/old1"] =
            """{"id": "old1", "camera": "front", "start_time": 1000, "end_time": 1010, "severity": "alert", "thumb_path": "t.webp"}"""
        val saved = SavedStateHandle(mapOf("overlays" to encodeOverlays(listOf(Overlay.Event("old1")))))

        val vm = viewModel(saved)
        await("the event") { vm.reviewById("old1") != null }

        assertEquals("front", runOnMain { vm.reviewById("old1") }!!.camera)
        assertTrue(runOnMain { vm.restoringEvents }.isEmpty())
    }
}
