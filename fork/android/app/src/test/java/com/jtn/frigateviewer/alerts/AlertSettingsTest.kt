package com.jtn.frigateviewer.alerts

import android.Manifest
import android.app.Application
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import com.jtn.frigateviewer.data.ReviewData
import com.jtn.frigateviewer.data.ReviewItem
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.Session
import com.jtn.frigateviewer.data.Severity
import com.jtn.frigateviewer.installTestContainer
import com.jtn.frigateviewer.ui.AppViewModel
import com.jtn.frigateviewer.ui.Overlay
import com.jtn.frigateviewer.ui.Tab
import com.jtn.frigateviewer.ui.awaitMain
import com.jtn.frigateviewer.ui.awaitText
import com.jtn.frigateviewer.ui.json
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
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

@RunWith(RobolectricTestRunner::class)
class AlertSettingsTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val server = MockWebServerRule()

    @get:Rule val temp = TemporaryFolder()
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val store by lazy { installTestContainer(temp.root, scope).settingsStore }
    private val yard = ReviewItem("event-1", "yard", 100.0, severity = "alert", thumbPath = "")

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
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) { AlertSettings(session, String::uppercase) }
        }
        compose.onNodeWithText("Choose cameras").assertExists()
        assertEquals(0, server.server.requestCount)
        server.server.enqueue(json("""{"allowed_cameras":["yard"]}"""))
        compose.onNodeWithText("Choose cameras").performClick()
        compose.awaitText("YARD")
        val toggle = compose.onNodeWithText("YARD")
        toggle.assertIsOff()
        assertEquals(0, requests)
        toggle.performClick()
        assertEquals(1, requests)
        compose.runOnIdle { registry.dispatchResult(code, false) }
        toggle.assertIsOff()
        compose.onNodeWithText("Allow notifications in Android settings").assertExists()
        toggle.performClick()
        assertEquals(2, requests)
        shadowOf(ApplicationProvider.getApplicationContext<Application>()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        compose.runOnIdle { registry.dispatchResult(code, true) }
        compose.awaitText("Alert notifications on")
        toggle.assertIsOn()
        compose.onNodeWithText("Objects: All").performClick()
        compose.onNodeWithText("Object labels").performTextInput("person, car")
        compose.onNodeWithText("Done").performClick()
        compose.awaitText("Objects: person, car")
        val cursor = runBlocking { store.settings.first().cameraAlerts.getValue("yard") }
        assertEquals(setOf("person", "car"), cursor.objects)
        val person = yard.copy(startTime = cursor.enabledAtMs / 1000.0 + 1, data = ReviewData(objects = listOf("person-verified")))
        val page = listOf(person, person.copy(id = "dog", data = ReviewData(objects = listOf("dog"))))
        assertEquals(1, cursor.advance("yard", page, cursor.enabledAtMs + 2000, 0).count)
        toggle.performClick()
        compose.awaitText("Alert notifications off")
        assertEquals(2, requests)
    }

    @Test
    fun notificationOpensTheHistoricalReviewWithTheFilteredCameraListBehindIt() {
        server.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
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
            }
        }
        val vm = AppViewModel(SavedStateHandle(), store).also { model = it }
        var consumed = false
        compose.setContent { OpenCameraAlert(AlertTarget(saved.generation, "yard", yard.id), vm) { consumed = true } }
        compose.awaitMain { consumed && vm.reviewById(yard.id) != null }
        assertEquals(listOf(Overlay.Event(yard.id)), vm.nav.overlays)
        assertTrue(vm.nav.back())
        assertFalse(vm.nav.back())
        assertEquals(Tab.REVIEW, vm.nav.tab)
        assertEquals("yard", vm.cameraFilter)
        assertEquals(Severity.ALERT, vm.severity)
    }
}
