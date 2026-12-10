package com.jtn.frigateviewer.ui

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.awaitIo
import com.jtn.frigateviewer.awaitValue
import com.jtn.frigateviewer.data.CleartextRoutes
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.HttpPath
import com.jtn.frigateviewer.data.OWN_TUNNEL
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.SettingsStore
import com.jtn.frigateviewer.data.TokenCipher
import com.jtn.frigateviewer.data.certificateFingerprint
import com.jtn.frigateviewer.waitUntil
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.KeyGenerator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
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

/** Pure JVM unit tests for [SessionController] without Compose or Robolectric. */
class SessionControllerTest {
    @get:Rule val serverRule = MockWebServerRule()

    @get:Rule val temp = TemporaryFolder()

    private val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val storeScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val controllerScopes = mutableListOf<CoroutineScope>()
    private val marker by lazy { testSessionMarker(temp.newFolder(), storeScope) }
    private lateinit var file: File
    private lateinit var store: SettingsStore

    private val paths = CopyOnWriteArrayList<String>()
    private val failing = ConcurrentHashMap<String, Int>()
    private val bodies = ConcurrentHashMap<String, String>()
    private val hooks = ConcurrentHashMap<String, (RecordedRequest) -> MockResponse?>()

    private class RecordingCallbacks : SessionCallbacks {
        val started = CopyOnWriteArrayList<StartedSession>()
        val ended = AtomicInteger()
        val clientChanges = AtomicInteger()
        val appLockChanges = AtomicInteger()
        val newVisits = AtomicInteger()
        val foregroundEnters = CopyOnWriteArrayList<Boolean>()
        val foregroundExits = AtomicInteger()
        val foregroundChanges = CopyOnWriteArrayList<Pair<Boolean, Boolean>>()
        val retryVerified = AtomicInteger()
        val verificationValid = AtomicInteger()

        override fun onSessionClientChanged() {
            clientChanges.incrementAndGet()
        }

        override fun onAppLockChanged(settings: ServerSettings, scope: CoroutineScope) {
            appLockChanges.incrementAndGet()
        }

        override fun onSessionStarted(started: StartedSession) {
            this.started += started
        }

        override suspend fun onSessionEnded() {
            ended.incrementAndGet()
        }

        override fun onNewVisit() {
            newVisits.incrementAndGet()
        }

        override fun onForegroundEnter(wasActive: Boolean) {
            foregroundEnters += wasActive
        }

        override fun onForegroundExit() {
            foregroundExits.incrementAndGet()
        }

        override fun onForegroundChanged(active: Boolean, hasSession: Boolean, scope: CoroutineScope) {
            foregroundChanges += active to hasSession
        }

        override fun onRetryVerified() {
            retryVerified.incrementAndGet()
        }

        override fun onVerificationValid() {
            verificationValid.incrementAndGet()
        }
    }

    @Before
    fun setUp() {
        file = File(temp.root, "session-controller.preferences_pb")
        store = testSettingsStore(file, storeScope)
        serverRule.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                paths += path
                return hooks[path]?.invoke(request)
                    ?: failing[path]?.let { MockResponse.Builder().code(it).build() }
                    ?: bodies[path]?.let { MockResponse.Builder().body(it).build() }
                    ?: defaultAnswer(path)
            }

