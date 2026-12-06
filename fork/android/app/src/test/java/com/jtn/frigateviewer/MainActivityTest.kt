package com.jtn.frigateviewer

import android.app.Activity
import android.app.Application
import android.app.PictureInPictureParams
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutManager
import android.graphics.drawable.ColorDrawable
import android.view.WindowManager
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.core.view.WindowCompat
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.Configuration
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.jtn.frigateviewer.alerts.AlertCursor
import com.jtn.frigateviewer.alerts.AlertTarget
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.ui.AppTheme
import com.jtn.frigateviewer.ui.AppViewModel
import com.jtn.frigateviewer.ui.json
import com.jtn.frigateviewer.widget.CameraWidget
import com.jtn.frigateviewer.widget.WidgetChoice
import com.jtn.frigateviewer.widget.WidgetChoices
import com.jtn.frigateviewer.widget.WidgetUpdates
import com.jtn.frigateviewer.widget.jpegBytes
import com.jtn.frigateviewer.work.WidgetWorker
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import mockwebserver3.junit4.MockWebServerRule
import okio.Buffer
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
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowToast

/** The app as launched from the home screen widget: a tapped camera opens straight to that camera. */
@RunWith(RobolectricTestRunner::class)
class MainActivityTest {
    @get:Rule val compose = createEmptyComposeRule()

    @get:Rule val serverRule = MockWebServerRule()

    @get:Rule val temp = TemporaryFolder()

    private val context: Context = ApplicationProvider.getApplicationContext()

    private val scope = CoroutineScope(Dispatchers.IO + Job())

    @After
    fun tearDown() {
        scope.cancel()
    }

