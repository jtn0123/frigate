package com.jtn.frigateviewer.widget

import android.app.Activity
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.view.WindowManager
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.jtn.frigateviewer.AppContainer
import com.jtn.frigateviewer.FrigateApp
import com.jtn.frigateviewer.awaitValue
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.installTestContainer
import com.jtn.frigateviewer.runMainLooper
import com.jtn.frigateviewer.ui.json
import com.jtn.frigateviewer.ui.testSettingsStore
import com.jtn.frigateviewer.waitOnMain
import java.io.File
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import mockwebserver3.junit4.MockWebServerRule
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowSystemClock

/** The widget's camera picker, which any app can open: only for this app's widgets, and behind the app lock. */
@RunWith(RobolectricTestRunner::class)
class WidgetSetupTest {
    @get:Rule val compose = createEmptyComposeRule()

    @get:Rule val serverRule = MockWebServerRule()

    @get:Rule val folder = TemporaryFolder()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(Dispatchers.IO + Job())
    private var pendingUnlock: ((Boolean, String?) -> Unit)? = null
    private var unlockAsked = 0

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun setUp(settings: (ServerSettings) -> ServerSettings = { it }) = installTestContainer(folder.root, scope) { onResult ->
        unlockAsked++
        pendingUnlock = onResult
    }.also { container ->
        serverRule.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
                "/api/fork/app/config" -> json(
                    """{"cameras": {"yard": {"friendly_name": "Yard"}, "hidden": {"friendly_name": "Forbidden camera"}}}""",
                )
                    .newBuilder().addHeader("Set-Cookie", "frigate_token=renewed; Path=/").build()
                "/api/profile" -> json("""{"allowed_cameras":["yard"]}""")
                else -> json("{}")
            }
        }
        val saved = settings(ServerSettings(baseUrl = serverRule.server.url("/").toString(), username = "admin", token = "jwt"))
        runBlocking { container.settingsStore.save(saved) }
    }

    private fun place(id: Int, provider: ComponentName = ComponentName(context, CameraWidget::class.java)) {
        val info = AppWidgetProviderInfo().apply { this.provider = provider }
        shadowOf(AppWidgetManager.getInstance(context)).addBoundWidget(id, info)
    }

    private fun intent(id: Int) = Intent(context, WidgetSetupActivity::class.java).putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)

    @Test
    fun anotherAppsWidgetOrAMadeUpIdIsRefused() {
        setUp()
        place(5, ComponentName("com.example.other", "com.example.other.Widget"))

        listOf(5, 6, AppWidgetManager.INVALID_APPWIDGET_ID).forEach { id ->
            ActivityScenario.launchActivityForResult<WidgetSetupActivity>(intent(id)).use {
                assertEquals(Activity.RESULT_CANCELED, it.result.resultCode)
            }
        }
        assertEquals(0, serverRule.server.requestCount)
    }

    @Test
    fun theCamerasAreListedAndARenewedTokenIsSaved() {
        val container = setUp()
        place(7)

        ActivityScenario.launch<WidgetSetupActivity>(intent(7)).use { scenario ->
            awaitText("Yard")
            scenario.onActivity { activity ->
                val bars = androidx.core.view.WindowCompat.getInsetsController(activity.window, activity.window.decorView)
                assertFalse(bars.isAppearanceLightStatusBars)
                assertFalse(bars.isAppearanceLightNavigationBars)
            }
            assertEquals(0, compose.onAllNodes(hasText("Forbidden camera")).fetchSemanticsNodes().size)
            assertEquals(0, unlockAsked)
            val saved = container.settingsStore.settings.awaitValue("renewed widget token", between = { runMainLooper() }) {
                it.token ==
                    "renewed"
            }
            assertEquals("admin", saved.username)
        }
    }

    @Test
    fun withTheAppLockOnNothingIsLoadedUntilUnlocked() {
        setUp { it.copy(appLock = true) }
        place(8)

        ActivityScenario.launch<WidgetSetupActivity>(intent(8)).use { scenario ->
            awaitText("Frigate is locked")
            assertEquals(1, unlockAsked)
            assertEquals(0, serverRule.server.requestCount)

            scenario.onActivity { requireNotNull(pendingUnlock)(false, "Too many attempts") }
            awaitText("Too many attempts")
            assertEquals(0, serverRule.server.requestCount)

            scenario.onActivity { requireNotNull(pendingUnlock)(true, null) }
            awaitText("Yard")
        }
    }

    @Test
    fun screenCaptureIsBlockedWhileSettingsLoad() {
        val io = StandardTestDispatcher()
        val store = testSettingsStore(File(folder.root, "server.preferences_pb"), scope, io)
        ApplicationProvider.getApplicationContext<FrigateApp>().container = AppContainer(store, null, { null }) {}
        serverRule.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
                "/api/fork/app/config" -> json("""{"cameras": {"yard": {"friendly_name": "Yard"}}}""")
                "/api/profile" -> json("""{"allowed_cameras":["yard"]}""")
                else -> json("{}")
            }
        }
        val save = scope.launch {
            store.save(ServerSettings(baseUrl = serverRule.server.url("/").toString(), appLock = false))
        }
        waitOnMain("settings saved") {
            io.scheduler.advanceUntilIdle()
            save.isCompleted
        }
        place(9)

        ActivityScenario.launch<WidgetSetupActivity>(intent(9)).use { scenario ->
            assertTrue("Protected while settings load", scenario.secure())
            assertEquals(0, serverRule.server.requestCount)

            waitOnMain("Yard") {
                io.scheduler.advanceUntilIdle()
                compose.onAllNodes(hasText("Yard")).fetchSemanticsNodes().isNotEmpty()
            }
            assertFalse("Capture allowed once lock off is read", scenario.secure())
        }
    }

    @Test
    fun requireUnlockKeepsWidgetSetupOutOfScreenCaptureUntilItIsTurnedOff() {
        val container = setUp { it.copy(appLock = true) }
        place(10)

        ActivityScenario.launch<WidgetSetupActivity>(intent(10)).use { scenario ->
            awaitText("Frigate is locked")
            assertTrue("Locked", scenario.secure())

            scenario.onActivity { requireNotNull(pendingUnlock)(true, null) }
            awaitText("Yard")
            assertTrue("Unlocked, camera names stay protected", scenario.secure())

            container.changeSettings { it.copy(appLock = false) }
            waitOnMain("capture allowed again") { !scenario.secure() }

            container.changeSettings { it.copy(appLock = true) }
            waitOnMain("capture blocked again") { scenario.secure() }
        }
    }

    @Test
    fun withoutRequireUnlockWidgetSetupAllowsScreenCapture() {
        setUp()
        place(11)

        ActivityScenario.launch<WidgetSetupActivity>(intent(11)).use { scenario ->
            awaitText("Yard")
            assertFalse(scenario.secure())
        }
    }

    @Test
    fun rotatingKeepsCamerasAndUnlockStateWithoutReloading() {
        setUp { it.copy(appLock = true) }
        place(12)

        ActivityScenario.launch<WidgetSetupActivity>(intent(12)).use { scenario ->
            awaitText("Frigate is locked")
            assertEquals(1, unlockAsked)

            scenario.onActivity { requireNotNull(pendingUnlock)(true, null) }
            awaitText("Yard")
            val requestsBefore = serverRule.server.requestCount

            scenario.recreate()

            awaitText("Yard")
            assertEquals("Rotation must not ask to unlock again", 1, unlockAsked)
            assertEquals("Rotation must not reload cameras", requestsBefore, serverRule.server.requestCount)
        }
    }

    @Test
    fun anExpiredLoginShowsOpenAppInsteadOfRetry() {
        setUp()
        serverRule.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = MockResponse.Builder().code(401).build()
        }
        place(13)

        ActivityScenario.launch<WidgetSetupActivity>(intent(13)).use {
            awaitText("Not signed in")
            awaitText("Open Frigate")
            assertEquals(0, compose.onAllNodes(hasText("Retry")).fetchSemanticsNodes().size)
        }
    }

    @Test
    fun returningAfterTheGracePeriodRelocksWidgetSetup() {
        setUp { it.copy(appLock = true) }
        place(14)

        ActivityScenario.launch<WidgetSetupActivity>(intent(14)).use { scenario ->
            awaitText("Frigate is locked")
            scenario.onActivity { requireNotNull(pendingUnlock)(true, null) }
            awaitText("Yard")
            val requestsBefore = serverRule.server.requestCount

            scenario.moveToState(Lifecycle.State.CREATED)
            ShadowSystemClock.advanceBy(Duration.ofSeconds(31))
            scenario.moveToState(Lifecycle.State.RESUMED)

            awaitText("Frigate is locked")
            assertEquals(0, compose.onAllNodes(hasText("Yard")).fetchSemanticsNodes().size)
            assertEquals(2, unlockAsked)

            scenario.onActivity { requireNotNull(pendingUnlock)(true, null) }
            awaitText("Yard")
            assertEquals("Unlocking after background keeps loaded cameras", requestsBefore, serverRule.server.requestCount)
        }
    }

    @Test
    fun returningWithinTheGracePeriodStaysUnlocked() {
        setUp { it.copy(appLock = true) }
        place(15)

        ActivityScenario.launch<WidgetSetupActivity>(intent(15)).use { scenario ->
            awaitText("Frigate is locked")
            scenario.onActivity { requireNotNull(pendingUnlock)(true, null) }
            awaitText("Yard")

            scenario.moveToState(Lifecycle.State.CREATED)
            ShadowSystemClock.advanceBy(Duration.ofSeconds(10))
            scenario.moveToState(Lifecycle.State.RESUMED)

            awaitText("Yard")
            assertEquals(1, unlockAsked)
        }
    }

    @Test
    fun turningRequireUnlockOnWhileOpenRelocksWidgetSetup() {
        val container = setUp { it.copy(appLock = false) }
        place(16)

        ActivityScenario.launch<WidgetSetupActivity>(intent(16)).use { scenario ->
            awaitText("Yard")
            assertEquals(0, unlockAsked)

            container.changeSettings { it.copy(appLock = true) }

            awaitText("Frigate is locked")
            assertEquals(0, compose.onAllNodes(hasText("Yard")).fetchSemanticsNodes().size)
            assertEquals(1, unlockAsked)

            scenario.onActivity { requireNotNull(pendingUnlock)(true, null) }
            awaitText("Yard")
        }
    }

    @Test
    fun reloadAfterSignInReloadsWhenUnlockedAndWaitsForUnlockWhenLocked() {
        setUp { it.copy(appLock = true) }
        serverRule.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = MockResponse.Builder().code(401).build()
        }
        place(17)

        ActivityScenario.launch<WidgetSetupActivity>(intent(17)).use { scenario ->
            awaitText("Frigate is locked")
            scenario.onActivity { requireNotNull(pendingUnlock)(true, null) }
            awaitText("Not signed in")

            // Signing in from the app while unlocked reloads the camera list immediately.
            serverRule.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
                    "/api/fork/app/config" -> json("""{"cameras": {"yard": {"friendly_name": "Yard"}}}""")
                    "/api/profile" -> json("""{"allowed_cameras":["yard"]}""")
                    else -> json("{}")
                }
            }
            lateinit var vm: WidgetSetupViewModel
            scenario.onActivity {
                vm = ViewModelProvider(it)[WidgetSetupViewModel::class.java]
                vm.reloadAfterSignIn()
            }
            awaitText("Yard")

            // Returning while locked defers the reload until unlocked.
            serverRule.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
                    "/api/fork/app/config" -> json("""{"cameras": {"porch": {"friendly_name": "Porch"}}}""")
                    "/api/profile" -> json("""{"allowed_cameras":["porch"]}""")
                    else -> json("{}")
                }
            }
            val requestsBefore = serverRule.server.requestCount
            scenario.onActivity {
                vm.lock.lock()
                vm.reloadAfterSignIn()
            }
            awaitText("Frigate is locked")
            assertEquals("No reload while locked", requestsBefore, serverRule.server.requestCount)

            scenario.onActivity { requireNotNull(pendingUnlock)(true, null) }
            awaitText("Porch")
        }
    }

    @Test
    fun startingANewLoadCancelsThePreviousInFlightLoad() {
        setUp()
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val configCalls = AtomicInteger(0)
        serverRule.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
                "/api/profile" -> json("""{"allowed_cameras":["stale","fresh"]}""")
                "/api/fork/app/config" -> if (configCalls.incrementAndGet() == 1) {
                    firstStarted.countDown()
                    check(releaseFirst.await(10, TimeUnit.SECONDS))
                    json("""{"cameras": {"stale": {"friendly_name": "Stale camera"}}}""")
                } else {
                    json("""{"cameras": {"fresh": {"friendly_name": "Fresh camera"}}}""")
                }
                else -> json("{}")
            }
        }
        place(18)

        ActivityScenario.launch<WidgetSetupActivity>(intent(18)).use { scenario ->
            try {
                waitOnMain("first load started") { firstStarted.count == 0L }
                scenario.onActivity { ViewModelProvider(it)[WidgetSetupViewModel::class.java].load() }
                awaitText("Fresh camera")
            } finally {
                releaseFirst.countDown()
            }
            runMainLooper(100)
            awaitText("Fresh camera")
            assertEquals(0, compose.onAllNodes(hasText("Stale camera")).fetchSemanticsNodes().size)
        }
    }

    @Test
    fun aConfigurationChangeDoesNotStartTheBackgroundGraceTimer() {
        setUp { it.copy(appLock = true) }
        place(19)

        ActivityScenario.launch<WidgetSetupActivity>(intent(19)).use { scenario ->
            awaitText("Frigate is locked")
            scenario.onActivity { requireNotNull(pendingUnlock)(true, null) }
            awaitText("Yard")

            // Advance past the 30 s grace window between old onStop (changing configurations) and new onStart.
            scenario.onActivity { activity ->
                activity.lifecycle.addObserver(
                    LifecycleEventObserver { _, event ->
                        if (event == Lifecycle.Event.ON_DESTROY) ShadowSystemClock.advanceBy(Duration.ofSeconds(31))
                    },
                )
            }
            scenario.recreate()

            awaitText("Yard")
            assertEquals("Configuration change must not record background time", 1, unlockAsked)
        }
    }

    /**
     * Changes the settings off the main thread while running its looper. A write the activity
     * began, such as saving the session cookie the server just renewed, holds the same lock and
     * finishes on the main thread, so blocking that thread here can wait forever.
     */
    private fun AppContainer.changeSettings(change: (ServerSettings) -> ServerSettings) {
        val update = scope.launch { settingsStore.update(change) }
        waitOnMain("settings changed") { update.isCompleted }
    }

    /** Whether screenshots, screen recording and Recents see only a blank window. */
    private fun ActivityScenario<WidgetSetupActivity>.secure(): Boolean {
        var flags = 0
        onActivity { flags = it.window.attributes.flags }
        return flags and WindowManager.LayoutParams.FLAG_SECURE != 0
    }

    /** Waits for [text], running the main looper, where the activity's work resumes after each request. */
    private fun awaitText(text: String, timeoutMs: Long = 10_000) =
        waitOnMain(text, timeoutMs) { compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty() }
}
