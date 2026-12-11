package com.jtn.frigateviewer.ui

import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.jtn.frigateviewer.data.Remote
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import mockwebserver3.RecordedRequest
import mockwebserver3.junit4.MockWebServerRule
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class HealthActionsScreenTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val serverRule = MockWebServerRule()

    @get:Rule val temp = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val healthJson = javaClass.classLoader!!.getResource("health.json")!!.readText()
    private val historyJson = javaClass.classLoader!!.getResource("health_history.json")!!.readText()

    private val config = """
        {
          "cameras": {
            "front_porch": {"friendly_name": "Front porch"},
            "back_yard": {"friendly_name": "Back yard"},
            "side_gate": {"friendly_name": "Side gate"},
            "shed_cam": {"friendly_name": "Shed cam", "enabled": false}
          }
        }
    """.trimIndent()

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun launchWithRole(
        role: String?,
        historyResponse: (RecordedRequest) -> mockwebserver3.MockResponse? = { json("{}", code = 404) },
        onRestartRequest: (RecordedRequest) -> mockwebserver3.MockResponse = { json("""{"success":true}""") },
    ): AppViewModel = compose.showApp(serverRule.server, temp.root, scope) { request ->
        when (request.url.encodedPath) {
            "/api/profile" -> if (role != null) json("""{"username":"user","role":"$role"}""") else json("{}", code = 503)
            "/api/fork/app/config" -> json(config)
            "/api/fork/app/health" -> json(healthJson)
            "/api/fork/app/health/history" -> historyResponse(request)
            "/api/restart" -> onRestartRequest(request)
            else -> null
        }
    }

    @Test
    fun viewerNeverSeesAdminActionsWhileShareRemainsVisible() {
        val viewerVm = launchWithRole(role = "viewer")
        compose.awaitMain { viewerVm.controls.adminRole == false }
        compose.runOnIdle { viewerVm.nav.push(Overlay.Health) }
        compose.awaitText("1 problem, 2 things need attention")

        compose.onNodeWithText("Share report").performScrollTo().assertExists()
        compose.onNodeWithText("Restart Frigate").assertDoesNotExist()
        compose.onNodeWithText("Open full system page").assertDoesNotExist()
    }

    @Test
    fun unknownRoleWhenProfileFailsHidesAdminActionsAndKeepsShareReport() {
        val vm = launchWithRole(role = null)
        compose.runOnIdle { vm.nav.push(Overlay.Health) }
        compose.awaitText("1 problem, 2 things need attention")
        assertNull("Profile 503 leaves adminRole unknown", vm.controls.adminRole)

        compose.onNodeWithText("Share report").performScrollTo().assertExists()
        compose.onNodeWithText("Restart Frigate").assertDoesNotExist()
        compose.onNodeWithText("Open full system page").assertDoesNotExist()
    }

    @Test
    fun adminRestartConfirmNamesServerCancelSendsNothingConfirmPostsOnceAndShowsRestarting() {
        val restartCalls = AtomicInteger(0)
        val vm = launchWithRole(role = "admin", onRestartRequest = { req ->
            if (req.method == "POST") restartCalls.incrementAndGet()
            json("""{"success":true}""")
        })
        compose.awaitMain { vm.controls.isAdmin }
        compose.runOnIdle { vm.nav.push(Overlay.Health) }
        compose.awaitText("1 problem, 2 things need attention")

        compose.onNodeWithText("Open full system page").performScrollTo().assertExists()
        compose.onNodeWithText("Restart Frigate").performScrollTo().performClick()

        val expectedHost = serverRule.server.hostName
        compose.onNodeWithText(
            "Restart Frigate on $expectedHost? Live view and recording stop for about a minute.",
        ).assertExists()

        compose.onNodeWithText("Cancel").performClick()
        assertEquals(0, restartCalls.get())

        compose.onNodeWithText("Restart Frigate").performScrollTo().performClick()
        compose.onNodeWithText("Restart").performClick()
        compose.awaitMain { restartCalls.get() == 1 && vm.healthRestart.state is RestartState.Restarting }
        compose.onNodeWithText("Live view and recording will resume in about a minute.").assertExists()
    }

    @Test
    fun adminRestartFailureShowsShortErrorWithoutAutoRetry() {
        val restartCalls = AtomicInteger(0)
        val vm = launchWithRole(role = "admin", onRestartRequest = { req ->
            if (req.method == "POST") restartCalls.incrementAndGet()
            json("""{"success":false}""", code = 500)
        })
        compose.awaitMain { vm.controls.isAdmin }
        compose.runOnIdle { vm.nav.push(Overlay.Health) }
        compose.awaitText("1 problem, 2 things need attention")

        compose.onNodeWithText("Restart Frigate").performScrollTo().performClick()
        compose.onNodeWithText("Restart").performClick()
        compose.awaitMain { vm.healthRestart.state is RestartState.Failed }
        assertEquals(1, restartCalls.get())
        compose.onNodeWithText("Could not restart Frigate:", substring = true).performScrollTo().assertExists()
    }

    @Test
    fun sparklinesRenderWithHistoryLabelAndRangeSwitchFetchesNewRange() {
        val requestedRanges = CopyOnWriteArrayList<String>()
        val vm = launchWithRole(
            role = "admin",
            historyResponse = { req ->
                val range = req.url.queryParameter("range") ?: "24h"
                requestedRanges += range
                json(historyJson.replace("\"24h\"", "\"$range\""))
            },
        )
        compose.runOnIdle { vm.nav.push(Overlay.Health) }
        compose.awaitText("1 problem, 2 things need attention")
        compose.awaitMain { vm.healthHistory.history != null }

        compose.onNodeWithText("History").performScrollTo().assertExists()
        compose.onNodeWithContentDescription("History, last 24 hours").performScrollTo().assertExists()
        compose.onNode(hasContentDescription("CPU over the last 24 hours,", substring = true)).performScrollTo().assertExists()
        compose.onNode(hasContentDescription("Memory over the last 24 hours,", substring = true)).performScrollTo().assertExists()
        compose.onNode(hasContentDescription("Coral over the last 24 hours,", substring = true)).performScrollTo().assertExists()

        compose.onNodeWithContentDescription("History, last hour").performScrollTo().performClick()
        compose.awaitMain { "1h" in requestedRanges }
        compose.onNode(hasContentDescription("CPU over the last hour,", substring = true)).performScrollTo().assertExists()
    }

    @Test
    fun history404HidesSwitchAndSparklinesWithoutAffectingVerdict() {
        val vm = launchWithRole(role = "admin", historyResponse = { json("{}", code = 404) })
        compose.runOnIdle { vm.nav.push(Overlay.Health) }
        compose.awaitText("1 problem, 2 things need attention")
        compose.awaitMain { vm.healthHistory.history != null }

        compose.onNodeWithText("History").assertDoesNotExist()
        compose.onNodeWithContentDescription("History, last 24 hours").assertDoesNotExist()
        compose.onNode(hasContentDescription("CPU over the last", substring = true)).assertDoesNotExist()
    }

    @Test
    fun settingsRowFetchesOnceWithoutPollingAndFallsBackWhenRefreshFails() {
        val healthCalls = AtomicInteger(0)
        val failHealth = AtomicBoolean(false)
        val vm = compose.showApp(serverRule.server, temp.root, scope) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/config" -> json(config)
                "/api/fork/app/health" -> {
                    healthCalls.incrementAndGet()
                    if (failHealth.get()) json("{}", code = 500) else json(healthJson)
                }
                else -> null
            }
        }
        compose.runOnIdle { vm.nav.tab = Tab.SETTINGS }
        compose.awaitText("1 problem, 2 warnings")
        assertEquals(1, healthCalls.get())

        // Advancing past three main health poll intervals must not trigger any polling loop.
        com.jtn.frigateviewer.runMainLooper(HEALTH_REFRESH_MS * 3 + 50)
        compose.waitForIdle()
        assertEquals("Settings does not poll", 1, healthCalls.get())

        // Leaving and reopening Settings when the server fails must NOT show the old verdict.
        failHealth.set(true)
        compose.runOnIdle { vm.nav.tab = Tab.CAMERAS }
        compose.waitForIdle()
        compose.runOnIdle { vm.nav.tab = Tab.SETTINGS }
        compose.awaitMain { healthCalls.get() >= 2 && vm.health.status.cachedAt != null }
        compose.onNodeWithText("Uptime, load, detectors and cameras").performScrollTo().assertExists()
    }

    @Test
    fun cameraDetailFetchesOnOpenRefreshesAtTwoMinuteBoundaryAndOpensHealth() {
        val healthCalls = AtomicInteger(0)
        val vm = compose.showApp(serverRule.server, temp.root, scope) { request ->
            when (request.url.encodedPath) {
                "/api/profile" -> json("""{"username":"user","role":"viewer"}""")
                "/api/fork/app/config" -> json(config)
                "/api/fork/app/health" -> {
                    healthCalls.incrementAndGet()
                    json(healthJson)
                }
                else -> null
            }
        }
        compose.runOnIdle { vm.nav.push(Overlay.CameraDetail("back_yard")) }
        compose.awaitMain { vm.health.value is Remote.Ready }
        assertEquals(1, healthCalls.get())
        compose.onNodeWithText("Unstable connection", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Working", substring = true).assertDoesNotExist()

        // Warning camera reuses the fresh summary and refreshes at the 2-minute freshness boundary.
        compose.runOnIdle { vm.nav.replace(Overlay.CameraDetail("side_gate")) }
        compose.awaitText("Unstable connection · 7 freezes in the last hour")
        assertEquals("Reuses fresh summary without extra request", 1, healthCalls.get())

        compose.mainClock.advanceTimeBy(HEALTH_FRESH_MAX_AGE_MS + 100)
        compose.awaitMain(what = "2-minute camera detail health refresh") { healthCalls.get() >= 2 }
        assertTrue(healthCalls.get() >= 2)
        compose.onNodeWithText("Unstable connection · 7 freezes in the last hour").performClick()
        compose.runOnIdle { assertEquals(Overlay.Health, vm.nav.overlays.last()) }
    }
}