    private val routes = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
            "/api/fork/app/config" -> json("""{"cameras": {"driveway": {"friendly_name": "Driveway"}}}""")
            "/api/review" -> json("[]")
            else -> json("{}")
        }
    }

    /**
     * Signs the app in to the fake server through a test container, whose settings are this
     * test's own; the app's own settings file is opened once per process, so it keeps the first test's.
     */
    private fun useServer(appLock: Boolean = false, unlock: Activity.((Boolean, String?) -> Unit) -> Unit = {}) {
        val container = installTestContainer(temp.root, scope, unlock)
        serverRule.server.dispatcher = routes
        runBlocking { container.settingsStore.save(ServerSettings(baseUrl = serverRule.server.url("/").toString(), appLock = appLock)) }
    }

    /** What the widget's PendingIntent opens: its camera, and the token only it is given. */
    private fun widgetIntent() = Intent(context, MainActivity::class.java)
        .putExtra(CameraWidget.EXTRA_CAMERA, "driveway")
        .putExtra(WidgetLaunch.EXTRA_TOKEN, WidgetLaunch.token(context))

    /**
     * Saves a server without a login in the app's own settings file, the way the app
     * would. With no token nothing is encrypted, so the Android Keystore, which tests
     * do not have, is never needed.
     */
    private fun saveServer(url: String) {
        val job = Job()
        val writer = CoroutineScope(Dispatchers.IO + job)
        val store = PreferenceDataStoreFactory.create(scope = writer) {
            context.preferencesDataStoreFile("server")
        }
        val baseUrl = stringPreferencesKey("base_url")
        try {
            writer.launch { store.edit { it[baseUrl] = url } }
            store.data.awaitValue("saved server URL", between = { runMainLooper() }) { it[baseUrl] == url }
        } finally {
            // One file may only have one store open, and the app opens its own.
            job.cancel()
            waitOnMain("settings file released") { job.isCompleted }
        }
    }

    @Test
    fun theWidgetsCameraOpensOnLaunch() {
        serverRule.server.dispatcher = routes
        saveServer(serverRule.server.url("/").toString())

        ActivityScenario.launch<MainActivity>(widgetIntent()).use {
            // The camera's own screen, over the camera list: its activity and a way back.
            awaitText("Activity · last 24 hours")
            compose.onNodeWithContentDescription("Back").assertExists()
        }
    }

    @Test
    fun consumedAlertIsClearedAndRecentsCannotDeliverTheOriginalIntentAgain() {
        useServer()
        val store = context.container.settingsStore
        scope.launch { store.update { it.copy(cameraAlerts = mapOf("driveway" to AlertCursor(0, latestId = "event"))) } }
        val generation = store.settings.awaitValue("saved driveway alert", between = { runMainLooper() }) {
            it.cameraAlerts["driveway"]?.latestId == "event"
        }.generation
        val tap = Intent(context, MainActivity::class.java).setAction("com.jtn.frigateviewer.OPEN_CAMERA_ALERT")
            .putExtra("camera", "driveway").putExtra("review", "event").putExtra("generation", generation)
            .putExtra(WidgetLaunch.EXTRA_TOKEN, WidgetLaunch.token(context))
        ActivityScenario.launch<MainActivity>(tap).use { scenario ->
            lateinit var activity: MainActivity
            scenario.onActivity { activity = it }
            awaitLooper(what = "consumed alert intent") {
                compose.mainClock.advanceTimeByFrame()
                !activity.intent.hasExtra("review")
            }
            assertEquals(null, AlertTarget.from(context, activity.intent))
        }
        val history = Intent(tap).addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)
        assertTrue(AlertTarget.from(context, tap) != null)
        assertEquals(null, AlertTarget.from(context, history))
        ActivityScenario.launch<MainActivity>(history).use {
            awaitLooper(what = "ordinary camera list on relaunch") {
                compose.onAllNodes(hasContentDescription("Driveway", substring = true)).fetchSemanticsNodes().isNotEmpty()
            }
        }
    }

    @Test
    fun theWidgetBadgeOpensRecentAlertsAcrossAllCamerasFromAnotherFilter() {
        useServer()
        ActivityScenario.launch<MainActivity>(widgetIntent()).use { scenario ->
            awaitText("Activity · last 24 hours")
            lateinit var activity: MainActivity
            scenario.onActivity { activity = it }
            val vm = ViewModelProvider(activity)[AppViewModel::class.java]
            val launch = activity.intent
            try {
                vm.cameraFilter = "driveway"
                vm.severity = com.jtn.frigateviewer.data.Severity.DETECTION
                val tap = shadowOf(CameraWidget.reviewIntent(context)).savedIntent
                InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(activity, tap)
                awaitLooper(what = "all-camera alert reviews") {
                    compose.mainClock.advanceTimeByFrame()
                    vm.nav.tab == com.jtn.frigateviewer.ui.Tab.REVIEW && vm.nav.overlays.isEmpty() &&
                        vm.cameraFilter == null && vm.severity == com.jtn.frigateviewer.data.Severity.ALERT
                }
            } finally {
                // ActivityScenario identifies the launched activity by its original intent.
                activity.intent = launch
            }
        }
    }

    @Test
    fun anotherAppNamingACameraOnlyOpensTheApp() {
        useServer()
        val forged = Intent(context, MainActivity::class.java)
            .putExtra(CameraWidget.EXTRA_CAMERA, "driveway")
            .putExtra(WidgetLaunch.EXTRA_TOKEN, "guessed")

        ActivityScenario.launch<MainActivity>(forged).use {
            // The camera list, not the camera's own screen.
            awaitLooper(what = "the camera list") {
                compose.onAllNodes(hasContentDescription("Driveway", substring = true)).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("Activity · last 24 hours").assertDoesNotExist()
            compose.onNodeWithContentDescription("Back").assertDoesNotExist()
        }
    }

    @Test
    fun theWidgetsCameraWaitsBeneathTheLockAndIsThereOnUnlock() {
        var answer: ((Boolean, String?) -> Unit)? = null
        useServer(appLock = true) { answer = it }

        ActivityScenario.launch<MainActivity>(widgetIntent()).use {
            awaitText("Frigate is locked")
            awaitLooper { answer != null }
            compose.onNodeWithText("Activity · last 24 hours").assertDoesNotExist()

            answer?.invoke(true, null)

            awaitText("Activity · last 24 hours")
            compose.onNodeWithText("Frigate is locked").assertDoesNotExist()
        }
    }

    @Test
    fun viewingACameraPublishesItsTimelineAndAWarmLaunchRechecksADeletedCamera() {
        useServer()
        val launcher = context.getSystemService(ShortcutManager::class.java)
        ActivityScenario.launch<MainActivity>(widgetIntent()).use { scenario ->
            awaitText("Activity · last 24 hours")
            awaitLooper(what = "recent camera shortcut") { launcher.dynamicShortcuts.size == 1 }
            val intent = requireNotNull(launcher.dynamicShortcuts.single().intent)
            serverRule.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) =
                    if (request.url.encodedPath == "/api/fork/app/config") json("""{"cameras":{}}""") else routes.dispatch(request)
            }
            lateinit var activity: MainActivity
            scenario.onActivity { activity = it }
            val launch = activity.intent
            try {
                InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(activity, intent)
                awaitText("No cameras")
                assertEquals("Camera unavailable", ShadowToast.getTextOfLatestToast())
                compose.onNodeWithContentDescription("Back").assertDoesNotExist()
                awaitLooper(what = "removed launcher shortcut") { launcher.dynamicShortcuts.isEmpty() }
            } finally {
                // ActivityScenario identifies its activity at teardown by its original launch intent.
                activity.intent = launch
            }
        }
    }

    private fun timelineIntent() = Intent(context, MainActivity::class.java)
        .setAction("com.jtn.frigateviewer.RECENT_TIMELINE").setIdentifier("old")

    @Test
    fun reopeningFromRecentsDoesNotReplaySearch() {
        useServer()
        val history = Intent(context, MainActivity::class.java).setAction("com.jtn.frigateviewer.SEARCH")
            .addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)
        ActivityScenario.launch<MainActivity>(history).use {
            awaitLooper(what = "camera list from Recents") {
                compose.onAllNodes(hasContentDescription("Driveway", substring = true)).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithContentDescription("Back").assertDoesNotExist()
        }
    }

    @Test
    fun timelineShortcutReportsAnUnreachableRecorder() {
        useServer()
        serverRule.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) =
                if (request.url.encodedPath == "/api/fork/app/config") json("{}", 503) else routes.dispatch(request)
        }
        ActivityScenario.launch<MainActivity>(timelineIntent()).use {
            awaitLooper(what = "offline timeline notice") {
                compose.mainClock.advanceTimeByFrame()
                ShadowToast.getTextOfLatestToast() == context.getString(R.string.shortcut_camera_offline)
            }
            compose.onNodeWithContentDescription("Back").assertDoesNotExist()
        }
    }

    @Test
    fun openingSettingsCancelsAPendingTimelineShortcut() {
        useServer()
        val release = CountDownLatch(1)
        serverRule.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.url.encodedPath == "/api/fork/app/config") check(release.await(15, TimeUnit.SECONDS))
                return routes.dispatch(request)
            }
        }
        ActivityScenario.launch<MainActivity>(timelineIntent()).use { scenario ->
            lateinit var vm: AppViewModel
            scenario.onActivity { vm = ViewModelProvider(it)[AppViewModel::class.java] }
            try {
                awaitText("Settings")
                compose.onNodeWithText("Settings").performClick()
                awaitText("Appearance")
            } finally {
                release.countDown()
            }
            awaitLooper(what = "fresh camera list after leaving") { vm.startup.confirmed != null }
            compose.waitForIdle()
            compose.onNodeWithText("Appearance").assertExists()
            assertEquals(null, ShadowToast.getTextOfLatestToast())
        }
    }

    @Test
    fun signedOutShortcutWaitsAtSignInThenOpensSearch() {
        useServer()
        runBlocking { context.container.settingsStore.clearSession() }
        val intent = Intent(context, MainActivity::class.java).setAction("com.jtn.frigateviewer.SEARCH")
        ActivityScenario.launch<MainActivity>(intent).use {
            awaitText("Connect")
            compose.onNodeWithText("Search").assertDoesNotExist()
            compose.onNodeWithText("Connect").performScrollTo().performClick()
            awaitText("Connect anyway")
            compose.onNodeWithText("Connect anyway").performClick()
            awaitText("Search")
            compose.onNodeWithContentDescription("Back").assertExists()
        }
    }

    @Test
    fun searchShortcutWaitsForUnlock() {
        var answer: ((Boolean, String?) -> Unit)? = null
        useServer(appLock = true) { answer = it }
        val intent = Intent(context, MainActivity::class.java).setAction("com.jtn.frigateviewer.SEARCH")
        ActivityScenario.launch<MainActivity>(intent).use {
            awaitText("Frigate is locked")
            awaitLooper { answer != null }
            compose.onNodeWithContentDescription("Back").assertDoesNotExist()
            answer?.invoke(true, null)
            awaitText("Search")
            compose.onNodeWithContentDescription("Back").assertExists()
        }
    }

    @Test
    fun theStatusBarsIconsStayLightOnTheDarkThemesInLightMode() {
        useServer()

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val bars = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
                assertFalse(bars.isAppearanceLightStatusBars)
                assertFalse(bars.isAppearanceLightNavigationBars)
            }
        }
    }

    @Test
    @Config(qualifiers = "notnight")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun coldLaunchShowsTheSavedPaletteInSystemLightMode() = assertColdLaunchPalette()

    @Test
    @Config(qualifiers = "night")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun coldLaunchShowsTheSavedPaletteInSystemDarkMode() = assertColdLaunchPalette()

    private fun assertColdLaunchPalette() {
        val container = installTestContainer(temp.root, scope)
        runBlocking { container.settingsStore.update { it.copy(theme = AppTheme.OCEAN.id) } }
        ActivityScenario.launch(MainActivity::class.java).use {
            awaitText("Connect")
            val pixels = compose.onRoot().captureToImage().toPixelMap()
            assertEquals(AppTheme.OCEAN.colors.background, pixels[4, pixels.height / 2])
        }
        // The next launch paints the window before its new view model can read the saved session.
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity {
                val background = it.window.decorView.background as ColorDrawable
                assertEquals(AppTheme.OCEAN.colors.background.toArgb(), background.color)
            }
        }
    }

    /** Widget [id] on the home screen, last updated at [updatedAt]. */
    private fun placeWidget(id: Int, updatedAt: Long) {
        val info = AppWidgetProviderInfo().apply { provider = ComponentName(context, CameraWidget::class.java) }
        shadowOf(AppWidgetManager.getInstance(context)).addBoundWidget(id, info)
        runBlocking { WidgetUpdates(context).local(intArrayOf(id)) }
        WidgetChoices(context).markUpdated(id, updatedAt)
    }

    /** The widgets asked to update since the last call, by ID. */
    private fun widgetUpdates(): List<Int> {
        val app = shadowOf(context as Application)
        val sent = app.broadcastIntents.filter { it.action == AppWidgetManager.ACTION_APPWIDGET_UPDATE }
        app.clearBroadcastIntents()
        return sent.flatMap { it.getIntArrayExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS)?.toList().orEmpty() }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun leavingTheAppRefreshesEveryBadgeEvenWhenTheVisitStartedWithAFreshPicture() {
        useServer()
        val config = Configuration.Builder().setExecutor(SynchronousExecutor()).setTaskExecutor(SynchronousExecutor()).build()
        WorkManagerTestInitHelper.initializeTestWorkManager(context, config)
        val frame = jpegBytes()
        serverRule.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = if (request.url.encodedPath.endsWith("/latest.jpg")) {
                MockResponse.Builder().body(Buffer().write(frame)).build()
            } else {
                routes.dispatch(request)
            }
        }
        try {
            placeWidget(1, updatedAt = 0)
            WidgetChoices(context)[1] = WidgetChoice("driveway", "Driveway")
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val jobs = WorkManager.getInstance(context).getWorkInfosByTagFlow(WidgetWorker::class.java.name)
                val queued = runBlocking { withTimeout(5_000) { jobs.first { it.isNotEmpty() }.single() } }
                WorkManagerTestInitHelper.getTestDriver(context)!!.setAllConstraintsMet(queued.id)
                runBlocking { withTimeout(10_000) { jobs.first { it.single().state.isFinished } } }
                assertTrue(WidgetChoices(context).updatedWithin(1, CameraWidget.FRESH_MS))
                widgetUpdates()
                scenario.moveToState(Lifecycle.State.CREATED)
                assertEquals(listOf(1), widgetUpdates())
            }
        } finally {
            WorkManagerTestInitHelper.closeWorkDatabase()
        }
    }

    @Test
    fun aVideoFloatingInItsWindowPutsTheRefreshOffUntilTheWindowCloses() {
        useServer()
        placeWidget(3, updatedAt = 0)

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            widgetUpdates()
            scenario.onActivity { it.enterPictureInPictureMode(PictureInPictureParams.Builder().build()) }
            scenario.moveToState(Lifecycle.State.CREATED)
            assertEquals("Still in use", emptyList<Int>(), widgetUpdates())

            scenario.onActivity { it.onPictureInPictureModeChanged(false, it.resources.configuration) }
            assertEquals(listOf(3), widgetUpdates())
        }
    }

    @Test
    fun requireUnlockKeepsTheViewerOutOfScreenCaptureUntilItIsTurnedOff() {
        var answer: ((Boolean, String?) -> Unit)? = null
        useServer(appLock = true) { answer = it }

        ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java)).use { scenario ->
            awaitText("Frigate is locked")
            awaitLooper { answer != null }
            assertTrue("Locked", scenario.secure())

            answer?.invoke(true, null)
            awaitCameraList()
            assertTrue("Unlocked, what it shows stays protected", scenario.secure())

            lateinit var vm: AppViewModel
            scenario.onActivity { vm = ViewModelProvider(it)[AppViewModel::class.java] }
            vm.setAppLock(false)
            awaitLooper(what = "the setting saved") { !vm.appLock }
            awaitLooper(what = "capture allowed again") {
                compose.mainClock.advanceTimeByFrame()
                !scenario.secure()
            }
        }
    }

    @Test
    fun withoutRequireUnlockScreenCaptureIsAllowed() {
        useServer()

        ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java)).use { scenario ->
            awaitCameraList()
            assertFalse(scenario.secure())
        }
    }

    /** Whether screenshots, screen recording and Recents see only a blank window. */
    private fun ActivityScenario<MainActivity>.secure(): Boolean {
        var flags = 0
        onActivity { flags = it.window.attributes.flags }
        return flags and WindowManager.LayoutParams.FLAG_SECURE != 0
    }

    private fun awaitCameraList() = awaitLooper(what = "the camera list") {
        compose.onAllNodes(hasContentDescription("Driveway", substring = true)).fetchSemanticsNodes().isNotEmpty()
    }

    /** Waits for [text], running the main looper, where the view model's work resumes after each request. */
    private fun awaitText(text: String, timeoutMs: Long = 10_000) =
        awaitLooper(timeoutMs, text) { compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty() }

    private fun awaitLooper(timeoutMs: Long = 10_000, what: String = "the condition", condition: () -> Boolean) =
        waitOnMain(what, timeoutMs, condition = condition)
}
