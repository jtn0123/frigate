package com.jtn.frigateviewer.alerts

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertLeftPositionInRootIsEqualTo
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import com.jtn.frigateviewer.awaitValue
import com.jtn.frigateviewer.data.ReviewData
import com.jtn.frigateviewer.data.ReviewItem
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.Session
import com.jtn.frigateviewer.data.Severity
import com.jtn.frigateviewer.installTestContainer
import com.jtn.frigateviewer.runMainLooper
import com.jtn.frigateviewer.ui.AppViewModel
import com.jtn.frigateviewer.ui.Overlay
import com.jtn.frigateviewer.ui.Tab
import com.jtn.frigateviewer.ui.awaitMain
import com.jtn.frigateviewer.ui.awaitText
import com.jtn.frigateviewer.ui.json
import com.jtn.frigateviewer.waitOnMain
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import mockwebserver3.junit4.MockWebServerRule
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class AlertSettingsTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val server = MockWebServerRule()

    @get:Rule val temp = TemporaryFolder()
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val store by lazy { installTestContainer(temp.root, scope).settingsStore }
    private val yard = ReviewItem("event-1", "yard", 100.0, severity = "alert", thumbPath = "")

    private val markRequests = java.util.concurrent.ConcurrentLinkedQueue<String>()
    private var pending by mutableStateOf<AlertTarget?>(null)
    private var model: AppViewModel? = null

    @After
    fun tearDown() {
        model?.viewModelScope?.cancel()
        scope.cancel()
    }

    @Test
    fun openingSettingsNeverAsksAndOnlyGrantingAnExplicitCameraRequestEnablesAlerts() {
        val saved = runBlocking { store.save(ServerSettings(baseUrl = server.server.url("/").toString())) }
        val session = Session(saved)
        var requests = 0
        var code = 0
        val registry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(
                requestCode: Int,
                contract: ActivityResultContract<I, O>,
                input: I,
                options: ActivityOptionsCompat?,
            ) {
                assertEquals(Manifest.permission.POST_NOTIFICATIONS, input)
                requests++
                code = requestCode
            }
        }
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = registry
        }
        compose.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                val settings by store.settings.collectAsState(session.settings)
                AlertSettings(session.apply { applySettings(settings) }, store.alerts, String::uppercase)
            }
        }
        compose.onNodeWithText("Choose cameras").assertExists()
        compose.onNodeWithText("Off").assertExists()
        assertEquals(0, server.server.requestCount)
        server.server.enqueue(
            MockResponse.Builder().addHeader("Date", "Thu, 01 Jan 1970 00:01:40 GMT")
                .body("""{"allowed_cameras":["yard"]}""").build(),
        )
        val app = ApplicationProvider.getApplicationContext<Application>()
        val manager = app.getSystemService(NotificationManager::class.java)
        compose.onNodeWithText("Choose cameras").performClick()
        compose.awaitText("YARD")
        compose.onNodeWithText("No successful check yet").assertDoesNotExist()
        assertNull(manager.getNotificationChannel("camera_alerts"))
        val toggle = compose.onNodeWithText("YARD")
        toggle.assertIsOff()
        assertEquals(0, requests)
        toggle.performClick()
        assertEquals(1, requests)
        compose.runOnIdle { registry.dispatchResult(code, false) }
        toggle.assertIsOff()
        assertNull(manager.getNotificationChannel("camera_alerts"))
        compose.onNodeWithText("Allow notifications in Android settings").assertExists()
        toggle.performClick()
        assertEquals(2, requests)
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        compose.runOnIdle { registry.dispatchResult(code, true) }
        compose.awaitText("Alert notifications on")
        compose.onNodeWithText("No successful check yet").assertExists()
        assertSilentChannelCreated(manager)
        toggle.assertIsOn()
        val enabled = savedSettings().cameraAlerts.getValue("yard")
        assertTrue(enabled.enabledServerMs!! in 100_000L..160_000L)
        saveObjectFiltersWithKeyboardAndButton()
        assertChannelPreservedAcrossOptOut(manager, toggle)
        assertEquals(2, requests)
    }

    private fun assertSilentChannelCreated(manager: NotificationManager) {
        val channel = manager.getNotificationChannel("camera_alerts")
        assertNotNull(channel)
        assertEquals(NotificationManager.IMPORTANCE_LOW, channel.importance)
        assertFalse(channel.canShowBadge())
        assertNull(channel.sound)
        assertTrue(manager.activeNotifications.isEmpty())
    }

    private fun assertChannelPreservedAcrossOptOut(
        manager: NotificationManager,
        toggle: androidx.compose.ui.test.SemanticsNodeInteraction,
    ) {
        // Turning all cameras off keeps user-tuned channel settings and posts no notification.
        manager.getNotificationChannel("camera_alerts")!!.importance = NotificationManager.IMPORTANCE_DEFAULT
        toggle.performClick()
        compose.awaitText("Alert notifications off")
        compose.onNodeWithText("No successful check yet").assertDoesNotExist()
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, manager.getNotificationChannel("camera_alerts")?.importance)
        assertTrue(manager.activeNotifications.isEmpty())
        toggle.performClick()
        compose.awaitText("Alert notifications on")
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, manager.getNotificationChannel("camera_alerts")?.importance)
        assertTrue(manager.activeNotifications.isEmpty())
        toggle.performClick()
        compose.awaitText("Alert notifications off")
    }

    private fun savedSettings() = store.settings.awaitValue("saved alert settings", between = { runMainLooper() })

    private fun saveObjectFiltersWithKeyboardAndButton() {
        compose.onNodeWithText("Objects: All").performClick()
        compose.onNodeWithText("Object labels").performTextInput("person, car")
        compose.onNodeWithContentDescription("Clear object labels").performClick()
        compose.onNodeWithText("Object labels").performTextInput("person, car")
        compose.onNodeWithText("Object labels").performImeAction()
        compose.awaitText("Objects: person, car")
        compose.onNodeWithText("1 camera on").assertExists()
        val cursor = savedSettings().cameraAlerts.getValue("yard")
        assertEquals(setOf("person", "car"), cursor.objects)
        val enabledAt = requireNotNull(cursor.enabledServerMs)
        val person = yard.copy(startTime = enabledAt / 1000.0 + 1, data = ReviewData(objects = listOf("person-verified")))
        val page = listOf(person, person.copy(id = "dog", data = ReviewData(objects = listOf("dog"))))
        assertEquals(1, cursor.advance("yard", page, enabledAt + 2000, 0).count)
        compose.onNodeWithText("Objects: person, car").performClick()
        compose.onNodeWithContentDescription("Clear object labels").performClick()
        compose.onNodeWithText("Object labels").performTextInput("dog")
        compose.onNodeWithText("Done").performClick()
        compose.awaitText("Objects: dog")
        assertEquals(setOf("dog"), savedSettings().cameraAlerts.getValue("yard").objects)
    }

    @Test
    fun cameraAccessFailureOffersRetryAndTheClosedRowKeepsItsSummary() {
        val saved = runBlocking { store.save(ServerSettings(baseUrl = server.server.url("/").toString())) }
        server.server.enqueue(json("{}", code = 503))
        server.server.enqueue(json("""{"allowed_cameras":["yard"]}"""))
        val session = Session(saved)
        compose.setContent { AlertSettings(session, store.alerts, String::uppercase) }
        fun row() = compose.onNodeWithText("Choose cameras")
        fun actionLabel() = row().fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsActions.OnClick].label
        assertEquals("Expand camera alerts", actionLabel())
        row().performClick()
        compose.awaitText("Could not check camera access.")
        compose.onNodeWithText("Retry").performClick()
        compose.awaitText("YARD")
        compose.onNodeWithText("YARD").assertIsOff()
        assertEquals("Collapse camera alerts", actionLabel())
        row().performClick()
        compose.onNodeWithText("YARD").assertDoesNotExist()
        compose.onNodeWithText("Off").assertExists()
        assertTrue(savedSettings().cameraAlerts.isEmpty())
    }

    @Test
    fun changingTheAlertSwitchPublishesTheStoredChoiceToTheViewModel() {
        val target = historicalAlert()
        val vm = newModel()
        compose.setContent {
            vm.session?.let { session -> AlertSettings(session, vm.alertPreferences, String::uppercase) }
        }
        compose.awaitText("Choose cameras")
        compose.onNodeWithText("Choose cameras").performClick()
        compose.awaitText("No successful check yet")
        runBlocking { store.update { it.copy(lastAlertCheckMs = 100_000L) } }
        compose.awaitText("Last checked", substring = true)
        compose.awaitText("Turn off alerts for YARD")
        compose.onNodeWithText("Turn off alerts for YARD").performClick()
        compose.awaitText("Alert notifications off")
        compose.onNodeWithText("Last checked", substring = true).assertDoesNotExist()
        assertEquals(target.generation, vm.savedSettings.generation)
        assertTrue(vm.savedSettings.cameraAlerts.isEmpty())
        assertTrue(vm.savedSettings === vm.session!!.settings)
    }

    @Test
    fun blockedChannelShowsPausedSelectionsAndAndroidSettings() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val manager = app.getSystemService(android.app.NotificationManager::class.java)
        manager.createNotificationChannel(
            android.app.NotificationChannel("camera_alerts", "Alerts", android.app.NotificationManager.IMPORTANCE_NONE),
        )
        runBlocking {
            val saved = store.save(ServerSettings(baseUrl = server.server.url("/").toString()))
            store.alerts.setEnabled(saved, "yard", true, 100_000)
        }
        val session = Session(savedSettings())
        server.server.enqueue(json("""{"allowed_cameras":["yard"]}"""))
        compose.setContent {
            val settings by store.settings.collectAsState(session.settings)
            AlertSettings(session.apply { applySettings(settings) }, store.alerts, String::uppercase)
        }
        compose.onNodeWithText("Paused").assertExists()
        compose.onNodeWithText("Choose cameras").performClick()
        compose.awaitText("Paused by Android notification settings")
        compose.onNodeWithText("YARD").assertIsOff()
        for (action in listOf("Allow notifications in Android settings", "Turn off alerts for YARD")) {
            compose.onNodeWithText(action).assertLeftPositionInRootIsEqualTo(4.dp)
        }
        compose.onNodeWithText("Turn off alerts for YARD").performClick()
        compose.awaitText("Alert notifications off")
    }

    @Test
    fun requireUnlockPausesTheClosedSummaryWhileKeepingTheCameraSelection() {
        shadowOf(ApplicationProvider.getApplicationContext<Application>()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val session =
            Session(
                ServerSettings(baseUrl = server.server.url("/").toString(), appLock = true, cameraAlerts = mapOf("yard" to AlertCursor(0))),
            )
        compose.setContent { AlertSettings(session, store.alerts, String::uppercase) }
        compose.onNodeWithText("Paused").assertExists()
        compose.runOnIdle { session.applySettings(session.settings.copy(appLock = false)) }
        compose.onNodeWithText("1 camera on").assertExists()
    }

    @Test
    fun notificationStillOpensTheHistoricalReviewAfterChangingItsObjectFilter() {
        val target = historicalAlert()
        val vm = newModel()
        waitOnMain("saved session restoration") { vm.loaded }
        assertEquals(target.generation, vm.session?.settings?.generation)
        assertEquals(setOf("car"), vm.session?.settings?.cameraAlerts?.get("yard")?.objects)
        deliver(target, vm)
        assertOpened(vm)
        assertTrue(vm.nav.back())
        assertFalse(vm.nav.back())
        assertEquals(Tab.REVIEW, vm.nav.tab)
        assertEquals("yard", vm.cameraFilter)
        assertEquals(Severity.ALERT, vm.severity)
    }

    @Test
    fun coldNotificationWaitsForSettingsRestorationBeforeOpeningTheEvent() {
        val target = historicalAlert()
        val writing = CountDownLatch(1)
        val release = CountDownLatch(1)
        // Keep the startup settings read behind an in-flight DataStore transaction.
        scope.launch {
            store.update {
                writing.countDown()
                check(release.await(10, TimeUnit.SECONDS)) { "Startup settings write was never released" }
                it
            }
        }
        val vm: AppViewModel
        try {
            assertTrue("settings write started", writing.await(5, TimeUnit.SECONDS))
            vm = newModel()
            deliver(target, vm)
            compose.runOnIdle {
                assertFalse(vm.loaded)
                assertEquals(target, pending)
            }
        } finally {
            release.countDown()
        }
        compose.awaitMain(what = "cold session restoration") { vm.loaded }
        assertOpened(vm)
    }

    private fun newModel() = AppViewModel(SavedStateHandle(), store).also { model = it }

    private fun deliver(target: AlertTarget, vm: AppViewModel) {
        pending = target
        compose.setContent { OpenCameraAlert(pending, vm) { pending = null } }
    }

    private fun assertOpened(vm: AppViewModel) {
        compose.awaitMain(what = "notification consumption") { pending == null }
        compose.awaitMain(what = "mark on open") { markRequests.isNotEmpty() && vm.reviewStore.pendingMarks.isEmpty() }
        assertEquals(listOf("""{"ids":["event-1"],"reviewed":true}"""), markRequests.toList())
        assertEquals(yard.copy(reviewed = true), vm.reviewById(yard.id))
        assertEquals(listOf(Overlay.Event(yard.id)), vm.nav.overlays)
    }

    private fun historicalAlert(): AlertTarget {
        server.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
                "/api/reviews/viewed" -> {
                    markRequests.add(request.body!!.utf8())
                    json("{}")
                }
                "/api/review/event-1" -> json(Json.encodeToString(yard))
                "/api/profile" -> json("""{"allowed_cameras":["yard"]}""")
                "/api/config" -> json("""{"cameras":{"yard":{}}}""")
                "/api/review" -> json("[]")
                else -> json("{}")
            }
        }
        val saved = runBlocking {
            store.save(ServerSettings(baseUrl = server.server.url("/").toString())).also {
                store.update { it.copy(cameraAlerts = mapOf("yard" to AlertCursor(0, latestId = yard.id))) }
                store.alerts.setObjects(it, "yard", setOf("car"), 200_000L)
            }
        }
        return AlertTarget(saved.generation, "yard", yard.id)
    }
}
