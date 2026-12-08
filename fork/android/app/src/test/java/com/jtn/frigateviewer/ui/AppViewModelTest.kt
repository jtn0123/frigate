package com.jtn.frigateviewer.ui

import androidx.compose.runtime.snapshots.Snapshot
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.awaitValue
import com.jtn.frigateviewer.data.AuthResource
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.MediaFiles
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.ResourceRefused
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.SettingsStore
import com.jtn.frigateviewer.data.TokenCipher
import com.jtn.frigateviewer.data.TunnelSettings
import com.jtn.frigateviewer.data.certificateFingerprint
import com.jtn.frigateviewer.data.markReviewed
import com.jtn.frigateviewer.tunnel.FakeBackend
import com.jtn.frigateviewer.tunnel.FakeRoute
import com.jtn.frigateviewer.tunnel.Reach
import com.jtn.frigateviewer.tunnel.RemoteAccess
import com.jtn.frigateviewer.tunnel.TunnelStatus
import com.jtn.frigateviewer.tunnel.tunnelFile
import java.io.File
import java.io.OutputStream
import java.security.ProviderException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.KeyGenerator
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.SocketEffect
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppViewModelTest : ViewerSessionFixture() {
    @Test
    fun signingInStartsASessionAndSavesTheTokenEncrypted() {
        val vm = viewModel()

        signIn(vm)

        assertEquals("jwt1", store.settings.awaitValue("saved settings").token)
        await("cameras after sign-in") { vm.cameras is Remote.Ready }
        assertEquals("Reuse the verified config", 1, paths.count { it == "/api/fork/app/config" })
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
        hooks["/api/fork/app/config"] = {
            blocked.countDown()
            check(finish.await(5, TimeUnit.SECONDS))
            MockResponse.Builder().code(503).build()
        }
        runBlocking { store.save(ServerSettings(baseUrl = url(), token = "stored")) }
        remote.foreground()
        await("initial route decision") { remote.routeDecision.value.isSettled }
        val vm = viewModel(remoteAccess = remote)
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

        runOnMain { vm.login(url(), "admin", "wrong", selfSignedCert = false, consentKey = com.jtn.frigateviewer.data.OWN_TUNNEL) }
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

        runOnMain { vm.login(url(), "admin", "secret", selfSignedCert = true, consentKey = com.jtn.frigateviewer.data.OWN_TUNNEL) }
        await("trust prompt") { vm.pendingCertificate != null }

        val pending = runOnMain { vm.pendingCertificate }!!
        assertEquals(certificateFingerprint(cert.certificate), pending.fingerprint)
        assertFalse("The password stays out of logs", "secret" in pending.toString())
        assertFalse("No password before trust", "/api/login" in paths)

        runOnMain { vm.trustCertificate() }
        await("session") { vm.session != null }

        assertEquals(certificateFingerprint(cert.certificate), store.settings.awaitValue("saved settings").certificatePin)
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
        assertEquals("", store.settings.awaitValue("saved settings").token)
        assertEquals("The address is kept for signing in again", url(), store.settings.awaitValue("saved settings").baseUrl)
    }

    @Test
    fun signingOutOfAServerWithNoLoginIsKeptAfterARestart() {
        val vm = viewModel()
        runOnMain { vm.login(url(), "", "", selfSignedCert = false) }
        await("no-login sign-in result") { !vm.loggingIn }
        assertNotNull("Initial sign-in: ${vm.loginError}", runOnMain { vm.session })

        runOnMain { vm.logout() }
        await("sign-out") { vm.session == null }
        store.settings.awaitValue("persisted sign-out") { it.signedOut }

        val restarted = viewModel()
        assertNull("Port 5000 needs no login, but the user signed out", runOnMain { restarted.session })

        runOnMain { restarted.login(url(), "", "", selfSignedCert = false) }
        await("second sign-in result") { !restarted.loggingIn }
        assertNotNull("Second sign-in: ${restarted.loginError}", runOnMain { restarted.session })
        assertFalse(store.settings.awaitValue("saved settings").signedOut)
    }

    @Test
    fun signingOutClearsWhatWasCachedFromTheServer() {
        val cleared = AtomicInteger()
        val media = object : MediaFiles {
            override suspend fun savePicture(
                name: String,
                write: suspend (OutputStream) -> Unit,
            ): String = error("Unexpected picture save")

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
        runOnMain { vm.login(url(), "admin", "secret", selfSignedCert = false) }
        await("consent prompt") { vm.pendingHttpLogin != null }
        runOnMain { vm.allowHttpLogin() }
        await("signed in") { vm.session != null }
        assertNull(runOnMain { vm.pendingHttpLogin })
    }

    @Test
    fun aChosenThemeIsSavedAndKeptThroughSigningOut() {
        val vm = viewModel()
        signIn(vm)

        runOnMain { vm.setTheme(AppTheme.EMBER) }
        store.settings.awaitValue("theme saved") { it.theme == "ember" }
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
        store.settings.awaitValue("lock saved") { it.appLock }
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
        val confirmations = AtomicInteger()
        hooks["/api/profile"] = { request ->
            if (request.headers["Cache-Control"] == "no-cache") confirmations.incrementAndGet()
            MockResponse.Builder().code(401).build()
        }
        failing["/api/fork/app/config"] = 401
        failing["/api/review"] = 401
        failing["/api/version"] = 401

        val vm = viewModel()
        await("confirmed profile rejection") { vm.session == null && vm.loginError == uiText(R.string.auth_server_ended) }
        assertEquals("Only the independent profile check can end the session", 1, confirmations.get())

        assertEquals("", store.settings.awaitValue("saved settings").token)
        assertEquals(uiText(R.string.auth_server_ended), runOnMain { vm.loginError })
        assertFalse("Nothing to revoke", "/api/logout" in paths)
        assertNotNull("Stays on the sign-in screen with the address", runOnMain { vm.savedSettings.baseUrl.ifEmpty { null } })
    }

    @Test
    fun anExpiredTokenHasADifferentPersistedReason() {
        val payload = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString("""{"exp":1}""".toByteArray())
        runBlocking { store.save(ServerSettings(baseUrl = url(), username = "admin", token = "header.$payload.signature")) }
        failing["/api/profile"] = 401
        val vm = AppViewModel(
            SavedStateHandle(),
            store,
            trustedRoute = { _, _ -> false },
            elapsed = elapsed,
            isMainThread = { false },
        ).also { viewModels += it }
        await("expiry confirmed") { vm.loginError == uiText(R.string.failure_session_expired) && vm.session == null }
        assertEquals(uiText(R.string.failure_session_expired), viewModel().loginError)
    }

    @Test
    fun aChangedPinnedCertificateStillRequiresExplicitTrust() {
        val cert = HeldCertificate.Builder().addSubjectAlternativeName(server.hostName).build()
        server.useHttps(HandshakeCertificates.Builder().heldCertificate(cert).build().sslSocketFactory())
        runBlocking {
            store.save(ServerSettings(baseUrl = url(), username = "admin", token = "old", selfSignedCert = true, certificatePin = "wrong"))
        }
        val vm = viewModel()
        await("certificate reason") { vm.session == null && vm.loginError == Failure.CertificateChanged.text }
        runOnMain { vm.login(url(), "admin", "secret", selfSignedCert = true, consentKey = com.jtn.frigateviewer.data.OWN_TUNNEL) }
        await("explicit trust required") { vm.pendingCertificate?.changed == true }
        assertFalse("/api/login" in paths)
    }

    @Test
    fun refusedSocketReopensOnceAfterProfileConfirmsTheAccount() {
        val vm = readySession()
        val attempts = AtomicInteger()
        hooks["/ws"] = {
            if (attempts.incrementAndGet() == 1) {
                MockResponse.Builder().code(401).build()
            } else {
                MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {
                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(code, null)
                    }
                }).build()
            }
        }

        val follow = runOnMain { vm.viewModelScope.launch { vm.feed.follow() } }
        try {
            await("feed reopened") { vm.feed.connected }
            assertEquals(2, attempts.get())
            assertEquals(2, paths.count { it == "/api/profile" })
            assertEquals("jwt1", store.settings.awaitValue("saved settings").token)
        } finally {
            runBlocking { follow.cancelAndJoin() }
        }
    }

    @Test
    fun aSocketClosedWith4401VerifiesAndReopens() {
        val vm = readySession()
        val attempts = AtomicInteger()
        hooks["/ws"] = {
            val first = attempts.incrementAndGet() == 1
            MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    if (first) webSocket.close(4401, "test")
                }
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, null)
                }
            }).build()
        }
        val follow = runOnMain { vm.viewModelScope.launch { vm.feed.follow() } }
        try {
            await("second socket") { attempts.get() == 2 && vm.feed.connected }
            assertEquals(2, paths.count { it == "/api/profile" })
        } finally {
            runBlocking { follow.cancelAndJoin() }
        }
    }

    @Test
    fun aRejectedSnapshotAndPlaybackKeepTheSessionAndCommandsAreNeverReplayed() {
        val vm = readySession()
        val session = runOnMain { vm.session!! }
        for ((path, resource) in mapOf(
            "/api/front/latest.jpg" to AuthResource.SNAPSHOT,
            "/vod/front/index.m3u8" to AuthResource.PLAYBACK,
        )) {
            failing[path] = 401
            val request = Request.Builder().url(server.url("$path?secret_query=hidden")).build()
            val failure = runCatching { session.client.newCall(request).execute().close() }.exceptionOrNull()
            assertEquals(resource, (failure as ResourceRefused).resource)
            assertEquals(2, paths.count { it == path })
        }
        failing["/api/reviews/viewed"] = 401
        val failure = runCatching { runBlocking { session.api.markReviewed(listOf("r1")) } }.exceptionOrNull()
        assertEquals(AuthResource.COMMAND, (failure as ResourceRefused).resource)
        assertEquals(1, paths.count { it == "/api/reviews/viewed" })
        assertEquals("jwt1", store.settings.awaitValue("saved settings").token)
        val history = vm.authHistory.entries.joinToString { it.reportText }
        assertTrue("SNAPSHOT 401" in history)
        assertFalse(vm.authHistory.entries.any { "SNAPSHOT 401" in it.text })
        listOf("Cookie", "jwt1", "frigate_token", "secret_query", "hidden", "admin").forEach { assertFalse(it in history) }
    }

    @Test
    fun aDifferentProfileOrAnUnreachableServerKeepsTheTokenUntilRetry() {
        val vm = readySession()
        val session = runOnMain { vm.session!! }
        vm.nav.openCamera("front")
        for (answer in listOf(
            MockResponse.Builder().onResponseStart(SocketEffect.ShutdownConnection).build(),
            MockResponse.Builder().body("""{"username":"other"}""").build(),
            MockResponse.Builder().code(302).addHeader("Location", "/wrong").build(),
        )) {
            hooks["/api/profile"] = { answer }
            runOnMain { vm.sessionRefused(session) }
            await("reconnect state") { vm.authState == AuthState.RECONNECT }
            assertEquals("jwt1", store.settings.awaitValue("saved settings").token)
            assertNotNull(runOnMain { vm.session })
            hooks.remove("/api/profile")
            runOnMain { vm.retryAuth() }
            await("retry confirms session") { vm.authState == AuthState.READY }
        }
        assertFalse("/wrong" in paths)
        assertEquals(listOf(Overlay.CameraDetail("front")), runOnMain { vm.nav.overlays })
    }

    @Test
    fun concurrentRefusalsShareOneProbeAndAStaleTokenRefusalCannotSignOut() {
        val vm = readySession()
        val session = runOnMain { vm.session!! }
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        hooks["/api/profile"] = {
            started.countDown()
            release.await(5, TimeUnit.SECONDS)
            MockResponse.Builder().code(401).build()
        }
        runOnMain { repeat(3) { vm.sessionRefused(session) } }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        runBlocking { store.update { it.copy(token = "renewed") } }
        await("renewal adopted") { vm.session?.token == "renewed" }
        hooks.remove("/api/profile")
        release.countDown()

        await("new credential confirmed") { vm.authState == AuthState.READY }
        assertEquals(3, paths.count { it == "/api/profile" })
        assertEquals("renewed", store.settings.awaitValue("saved settings").token)
    }

    @Test
    fun aTransientKeystoreReadWaitsForUnlockOrTheNextForeground() {
        val db = PreferenceDataStoreFactory.create(scope = storeScope) { File(temp.root, "locked.preferences_pb") }
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        runBlocking {
            SettingsStore(db, TokenCipher { key }, marker).save(ServerSettings(baseUrl = url(), token = "saved", username = "admin"))
        }
        val locked = AtomicBoolean(true)
        val cipher = TokenCipher { if (locked.get()) throw ProviderException("locked") else key }
        val vm = AppViewModel(
            SavedStateHandle(),
            SettingsStore(db, cipher, marker),
            elapsed = elapsed,
            isMainThread = { false },
        ).also { viewModels += it }
        await("retry instead of login") { vm.authState == AuthState.STORAGE_RETRY }
        assertFalse(runOnMain { vm.loaded })
        repeat(4) {
            runOnMain { vm.retryAuth() }
            await("temporary failure") { vm.authState == AuthState.STORAGE_RETRY }
            assertFalse(runOnMain { vm.canReplaceKey })
        }
        runOnMain { vm.replaceSavedSession() }
        assertFalse(runOnMain { vm.loaded })
        locked.set(false)
        runOnMain { vm.foreground(true) }
        await("restored session") { vm.loaded && vm.session?.token == "saved" }
        assertNull(runOnMain { vm.loginError })
    }

    @Test
    fun anUnsavedLoginReportsTheSaveFailure() {
        val db = PreferenceDataStoreFactory.create(scope = storeScope) { File(temp.root, "locked.preferences_pb") }
        val locked = SettingsStore(db, TokenCipher { throw ProviderException("locked") }, marker).also { it.routes = testRoutes }
        val vm = AppViewModel(SavedStateHandle(), locked, elapsed = elapsed, isMainThread = { false }).also {
            viewModels += it
        }
        await("login form") { vm.loaded }
        runOnMain { vm.login(url(), "admin", "secret", false, consentKey = com.jtn.frigateviewer.data.OWN_TUNNEL) }
        await("unsaved session warning") { vm.unsavedSession && vm.session?.token == "jwt1" }
        assertNull(runOnMain { vm.loginError })
        assertFalse(
            SettingsStore(
                db,
                TokenCipher {
                    throw ProviderException("locked")
                },
                marker,
            ).let { it.settings.awaitValue("saved settings").canResume },
        )
    }

    @Test
    fun anOlderCameraFailureCannotReplaceTheNewerList() {
        val vm = readySession()
        val waiting = CountDownLatch(1)
        val finish = CountDownLatch(1)
        hooks["/api/fork/app/config"] = {
            waiting.countDown()
            check(finish.await(5, TimeUnit.SECONDS))
            MockResponse.Builder().code(503).build()
        }
        val old = runOnMain { vm.refreshCameras()!! }
        assertTrue(waiting.await(5, TimeUnit.SECONDS))
        hooks["/api/fork/app/config"] = { json("""{"cameras":{"front":{}}}""") }
        try {
            val newer = runOnMain { vm.refreshCameras()!! }
            runBlocking { newer.join() }
            assertNotNull(runOnMain { vm.cameraByName("front") })
        } finally {
            finish.countDown()
        }
        runBlocking { old.join() }
        assertNotNull(runOnMain { vm.cameraByName("front") })
    }

    @Test
    fun aPendingRouteWaitsAndADecisionFromAnEarlierRouteIsDiscarded() {
        val backend = FakeBackend().apply { answers = false }
        val route = FakeRoute(Reach.NOT_DIRECT)
        val remote = RemoteAccess(storeScope, store, backend, route, "test")
        runBlocking { remote.check().join() }
        val vm = viewModel(remoteAccess = remote)
        signIn(vm)
        await("initial reads") { vm.cameras is Remote.Ready }
        runBlocking { store.saveTunnel(TunnelSettings(tunnelFile(), "test", true)) }
        val initialReads = paths.count { it == "/api/fork/app/config" }
        runOnMain { remote.foreground() }
        await("unsettled tunnel") { remote.status == TunnelStatus.Connecting }
        val session = runOnMain { vm.session!! }
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        hooks["/api/profile"] = {
            started.countDown()
            release.await(5, TimeUnit.SECONDS)
            MockResponse.Builder().code(401).build()
        }
        runOnMain { vm.sessionRefused(session) }
        Snapshot.sendApplyNotifications()
        assertNull(runOnMain { vm.refreshCameras() })
        assertFalse("No probe until routing has finished", started.await(150, TimeUnit.MILLISECONDS))
        assertEquals(initialReads, paths.count { it == "/api/fork/app/config" })
        backend.answers = true
        await("new route settled") { remote.status == TunnelStatus.Connected }
        Snapshot.sendApplyNotifications()
        assertTrue(started.await(5, TimeUnit.SECONDS))
        route.reach = Reach.DIRECT
        runOnMain { remote.check() }
        await("changed route") { remote.status == TunnelStatus.Home }
        bodies["/api/profile"] = """{"username":"admin"}"""
        hooks.remove("/api/profile")
        release.countDown()
        await("old route ignored and new route confirmed") { vm.authState == AuthState.READY }
        assertEquals("jwt1", store.settings.awaitValue("saved settings").token)

        // The prior check is done. A disconnected profile must recover when the route next settles.
        hooks["/api/profile"] = { MockResponse.Builder().code(503).build() }
        runOnMain {
            vm.foreground(true)
            vm.sessionRefused(session)
        }
        await("reconnecting") { vm.authState == AuthState.RECONNECT }
        hooks["/api/profile"] = { MockResponse.Builder().code(401).build() }
        route.reach = Reach.NOT_DIRECT
        runOnMain { remote.check() }
        await("connected again") { remote.status == TunnelStatus.Connected }
        Snapshot.sendApplyNotifications()
        await("settled refusal") { vm.authState == AuthState.READY && vm.session == null }
        assertTrue(vm.authHistory.entries.any { "API ROUTE" in it.reportText })
        assertEquals(uiText(R.string.auth_server_ended), runOnMain { vm.loginError })
    }

    @Test
    fun keepAliveUsesTheShortWindowAndSavesItsRenewalOnlyWhileForeground() {
        bodies["/api/fork/app/config"] = """{"cameras":{},"auth":{"refresh_time":1}}"""
        val vm = readySession()
        val renewed = CountDownLatch(1)
        hooks["/api/profile"] = { req ->
            renewed.countDown()
            assertEquals("no-cache", req.headers["Cache-Control"])
            MockResponse.Builder().addHeader("Set-Cookie", "frigate_token=new; Path=/").body("""{"username":"admin"}""").build()
        }
        assertEquals(600_000L, keepAliveInterval(null))
        assertEquals(600_000L, keepAliveInterval(1800))
        assertEquals(500L, keepAliveInterval(1))
        assertFalse(renewed.await(650, TimeUnit.MILLISECONDS))
        runOnMain { vm.foreground(true) }
        store.settings.awaitValue("foreground renewal persisted") { it.token == "new" }
        runOnMain { vm.foreground(false) }
        val background = CountDownLatch(1)
        hooks["/api/profile"] = {
            background.countDown()
            null
        }
        assertFalse(background.await(650, TimeUnit.MILLISECONDS))
    }

    @Test
    fun aForbiddenRequestFailsWithoutSigningOut() {
        runBlocking { store.save(ServerSettings(baseUrl = url(), username = "viewer", token = "jwt1")) }
        failing["/api/review"] = 403

        val vm = viewModel()
        await("reviews to fail") { vm.reviews is Remote.Failed }

        assertNotNull("Still signed in", runOnMain { vm.session })
        assertEquals("jwt1", store.settings.awaitValue("saved settings").token)
        assertEquals(Failure.Forbidden, (runOnMain { vm.reviews } as Remote.Failed).failure)
    }

    @Test
    fun onlyTheCamerasTheAccountMaySeeAreListed() {
        runBlocking { store.save(ServerSettings(baseUrl = url(), username = "viewer", token = "jwt1")) }
        bodies["/api/fork/app/config"] = """{"cameras": {"front": {}, "back": {}, "garage": {}}}"""
        bodies["/api/profile"] = """{"username": "viewer", "role": "family", "allowed_cameras": ["front", "garage"]}"""

        val vm = viewModel()
        await("cameras") { vm.cameras is Remote.Ready }

        assertEquals(listOf("front", "garage"), (runOnMain { vm.cameras } as Remote.Ready).value.map { it.name })
    }

    @Test
    fun theProfileIsReadOnceASessionForTheCamerasAndTheControls() {
        runBlocking { store.save(ServerSettings(baseUrl = url(), username = "admin", token = "jwt1")) }
        bodies["/api/fork/app/config"] = """{"cameras": {"front": {}, "back": {}}}"""
        bodies["/api/profile"] = """{"username": "admin", "role": "admin", "allowed_cameras": ["front", "side"]}"""

        val vm = viewModel()
        await("cameras and role") { vm.cameras is Remote.Ready && vm.controls.isAdmin }
        val firstRefresh = runOnMain { requireNotNull(vm.refreshCameras()) }
        runBlocking { firstRefresh.join() }
        // Change the response only after the preceding refresh has consumed its own fixture.
        bodies["/api/fork/app/config"] = """{"cameras": {"front": {}, "back": {}, "side": {}}}"""
        runOnMain { vm.refreshCameras() }
        await("the last refresh") { (vm.cameras as? Remote.Ready)?.value?.map { it.name } == listOf("front", "side") }

        assertEquals("Read once, not per refresh or for the controls", 1, paths.count { it == "/api/profile" })
        assertEquals(3, paths.count { it == "/api/fork/app/config" })
    }

    @Test
    fun aProfileThatCouldNotBeReachedIsReadAgainOnTheNextRefresh() {
        runBlocking { store.save(ServerSettings(baseUrl = url(), username = "admin", token = "jwt1")) }
        bodies["/api/fork/app/config"] = """{"cameras": {"front": {}, "back": {}}}"""
        bodies["/api/profile"] = """{"username": "admin", "role": "admin", "allowed_cameras": ["front"]}"""
        val unreachable = AtomicBoolean(true)
        hooks["/api/profile"] = {
            if (unreachable.get()) MockResponse.Builder().onResponseStart(SocketEffect.ShutdownConnection).build() else null
        }

        val vm = viewModel()
        await("first camera load fails without a profile") { vm.cameras is Remote.Failed }
        assertNull(runOnMain { vm.cameraByName("back") })
        assertNull(runOnMain { vm.cameraStatus.cachedAt })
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
        assertEquals("jwt1", store.settings.awaitValue("saved settings").token)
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
        store.settings.awaitValue("the preference to be saved") { it.gridColumns == 2 }

        assertEquals("A preference does not put the old token back", "jwt2", store.settings.awaitValue("saved settings").token)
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
