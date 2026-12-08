package com.jtn.frigateviewer.ui

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.SavedStateHandle
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.awaitValue
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.SettingsStore
import com.jtn.frigateviewer.data.TokenCipher
import com.jtn.frigateviewer.data.TunnelSettings
import com.jtn.frigateviewer.runWithDeadline
import java.io.File
import java.io.IOException
import java.security.ProviderException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.KeyGenerator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.SocketEffect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionRecoveryTest : ViewerSessionFixture() {
    @Test
    fun untrustedHttpRefusalOffersAnotherSignInOrRetry() {
        runBlocking { store.save(ServerSettings(baseUrl = url(), username = "admin", token = "valid")) }
        failing["/api/profile"] = 401
        val vm = AppViewModel(
            SavedStateHandle(),
            store,
            trustedRoute = { _, _ -> false },
            elapsed = elapsed,
            isMainThread = { false },
        ).also { viewModels += it }
        await("ask before clearing") { vm.authState == AuthState.REFUSED }
        assertEquals("valid", store.settings.awaitValue("saved settings").token)
        failing.remove("/api/profile")
        bodies["/api/profile"] = """{"username":"admin"}"""
        runOnMain { vm.retryAuth() }
        await("retry succeeded") { vm.authState == AuthState.READY && vm.session != null }
        runOnMain { vm.leaveReconnectingSession() }
        await("explicit sign-in choice") { vm.session == null }
        assertTrue(store.settings.awaitValue("saved settings").signedOut)
    }

    @Test
    fun foregroundAndBackoffEachRecoverAnUnreachableSession() {
        val vm = readySession()
        for (trigger in listOf("FOREGROUND", "BACKOFF")) {
            hooks["/api/profile"] = { MockResponse.Builder().code(503).build() }
            runOnMain { vm.sessionRefused(vm.session!!) }
            await("awaiting reconnection") { vm.authState == AuthState.RECONNECT }
            hooks.remove("/api/profile")
            if (trigger == "FOREGROUND") runOnMain { vm.foreground(true) }
            await("automatic recovery") { vm.authState == AuthState.READY && vm.session != null }
            assertTrue(vm.authHistory.entries.any { "API $trigger " in it.reportText })
        }
    }

    @Test
    fun aSlowVerificationLetsOtherRequestsThroughBeforeShowingTheGate() {
        val vm = readySession()
        val started = CountDownLatch(1)
        val answer = CountDownLatch(1)
        hooks["/api/profile"] = {
            started.countDown()
            answer.await(5, TimeUnit.SECONDS)
            null
        }
        val session = runOnMain { vm.session!! }
        runOnMain { vm.sessionRefused(session) }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        assertTrue(runOnMain { vm.authState.allowsViewer })
        assertEquals("0.17.0", runBlocking { session.api.version() })
        await("slow verifier gates the viewer") { vm.authState == AuthState.VERIFYING }
        answer.countDown()
        await("viewer resumes") { vm.authState == AuthState.READY }
    }

    @Test
    fun cleartextLoginAndNewNetworkEachRequireConsentBeforeSendingCredentials() {
        val failWrites = interruptibleStorage()
        var network = "home"
        store.routes = com.jtn.frigateviewer.data.CleartextRoutes { com.jtn.frigateviewer.data.HttpPath(network) }
        val vm = viewModel()
        runOnMain { vm.login(url(), "admin", "secret", false) }
        await("private HTTP requires consent") { vm.pendingHttpLogin != null }
        assertTrue(paths.isEmpty())
        network = "different"
        runOnMain { vm.allowHttpLogin() }
        await("old consent rejected") { vm.pendingHttpLogin?.networkKey == "different" }
        assertTrue(paths.isEmpty())
        network = "home"
        runOnMain { vm.allowHttpLogin() }
        await("home prompt restored") { vm.pendingHttpLogin?.networkKey == "home" }
        runOnMain { vm.allowHttpLogin() }
        await("trusted login") { vm.serverVersion is com.jtn.frigateviewer.data.Remote.Ready }
        assertEquals(setOf("home"), runOnMain { vm.savedSettings.trustedNetworks })
        network = "away"
        val session = runOnMain { vm.session!! }
        assertTrue(runBlocking { runCatching { session.api.version() }.exceptionOrNull() } is com.jtn.frigateviewer.data.UntrustedNetwork)
        await("new network prompt") { vm.networkConsent.pending == "away" }
        runOnMain { vm.networkConsent.dismiss() }
        runBlocking { runCatching { session.api.version() } }
        assertEquals(null, runOnMain { vm.networkConsent.pending })
        runOnMain { vm.networkConsent.reopen() }
        assertEquals("away", runOnMain { vm.networkConsent.pending })
        // The refresh after another denied request keeps the reopened prompt.
        runOnMain { vm.networkConsent.update(com.jtn.frigateviewer.data.HttpPath("away")) }
        assertEquals("away", runOnMain { vm.networkConsent.pending })
        failWrites.set(true)
        runOnMain {
            vm.networkConsent.dismiss()
            vm.trustNetwork("away")
        }
        await("failed save permits retry") { vm.settingsSaveFailed && vm.networkConsent.pending == "away" }
        failWrites.set(false)
        network = "guest"
        runBlocking { runCatching { session.api.version() } }
        await("next network prompt") { vm.networkConsent.pending == "guest" }
        runOnMain { vm.trustNetwork("guest") }
        await("second network saved") { vm.savedSettings.trustedNetworks == setOf("home", "guest") }
        assertEquals("0.17.0", runBlocking { session.isolated().api.version() })
        assertEquals("frigate_token=jwt1", cookies.last())
    }

    @Test
    fun alertScreenEditsReachTheExistingSessionAndViewModel() {
        val vm = readySession()
        val original = runOnMain { vm.session!! }
        runBlocking { vm.alertPreferences.setEnabled(original.settings, "yard", true, null) }
        await("alert preference observed") { "yard" in vm.savedSettings.cameraAlerts }
        assertTrue(runOnMain { original === vm.session })
        runBlocking { store.update { it.copy(lastAlertCheckMs = 123L, token = "changed") } }
        await("check and renewal observed") { vm.savedSettings.lastAlertCheckMs == 123L && original.token == "changed" }
        assertTrue(runOnMain { original === vm.session && "yard" in original.settings.cameraAlerts })
        runBlocking { store.update { it.copy(tokenCookie = "replacement_cookie") } }
        await("new client for changed cookie configuration") {
            original !== vm.session && vm.session?.settings?.tokenCookie == "replacement_cookie"
        }
    }

    @Test
    fun expiryNotificationOpensSignInOnlyForItsOwnExpiredLogin() {
        val vm = readySession()
        val generation = runOnMain { vm.savedSettings.generation }
        runBlocking { store.update { it.copy(alertExpiryNotified = true, alertLoginRequired = true) } }
        await("expiry marker observed") { vm.savedSettings.alertLoginRequired }
        runBlocking { store.update { it.copy(appLock = true) } }
        await("lock enabled") { vm.appLock }
        runOnMain { vm.openExpiredAlert(generation) }
        assertFalse(runOnMain { vm.authHistory.entries.any { "API ALERT" in it.reportText } })
        runOnMain { vm.lock.unlocked() }
        runOnMain { vm.openExpiredAlert(generation - 1) }
        assertTrue(runOnMain { vm.session != null })
        runOnMain { vm.openExpiredAlert(generation) }
        await("valid profile checked") {
            vm.authState == AuthState.READY && vm.authHistory.entries.any { "TRANSITION_READY" in it.reportText }
        }
        assertTrue(runOnMain { vm.session != null })
        failing["/api/profile"] = 401
        runOnMain { vm.openExpiredAlert(generation) }
        await("notification opened sign-in") { vm.session == null }
        assertEquals(uiText(R.string.auth_server_ended), runOnMain { vm.loginError })
    }

    @Test
    fun aRefusedRequestWaitsForASlowProbeAndRetriesBeforeMainHandlesCompletion() {
        val vm = readySession()
        val api = runOnMain { vm.session!!.api }
        val attempts = AtomicInteger()
        val release = CountDownLatch(1)
        hooks["/api/version"] = {
            if (attempts.incrementAndGet() == 1) MockResponse.Builder().code(401).build() else null
        }
        hooks["/api/profile"] = {
            check(release.await(10, TimeUnit.SECONDS))
            null
        }
        val call = storeScope.async { api.version() }
        try {
            await("slow verification closed transport") { vm.authState == AuthState.VERIFYING }
            runOnMain {
                release.countDown()
                assertEquals("0.17.0", runWithDeadline("verified version response") { call.await() })
            }
        } finally {
            release.countDown()
        }
        assertEquals(2, attempts.get())
    }

    @Test
    fun aCancelledRefusedRequestStopsWaitingForVerification() {
        val vm = readySession()
        val client = runOnMain { vm.session!!.client }
        val release = CountDownLatch(1)
        hooks["/api/version"] = { MockResponse.Builder().code(401).build() }
        hooks["/api/profile"] = {
            check(release.await(10, TimeUnit.SECONDS))
            null
        }
        val call = client.newCall(okhttp3.Request.Builder().url("${url()}api/version").build())
        val failure = storeScope.async { runCatching { call.execute().close() }.exceptionOrNull() }
        try {
            await("slow verification closed transport") { vm.authState == AuthState.VERIFYING }
            call.cancel()
            // The transport thread returns well before the verification or its 18-second bound ends.
            val error = runBlocking { withTimeout(5_000) { failure.await() } }
            assertTrue(error is IOException)
            assertEquals(1L, release.count)
        } finally {
            release.countDown()
        }
    }

    @Test
    fun aRefusedRequestVerifiesAndRetriesWhileTheMainDispatcherIsPaused() {
        val vm = readySession()
        val api = runOnMain { vm.session!!.api }
        val attempts = AtomicInteger()
        hooks["/api/version"] = {
            if (attempts.incrementAndGet() == 1) MockResponse.Builder().code(401).build() else null
        }
        // Occupy the fixture's single Main thread throughout admission, verification and replay.
        val version = runOnMain { runBlocking { api.version() } }
        assertEquals("0.17.0", version)
        assertEquals(2, attempts.get())
    }

    @Test
    fun replacingAnUnreadableTunnelKeyExplainsTheReimportAndAcceptsANewTunnel() {
        val db = PreferenceDataStoreFactory.create(scope = storeScope) { File(temp.root, "broken.preferences_pb") }
        val aes = KeyGenerator.getInstance("AES").apply { init(256) }
        val key = aes.generateKey()
        val original = SettingsStore(db, TokenCipher { key }, marker)
        runBlocking {
            original.save(ServerSettings(baseUrl = url(), username = "admin", token = "old"))
            original.saveTunnel(TunnelSettings("config", "home", true))
        }
        val resets = AtomicInteger()
        val replacement = TokenCipher(deleteKey = { resets.incrementAndGet() }) { aes.generateKey() }
        val wrongKey = aes.generateKey()
        val broken = SettingsStore(db, TokenCipher { wrongKey }, marker, recoveryCipher = replacement).also { it.routes = testRoutes }
        val vm = AppViewModel(SavedStateHandle(), broken, elapsed = elapsed, isMainThread = { false }).also { viewModels += it }
        await("first failure") { vm.authState == AuthState.STORAGE_RETRY }
        repeat(2) {
            runOnMain { vm.retryAuth() }
            await("failed reread") { vm.authState == AuthState.STORAGE_RETRY }
        }
        assertTrue(runOnMain { vm.canReplaceKey })
        runOnMain { vm.replaceSavedSession() }
        await("replacement completed") { vm.loaded && vm.loginError == uiText(R.string.auth_tunnel_reimport) }
        signIn(vm)
        assertEquals(1, resets.get())
        assertEquals(null, broken.tunnel.awaitValue("saved tunnel"))
        runBlocking { broken.saveTunnel(TunnelSettings("replacement-config", "home", true)) }
        assertEquals("replacement-config", broken.tunnel.awaitValue("saved tunnel")?.config)
        assertEquals("jwt1", broken.settings.awaitValue("saved settings").token)
    }

    @Test
    fun temporaryKeystoreFailureKeepsTheReplaceOfferUntilUnlock() {
        val db = PreferenceDataStoreFactory.create(scope = storeScope) { File(temp.root, "locked.preferences_pb") }
        val aes = KeyGenerator.getInstance("AES")
        val key = aes.generateKey()
        val original = SettingsStore(db, TokenCipher { key }, marker)
        runBlocking {
            original.save(ServerSettings(baseUrl = url(), username = "admin", token = "old"))
            original.saveTunnel(TunnelSettings("working-tunnel", "home", true))
            db.edit { it[stringPreferencesKey("token")] = "v1:broken" }
        }
        val before = db.data.awaitValue("stored preferences") to marker.data.awaitValue("session marker")
        val locked = AtomicBoolean(true)
        val cipher = TokenCipher { if (locked.get()) throw ProviderException("locked") else key }
        val replacement = TokenCipher { aes.generateKey() }
        val store = SettingsStore(db, cipher, marker, recoveryCipher = replacement).also { it.routes = testRoutes }
        val vm = AppViewModel(SavedStateHandle(), store, elapsed = elapsed, isMainThread = { false }).also { viewModels += it }
        await("first failure") { vm.authState == AuthState.STORAGE_RETRY }
        repeat(2) {
            runOnMain { vm.retryAuth() }
            await("failed reread") { vm.authState == AuthState.STORAGE_RETRY }
        }
        runOnMain { vm.replaceSavedSession() }
        await("replacement still offered") { vm.authState == AuthState.STORAGE_RETRY && vm.canReplaceKey }
        assertEquals(before, db.data.awaitValue("stored preferences") to marker.data.awaitValue("session marker"))
        locked.set(false)
        runOnMain { vm.replaceSavedSession() }
        await("replaced") { vm.loaded && vm.authState == AuthState.READY }
        signIn(vm)
        assertEquals("jwt1", store.settings.awaitValue("saved settings").token)
        assertEquals("working-tunnel", store.tunnel.awaitValue("saved tunnel")?.config)
    }

    /** Refuse writes while keeping the real preferences and encryption readable. */
    private fun interruptibleStorage(afterWrite: suspend () -> Unit = {}): AtomicBoolean {
        val db = PreferenceDataStoreFactory.create(scope = storeScope) { File(temp.root, "fault.preferences_pb") }
        val failed = AtomicBoolean(false)
        val intermittent = object : DataStore<Preferences> by db {
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
                if (failed.get()) throw IOException()
                return db.updateData(transform).also { afterWrite() }
            }
        }
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        store = SettingsStore(intermittent, TokenCipher { key }, marker).also { it.routes = testRoutes }
        return failed
    }

    @Test
    fun explicitSignOutReplacesAnUnwritableConditionalClearAndRetriesLater() {
        val failed = interruptibleStorage()
        val vm = readySession()
        failed.set(true)
        hooks["/api/profile"] = { MockResponse.Builder().code(401).build() }
        runOnMain { vm.sessionRefused(vm.session!!) }
        await("conditional clear failed") { vm.authState == AuthState.RECONNECT }
        runOnMain { vm.leaveReconnectingSession() }
        await("sign-in available offline") { vm.session == null && vm.authState == AuthState.READY }
        assertTrue(store.settings.awaitValue("saved settings").signedOut)
        assertEquals("", store.settings.awaitValue("saved settings").token)
        val reopened = viewModel()
        assertTrue(runOnMain { reopened.loaded && reopened.session == null })
        failed.set(false)
        runOnMain { vm.foreground(true) }
        store.settings.awaitValue("sign-out saved") { it.signedOut }
        assertFalse(store.settings.awaitValue("saved settings").canResume)
    }

    @Test
    fun aPendingSignOutCannotClearANewLoginEvenDuringItsSave() {
        val blockNext = AtomicBoolean(false)
        val committed = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val failed = interruptibleStorage {
            if (blockNext.getAndSet(false)) {
                committed.complete(Unit)
                resume.await()
            }
        }
        val vm = readySession()
        failed.set(true)
        runOnMain { vm.leaveReconnectingSession() }
        await("local sign-out") { vm.session == null }
        failed.set(false)
        blockNext.set(true)
        runOnMain { vm.login(url(), "other", "secret", false, consentKey = com.jtn.frigateviewer.data.OWN_TUNNEL) }
        await("new generation committed") { committed.isCompleted }
        runOnMain { vm.foreground(true) }
        resume.complete(Unit)
        await("new login opened") { vm.session?.settings?.username == "other" }
        assertTrue(store.settings.awaitValue("saved settings").canResume)
        assertEquals(2L, store.settings.awaitValue("saved settings").generation)
    }

    @Test
    fun anIdleConnectionLostDuringProfileIsRetriedByTheHttpClient() {
        val vm = readySession()
        val attempts = AtomicInteger()
        hooks["/api/profile"] = {
            if (attempts.incrementAndGet() == 1) MockResponse.Builder().onResponseStart(SocketEffect.ShutdownConnection).build() else null
        }
        runOnMain { vm.sessionRefused(vm.session!!) }
        await("profile on a fresh connection") { attempts.get() == 2 && vm.authState == AuthState.READY }
        assertEquals("jwt1", store.settings.awaitValue("saved settings").token)
    }

    @Test
    fun foregroundAndSuccessfulRequestsRetryAFailedRenewalWrite() {
        val failed = interruptibleStorage()
        val vm = readySession()
        val session = runOnMain { vm.session!! }
        for ((index, next) in listOf("first", "second").withIndex()) {
            vm.authHistory.clear()
            failed.set(true)
            hooks["/api/version"] = {
                MockResponse.Builder().addHeader("Set-Cookie", "frigate_token=$next; Path=/").body("version").build()
            }
            runBlocking { session.api.version() }
            await("failed renewal") { vm.authHistory.entries.any { "RENEWAL_TEMPORARY" in it.reportText } && session.token == next }
            assertTrue(store.settings.awaitValue("saved settings").token != next)
            failed.set(false)
            hooks.remove("/api/version")
            if (index == 0) runOnMain { vm.foreground(true) } else runBlocking { session.api.version() }
            store.settings.awaitValue("retried renewal saved") { it.token == next }
        }
    }

    @Test
    fun keepAliveDisregardsAnonymousAndDifferentProfilesAndTheirCookies() {
        bodies["/api/fork/app/config"] = """{"cameras":{},"auth":{"refresh_time":1}}"""
        val vm = readySession()
        for ((name, result) in listOf("anonymous" to "ANONYMOUS", "someone" to "WRONG_ACCOUNT")) {
            hooks["/api/profile"] = {
                MockResponse.Builder().addHeader("Set-Cookie", "frigate_token=other; Path=/").body("""{"username":"$name"}""").build()
            }
            runOnMain { vm.foreground(true) }
            await("history without blocking the viewer") { vm.authHistory.entries.any { "KEEP_ALIVE_$result" in it.reportText } }
            assertEquals(AuthState.READY, runOnMain { vm.authState })
            assertEquals("jwt1", store.settings.awaitValue("saved settings").token)
        }
    }

    @Test
    fun transportResultRefusesToBlockOnTheMainThreadAndWaitsOffIt() {
        assertFalse(CompletableDeferred<Boolean>().transportResult(cancelled = { false }, isMainThread = { true }))
        assertFalse(CompletableDeferred(true).transportResult(cancelled = { false }, isMainThread = { true }))
        assertTrue(CompletableDeferred(true).transportResult(cancelled = { false }, isMainThread = { false }))
        assertFalse(CompletableDeferred(false).transportResult(cancelled = { false }, isMainThread = { false }))
    }

    @Test
    fun aRefusedRequestDoesNotWaitOrRetryWhenCalledOnTheMainThread() {
        bodies["/api/profile"] = """{"username":"admin","role":"admin"}"""
        val vm = viewModel(isMainThread = { true })
        signIn(vm)
        await("startup reads") { vm.cameras is com.jtn.frigateviewer.data.Remote.Ready }
        val api = runOnMain { vm.session!!.api }
        val attempts = AtomicInteger()
        val release = CountDownLatch(1)
        hooks["/api/version"] = {
            if (attempts.incrementAndGet() == 1) MockResponse.Builder().code(401).build() else null
        }
        hooks["/api/profile"] = {
            release.await(10, TimeUnit.SECONDS)
            null
        }
        try {
            val error = runBlocking { withTimeout(5_000) { runCatching { api.version() }.exceptionOrNull() } }
            assertTrue(error is com.jtn.frigateviewer.data.SessionReconnecting)
            assertEquals(1, attempts.get())
            assertEquals(1L, release.count)
        } finally {
            release.countDown()
        }
    }
}