            private fun defaultAnswer(path: String): MockResponse = when (path) {
                "/api/login" -> MockResponse.Builder().addHeader("Set-Cookie", "frigate_token=jwt1; Path=/").body("{}").build()
                "/api/fork/app/config" -> MockResponse.Builder().body("""{"cameras": {}}""").build()
                "/api/profile" -> MockResponse.Builder().body("""{"username":"admin","role":"admin"}""").build()
                else -> MockResponse.Builder().code(200).body("{}").build()
            }
        }
    }

    @After
    fun tearDown() {
        runBlocking {
            controllerScopes.forEach { it.coroutineContext.job.cancelAndJoin() }
            storeScope.coroutineContext.job.cancelAndJoin()
        }
        main.close()
    }

    private fun url() = serverRule.server.url("/").toString()

    private fun <T> onMain(block: () -> T): T = runBlocking(main) { block() }

    private fun await(what: String, condition: () -> Boolean) = waitUntil(what) { onMain(condition) }

    private fun newController(
        settingsStore: SettingsStore = store,
        trustedRoute: (com.jtn.frigateviewer.data.Session, String) -> Boolean = { _, _ -> true },
        isLocked: () -> Boolean = { false },
        callbacks: RecordingCallbacks = RecordingCallbacks(),
        start: Boolean = true,
    ): Pair<SessionController, RecordingCallbacks> {
        val scope = CoroutineScope(main + SupervisorJob())
        controllerScopes += scope
        val controller = SessionController(
            scope = scope,
            store = settingsStore,
            trustedRoute = trustedRoute,
            isMainThread = { false },
            isLocked = isLocked,
            callbacks = callbacks,
        )
        if (start) onMain { controller.start() }
        return controller to callbacks
    }

    private class InterruptibleFixture(
        val store: SettingsStore,
        val rawStore: SettingsStore,
        val failWrites: AtomicBoolean,
    )

    private fun interruptibleStore(
        name: String,
        beforeWrite: suspend () -> Unit = {},
    ): InterruptibleFixture {
        val db = PreferenceDataStoreFactory.create(scope = storeScope) { File(temp.root, name) }
        val failWrites = AtomicBoolean(false)
        val wrapped = object : DataStore<Preferences> by db {
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
                beforeWrite()
                if (failWrites.get()) throw IOException("simulated write failure")
                return db.updateData(transform)
            }
        }
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val cipher = TokenCipher { key }
        val settingsStore = SettingsStore(wrapped, cipher, marker).also { it.routes = testRoutes }
        val rawStore = SettingsStore(db, cipher, marker).also { it.routes = testRoutes }
        return InterruptibleFixture(settingsStore, rawStore, failWrites)
    }

    @Test
    fun restoreLoadsSavedSessionAndInvokesStartupCallbacks() {
        runBlocking { store.save(ServerSettings(baseUrl = url(), username = "admin", token = "stored-jwt")) }

        val (controller, callbacks) = newController()
        await("saved session restored") { controller.loaded && controller.session != null }

        assertEquals("stored-jwt", onMain { controller.session?.token })
        assertEquals(AuthState.READY, onMain { controller.authState })
        assertEquals(1, callbacks.started.size)
        assertEquals(1, callbacks.clientChanges.get())
        assertEquals(1, callbacks.newVisits.get())
        val codes = controller.authHistory.entries.map { it.reportText }
        assertTrue(codes.any { "COLD_START" in it })
        assertTrue(codes.any { "READ_READY" in it })
        assertTrue(codes.any { "SIGNED_IN" in it })
    }

    @Test
    fun restoreWithUnreadableStorageOffersKeyReplacementAfterThreeAttempts() {
        val db = PreferenceDataStoreFactory.create(scope = storeScope) { File(temp.root, "unreadable.preferences_pb") }
        val aes = KeyGenerator.getInstance("AES").apply { init(256) }
        val originalKey = aes.generateKey()
        runBlocking {
            SettingsStore(db, TokenCipher { originalKey }, marker)
                .save(ServerSettings(baseUrl = url(), username = "admin", token = "secret"))
        }
        val wrongKey = aes.generateKey()
        val replacement = TokenCipher { aes.generateKey() }
        val broken = SettingsStore(db, TokenCipher { wrongKey }, marker, recoveryCipher = replacement).also { it.routes = testRoutes }

        val (controller, _) = newController(settingsStore = broken)
        await("initial unreadable retry") { controller.authState == AuthState.STORAGE_RETRY }
        assertFalse(onMain { controller.loaded })
        assertFalse(onMain { controller.canReplaceKey })

        repeat(2) {
            onMain { controller.retryAuth() }
            await("subsequent unreadable retry") { controller.authState == AuthState.STORAGE_RETRY }
        }
        assertTrue(onMain { controller.canReplaceKey })

        onMain { controller.replaceSavedSession() }
        await("key replaced") { controller.loaded && controller.authState == AuthState.READY }
        assertEquals(uiText(R.string.auth_unreadable), onMain { controller.loginError })
        assertNull(onMain { controller.session })
    }

    @Test
    fun loginSuccessPersistsCredentialsAndStartsSession() {
        val (controller, callbacks) = newController()
        await("controller loaded") { controller.loaded }

        onMain { controller.form.login(url(), "admin", "secret", selfSignedCert = false, consentKey = OWN_TUNNEL) }
        await("signed in") { controller.session != null && !controller.loggingIn }

        assertEquals("jwt1", onMain { controller.session?.token })
        assertNull(onMain { controller.loginError })
        assertFalse(onMain { controller.unsavedSession })
        assertEquals(1, callbacks.started.size)
        assertNotNull(callbacks.started.single().verified)
        assertEquals("jwt1", store.settings.awaitValue("persisted token").token)
    }

    @Test
    fun loginFailureReportsErrorWithoutStartingSession() {
        failing["/api/login"] = 401
        val (controller, callbacks) = newController()
        await("controller loaded") { controller.loaded }

        onMain { controller.form.login(url(), "admin", "bad-password", selfSignedCert = false, consentKey = OWN_TUNNEL) }
        await("login failed") { !controller.loggingIn && controller.loginError != null }

        assertEquals(uiText(R.string.login_wrong_password), onMain { controller.loginError })
        assertNull(onMain { controller.session })
        assertTrue(callbacks.started.isEmpty())
    }

    @Test
    fun selfSignedCertificatePromptsForTrustBeforeSendingCredentials() {
        val cert = HeldCertificate.Builder().addSubjectAlternativeName(serverRule.server.hostName).build()
        serverRule.server.useHttps(HandshakeCertificates.Builder().heldCertificate(cert).build().sslSocketFactory())
        val (controller, _) = newController()
        await("controller loaded") { controller.loaded }

        onMain { controller.form.login(url(), "admin", "secret", selfSignedCert = true, consentKey = OWN_TUNNEL) }
        await("trust prompt shown") { controller.pendingCertificate != null }

        val pending = onMain { requireNotNull(controller.pendingCertificate) }
        assertEquals(certificateFingerprint(cert.certificate), pending.fingerprint)
        assertFalse(pending.changed)
        assertFalse("Password must not appear in toString", "secret" in pending.toString())
        assertFalse("Password must not be sent before trust", "/api/login" in paths)

        onMain { controller.form.rejectCertificate() }
        assertNull(onMain { controller.pendingCertificate })
        assertNull(onMain { controller.session })

        onMain { controller.form.login(url(), "admin", "secret", selfSignedCert = true, consentKey = OWN_TUNNEL) }
        await("second trust prompt") { controller.pendingCertificate != null }
        onMain { controller.form.trustCertificate() }
        await("signed in after trusting certificate") { controller.session != null }

        assertNull(onMain { controller.pendingCertificate })
        assertEquals(certificateFingerprint(cert.certificate), store.settings.awaitValue("saved pin").certificatePin)
    }

    @Test
    fun trustNetworkAndExpiredAlertRespectAppLock() {
        var currentNetwork = "home"
        store.routes = CleartextRoutes { HttpPath(currentNetwork) }
        val locked = AtomicBoolean(true)
        val (controller, _) = newController(isLocked = locked::get)
        await("controller loaded") { controller.loaded }

        onMain { controller.form.login(url(), "admin", "secret", selfSignedCert = false) }
        await("http consent prompt") { controller.pendingHttpLogin != null }
        assertTrue("Nothing sent before HTTP consent", paths.isEmpty())

        onMain { controller.form.allowHttpLogin() }
        await("signed in after HTTP consent") { controller.session != null }
        assertEquals(setOf("home"), onMain { controller.savedSettings.trustedNetworks })

        currentNetwork = "guest"
        onMain { controller.networkConsent.refresh() }
        await("new network consent prompt") { controller.networkConsent.pending == "guest" }

        onMain { controller.trustNetwork("guest") }
        runBlocking { store.update { it.copy(alertLoginRequired = true) } }
        await("alert marker observed") { controller.savedSettings.alertLoginRequired }
        val generation = onMain { controller.savedSettings.generation }

        onMain { controller.openExpiredAlert(generation) }
        assertFalse(onMain { controller.authHistory.entries.any { "API ALERT" in it.reportText } })
        assertFalse("guest" in onMain { controller.savedSettings.trustedNetworks })

        locked.set(false)
        onMain { controller.trustNetwork("guest") }
        await("network trusted once unlocked") { "guest" in controller.savedSettings.trustedNetworks }
        onMain { controller.openExpiredAlert(generation) }
        await("alert verified once unlocked") { controller.authHistory.entries.any { "API ALERT" in it.reportText } }
    }

    @Test
    fun signOutWhileWriteIsPendingCancelsPendingClearAndRetriesOnForeground() {
        val blockWrite = AtomicBoolean(false)
        val writeEntered = CompletableDeferred<Unit>()
        val releaseWrite = CompletableDeferred<Unit>()
        val blockedClearFinished = CompletableDeferred<Unit>()
        val db = PreferenceDataStoreFactory.create(scope = storeScope) { File(temp.root, "pending-write.preferences_pb") }
        val failWrites = AtomicBoolean(false)
        val wrapped = object : DataStore<Preferences> by db {
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
                val blockingThisCall = blockWrite.getAndSet(false)
                if (blockingThisCall) {
                    try {
                        writeEntered.complete(Unit)
                        releaseWrite.await()
                        if (failWrites.get()) throw IOException("simulated write failure")
                        return db.updateData(transform)
                    } finally {
                        blockedClearFinished.complete(Unit)
                    }
                }
                if (failWrites.get()) throw IOException("simulated write failure")
                return db.updateData(transform)
            }
        }
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val intermittent = SettingsStore(wrapped, TokenCipher { key }, marker).also { it.routes = testRoutes }
        runBlocking { intermittent.save(ServerSettings(baseUrl = url(), username = "admin", token = "jwt1")) }

        val (controller, callbacks) = newController(settingsStore = intermittent)
        await("session restored") { controller.session != null }

        // Start a conditional clear that blocks mid-write, then explicitly sign out while it is pending.
        failing["/api/profile"] = 401
        blockWrite.set(true)
        failWrites.set(true)
        onMain { controller.sessionRefused(requireNotNull(controller.session)) }
        await("conditional clear started") { writeEntered.isCompleted }
        assertTrue(onMain { controller.signOut.hasPendingEnd })

        // Leave while the conditional clear is still held: only the explicit clear runs and logs CLEAR_RETRY.
        onMain { controller.signOut.leaveReconnectingSession() }
        await("explicit sign-out clears active session even when storage fails") {
            controller.session == null && controller.authState == AuthState.READY
        }

        // Release the blocked gate and flush main: a cancelled conditional clear must neither
        // overwrite READY with RECONNECT nor log a second CLEAR_RETRY.
        releaseWrite.complete(Unit)
        runBlocking { blockedClearFinished.await() }
        onMain {}
        assertEquals(AuthState.READY, onMain { controller.authState })
        assertEquals(1, controller.authHistory.entries.count { "CLEAR_RETRY" in it.reportText })
        assertEquals(1, callbacks.ended.get())
        assertTrue(onMain { controller.signOut.clearOutstanding })
        assertFalse(onMain { controller.signOut.hasPendingEnd })

        // Once storage succeeds again, returning to foreground finishes the outstanding clear.
        failWrites.set(false)
        onMain { controller.foreground(true) }
        intermittent.settings.awaitValue("outstanding clear persisted") { it.signedOut && it.token.isEmpty() }
        await("clearOutstanding resolved") { !controller.signOut.clearOutstanding }
    }

    @Test
    fun loginWhileSignOutWriteIsPendingCancelsStaleClearAndPreservesNewSession() {
        val blockClear = AtomicBoolean(false)
        val clearEntered = CompletableDeferred<Unit>()
        val releaseClear = CompletableDeferred<Unit>()
        val clearFinished = CompletableDeferred<Unit>()
        val db = PreferenceDataStoreFactory.create(scope = storeScope) { File(temp.root, "login-during-clear.preferences_pb") }
        val failWrites = AtomicBoolean(false)
        val wrapped = object : DataStore<Preferences> by db {
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
                val blockingThisCall = blockClear.getAndSet(false)
                if (blockingThisCall) {
                    try {
                        clearEntered.complete(Unit)
                        releaseClear.await()
                        return db.updateData(transform)
                    } finally {
                        clearFinished.complete(Unit)
                    }
                }
                if (failWrites.get()) throw IOException("simulated write failure")
                return db.updateData(transform)
            }
        }
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val intermittent = SettingsStore(wrapped, TokenCipher { key }, marker).also { it.routes = testRoutes }
        runBlocking { intermittent.save(ServerSettings(baseUrl = url(), username = "admin", token = "jwt1")) }

        val (controller, _) = newController(settingsStore = intermittent)
        await("session restored") { controller.session != null }

        failWrites.set(true)
        onMain { controller.signOut.logout() }
        await("local sign-out finished") { controller.session == null }
        assertTrue(onMain { controller.signOut.clearOutstanding })

        // Start a retry clear that blocks, then log in as another account while that clear is still held.
        failWrites.set(false)
        blockClear.set(true)
        onMain { controller.foreground(true) }
        await("retry clear blocked") { clearEntered.isCompleted }

        onMain { controller.form.login(url(), "other", "secret", selfSignedCert = false, consentKey = OWN_TUNNEL) }
        // Hold releaseClear until the new login is persisted; saveLogin's cancelAndJoin must cancel the blocked clear.
        await("new session saved") { controller.session?.settings?.username == "other" }
        intermittent.settings.awaitValue("new login persisted") { it.username == "other" && it.canResume }

        // Release the gate and wait for the clear coroutine to exit; if it was not cancelled, it clears the new login here.
        releaseClear.complete(Unit)
        runBlocking { clearFinished.await() }
        val persisted = intermittent.settings.awaitValue("persisted settings after release")
        assertEquals("other", persisted.username)
        assertTrue("Stale clear must not wipe the new login", persisted.canResume)
        assertFalse(persisted.signedOut)
        assertFalse(onMain { controller.signOut.clearOutstanding })
    }

    @Test
    fun saveLoginReadsFreshSavedSettingsAfterFailedSave() {
        val blockSave = AtomicBoolean(false)
        val saveEntered = CompletableDeferred<Unit>()
        val releaseSave = CompletableDeferred<Unit>()
        val fixture = interruptibleStore("fresh-saved-settings.preferences_pb", beforeWrite = {
            if (blockSave.getAndSet(false)) {
                saveEntered.complete(Unit)
                releaseSave.await()
            }
        })
        runBlocking {
            fixture.rawStore.save(ServerSettings(baseUrl = url(), username = "admin", token = "old", gridColumns = 1))
            fixture.rawStore.clearSession()
        }

        val (controller, _) = newController(settingsStore = fixture.store)
        await("signed-out settings loaded") { controller.loaded && controller.savedSettings.gridColumns == 1 }

        blockSave.set(true)
        fixture.failWrites.set(true)
        onMain { controller.form.login(url(), "admin", "secret", selfSignedCert = false, consentKey = OWN_TUNNEL) }
        await("saveLogin suspended in store.save") { saveEntered.isCompleted }

        // Update stored preferences while store.save is suspended so viewerSettings.disconnected advances before the catch block runs.
        runBlocking { fixture.rawStore.update { it.copy(gridColumns = 2) } }
        await("fresh disconnected settings observed") { controller.savedSettings.gridColumns == 2 }

        releaseSave.complete(Unit)
        await("unsaved session started after IOException") { controller.unsavedSession && controller.session != null }
        assertEquals(2, onMain { controller.savedSettings.gridColumns })
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun foregroundBackoffTimerDoublesResetsAndCancelsOnBackground() = runTest {
        runBlocking { store.save(ServerSettings(baseUrl = url(), username = "admin", token = "jwt1")) }
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(dispatcher + SupervisorJob())
        val callbacks = RecordingCallbacks()
        val controller = SessionController(
            scope = scope,
            store = store,
            trustedRoute = { _, _ -> true },
            isMainThread = { false },
            callbacks = callbacks,
        )
        try {
            controller.start()
            testScheduler.awaitIo("session restored") { controller.loaded && controller.session != null }

            controller.foreground(true)
            testScheduler.runCurrent()

            failing["/api/profile"] = 503
            controller.sessionLost(null)
            testScheduler.awaitIo("reconnect after 503") { controller.authState == AuthState.RECONNECT }

            // Initial backoff delay is 1000 ms; nothing fires at 999 ms.
            testScheduler.advanceTimeBy(999)
            testScheduler.runCurrent()
            assertEquals(0, controller.authHistory.entries.count { "API BACKOFF" in it.reportText })

            // At 1000 ms the first backoff retry runs, hits 503 again, and doubles the delay to 2000 ms.
            testScheduler.advanceTimeBy(1)
            testScheduler.runCurrent()
            testScheduler.awaitIo("first backoff finished and returned to reconnect") {
                controller.authHistory.entries.count { "API BACKOFF" in it.reportText } == 1 &&
                    controller.authState == AuthState.RECONNECT
            }

            // Still waiting through 1999 ms of the doubled delay.
            testScheduler.advanceTimeBy(1_999)
            testScheduler.runCurrent()
            assertEquals(1, controller.authHistory.entries.count { "API BACKOFF" in it.reportText })

            // Server recovers; at 2000 ms the second backoff fires and restores READY without foreground() or retryAuth().
            failing.remove("/api/profile")
            testScheduler.advanceTimeBy(1)
            testScheduler.runCurrent()
            testScheduler.awaitIo("second backoff recovered session") {
                controller.authState == AuthState.READY && callbacks.retryVerified.get() == 1
            }
            assertEquals(2, controller.authHistory.entries.count { "API BACKOFF" in it.reportText })

            // After recovery the delay reset to 1000 ms (not 4000 ms).
            failing["/api/profile"] = 503
            controller.sessionLost(null)
            testScheduler.awaitIo("second reconnect") { controller.authState == AuthState.RECONNECT }
            testScheduler.advanceTimeBy(999)
            testScheduler.runCurrent()
            assertEquals(2, controller.authHistory.entries.count { "API BACKOFF" in it.reportText })
            testScheduler.advanceTimeBy(1)
            testScheduler.runCurrent()
            testScheduler.awaitIo("reset delay fired at 1000 ms") {
                controller.authHistory.entries.count { "API BACKOFF" in it.reportText } == 3 &&
                    controller.authState == AuthState.RECONNECT
            }

            // Leaving foreground cancels the next scheduled backoff.
            controller.foreground(false)
            testScheduler.runCurrent()
            testScheduler.advanceTimeBy(60_000)
            testScheduler.runCurrent()
            assertEquals(3, controller.authHistory.entries.count { "API BACKOFF" in it.reportText })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun foregroundRetryRecoversReconnectStateAndNotifiesViewerCallbacks() {
        runBlocking { store.save(ServerSettings(baseUrl = url(), username = "admin", token = "jwt1")) }
        val (controller, callbacks) = newController()
        await("session restored") { controller.session != null }

        failing["/api/profile"] = 503
        onMain { controller.sessionLost(null) }
        await("reconnect state after 503") { controller.authState == AuthState.RECONNECT }
        assertNotNull(onMain { controller.session })

        failing.remove("/api/profile")
        onMain { controller.foreground(true) }
        await("foreground retry recovered") {
            controller.authState == AuthState.READY && callbacks.retryVerified.get() == 1 && callbacks.verificationValid.get() == 1
        }

        assertTrue(onMain { controller.isForeground })
        assertEquals(listOf(false), callbacks.foregroundEnters.toList())
        assertTrue(controller.authHistory.entries.any { "FIRST_FOREGROUND" in it.reportText })
        assertTrue(controller.authHistory.entries.any { "API FOREGROUND" in it.reportText })

        onMain { controller.foreground(false) }
        assertFalse(onMain { controller.isForeground })
        assertEquals(1, callbacks.foregroundExits.get())
    }

    @Test
    fun verifyFailureDistinguishesTrustedRefusalUntrustedRefusalAndCertificateChange() {
        // 1. Untrusted route 401 keeps the session in REFUSED instead of clearing credentials.
        runBlocking { store.save(ServerSettings(baseUrl = url(), username = "admin", token = "jwt1")) }
        failing["/api/profile"] = 401
        val (untrusted, untrustedCallbacks) = newController(trustedRoute = { _, _ -> false })
        await("session loaded") { untrusted.session != null }
        onMain { untrusted.sessionLost(null) }
        await("untrusted refusal state") { untrusted.authState == AuthState.REFUSED }
        assertNotNull(onMain { untrusted.session })
        assertEquals(0, untrustedCallbacks.ended.get())
        assertEquals("jwt1", store.settings.awaitValue("token retained on untrusted refusal").token)

        // 2. Trusted route 401 ends the session with SERVER_ENDED.
        val (trusted, trustedCallbacks) = newController(trustedRoute = { _, _ -> true })
        await("trusted controller loaded") { trusted.session != null }
        onMain { trusted.sessionLost(null) }
        await("trusted refusal signs out") { trusted.session == null && trusted.authState == AuthState.READY }
        assertEquals(uiText(R.string.auth_server_ended), onMain { trusted.loginError })
        assertEquals(1, trustedCallbacks.ended.get())
        assertTrue(store.settings.awaitValue("signed out persisted").signedOut)

        // 3. Certificate change ends the session directly with CertificateChanged reason.
        failing.remove("/api/profile")
        onMain { trusted.form.login(url(), "admin", "secret", selfSignedCert = false, consentKey = OWN_TUNNEL) }
        await("re-signed in") { trusted.session != null }
        onMain { trusted.sessionLost(Failure.CertificateChanged.text) }
        await("certificate change signed out") { trusted.session == null && trusted.loginError == Failure.CertificateChanged.text }
        assertEquals(2, trustedCallbacks.ended.get())

        // 4. Untrusted certificate ends the session with CertificateUntrusted reason.
        onMain { trusted.form.login(url(), "admin", "secret", selfSignedCert = false, consentKey = OWN_TUNNEL) }
        await("re-signed in again") { trusted.session != null }
        onMain { trusted.sessionLost(Failure.CertificateUntrusted.text) }
        await("certificate untrusted signed out") { trusted.session == null && trusted.loginError == Failure.CertificateUntrusted.text }
        assertEquals(3, trustedCallbacks.ended.get())
    }

    @Test
    fun retryAuthFinishesPendingConditionalClearOnceStorageRecovers() {
        val fixture = interruptibleStore("retry-pending-end.preferences_pb")
        runBlocking { fixture.store.save(ServerSettings(baseUrl = url(), username = "admin", token = "jwt1")) }
        val (controller, callbacks) = newController(settingsStore = fixture.store)
        await("session restored") { controller.session != null }

        failing["/api/profile"] = 401
        fixture.failWrites.set(true)
        onMain { controller.sessionLost(null) }
        await("conditional clear failed to reconnect") {
            controller.authState == AuthState.RECONNECT && controller.signOut.hasPendingEnd
        }

        fixture.failWrites.set(false)
        onMain { controller.retryAuth() }
        await("pending end completed on retry") { controller.session == null && controller.authState == AuthState.READY }
        assertFalse(onMain { controller.signOut.hasPendingEnd })
        assertEquals(1, callbacks.ended.get())
        assertEquals(uiText(R.string.auth_server_ended), onMain { controller.loginError })
    }

    @Test
    fun unsavedSessionUpdatesSettingsInMemoryAndSecondPlaybackRefusalSetsNotice() {
        val fixture = interruptibleStore("unsaved-session.preferences_pb")
        val (controller, callbacks) = newController(settingsStore = fixture.store)
        await("controller loaded") { controller.loaded }

        fixture.failWrites.set(true)
        onMain { controller.form.login(url(), "admin", "secret", selfSignedCert = false, consentKey = OWN_TUNNEL) }
        await("unsaved session started") { controller.unsavedSession && controller.session != null }

        onMain { controller.updateSettings { it.copy(appLock = true, gridColumns = 2) } }
        assertTrue(onMain { controller.savedSettings.appLock })
        assertEquals(2, onMain { controller.savedSettings.gridColumns })
        assertEquals(1, callbacks.appLockChanges.get())

        val current = onMain { requireNotNull(controller.session) }
        onMain { controller.sessionRefused(current) }
        await("first playback refusal verified") { controller.authState == AuthState.READY && callbacks.verificationValid.get() == 1 }
        assertNull(onMain { controller.refusedResource })

        onMain { controller.sessionRefused(current) }
        assertEquals(com.jtn.frigateviewer.data.AuthResource.PLAYBACK, onMain { controller.refusedResource })
    }
}
