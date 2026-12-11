package com.jtn.frigateviewer.ui

import android.app.Application
import android.content.Intent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.jtn.frigateviewer.data.HealthHistory
import com.jtn.frigateviewer.data.HealthHistoryRange
import com.jtn.frigateviewer.data.HealthHistoryStatus
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.parseHealth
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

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
    fun viewerAndUnknownRoleNeverSeeAdminActionsWhileShareRemainsVisible() {
        val viewerVm = launchWithRole(role = "viewer")
        compose.awaitMain { viewerVm.controls.adminRole == false }
        compose.runOnIdle { viewerVm.nav.push(Overlay.Health) }
        compose.awaitText("1 problem, 2 things need attention")

        compose.onNodeWithText("Share report").performScrollTo().assertExists()
        compose.onNodeWithText("Restart Frigate").assertDoesNotExist()
        compose.onNodeWithText("Open full system page").assertDoesNotExist()
    }

    @Test
    fun unknownRoleAndAppTunnelHideAdminOrBrowserActionsAndDemotionClosesDialog() {
        val base = parseHealth(healthJson).let { it.copy(service = it.service.copy(restarts24h = 2)) }
        var isAdmin by mutableStateOf(false)
        var usingAppTunnel by mutableStateOf(true)
        var summary by mutableStateOf(base)

        compose.setContent {
            FrigateTheme {
                HealthScreen(
                    health = Remote.Ready(summary),
                    cameraLabel = { it.replace('_', ' ').replaceFirstChar(Char::uppercase) },
                    onRetry = {},
                    onBack = {},
                    isAdmin = isAdmin,
                    usingAppTunnel = usingAppTunnel,
                    serverBaseUrl = "https://nvr.lan:8971/",
                )
            }
        }
        // Unknown/non-admin role hides Restart and Open full system page; restarts_24h shows in System card.
        compose.onNodeWithText("Restarted 2 times in the last day").performScrollTo().assertExists()
        compose.onNodeWithText("Restart Frigate").assertDoesNotExist()
        compose.onNodeWithText("Open full system page").assertDoesNotExist()

        // Admin over app-only tunnel sees Restart Frigate but NOT Open full system page.
        compose.runOnIdle { isAdmin = true }
        compose.onNodeWithText("Restart Frigate").performScrollTo().assertExists()
        compose.onNodeWithText("Open full system page").assertDoesNotExist()

        // Open confirm dialog, then demote to viewer via summary.role -> dialog closes and does not reopen.
        compose.onNodeWithText("Restart Frigate").performScrollTo().performClick()
        compose.onNodeWithText("Restart Frigate?").assertExists()
        compose.runOnIdle { summary = base.copy(role = "viewer") }
        compose.onNodeWithText("Restart Frigate?").assertDoesNotExist()
        compose.onNodeWithText("Restart Frigate").assertDoesNotExist()

        compose.runOnIdle {
            summary = base.copy(role = "admin")
            usingAppTunnel = false
        }
        compose.onNodeWithText("Restart Frigate?").assertDoesNotExist()
        compose.onNodeWithText("Open full system page").performScrollTo().assertExists()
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
    fun history404HidesSwitchAndSparklinesWhileOkWithUnderThreePointsKeepsSwitch() {
        val vm = launchWithRole(role = "admin", historyResponse = { json("{}", code = 404) })
        compose.runOnIdle { vm.nav.push(Overlay.Health) }
        compose.awaitText("1 problem, 2 things need attention")
        compose.awaitMain { vm.healthHistory.history != null }

        compose.onNodeWithText("History").assertDoesNotExist()
        compose.onNodeWithContentDescription("History, last 24 hours").assertDoesNotExist()
        compose.onNode(hasContentDescription("CPU over the last", substring = true)).assertDoesNotExist()

        // When status is ok with <3 points in 24h, switch stays visible so user can pick 1h.
        val shortHistory = HealthHistory(
            status = HealthHistoryStatus.OK,
            range = HealthHistoryRange.TWENTY_FOUR_HOURS,
            cpu = listOf(10.0, 20.0),
        )
        assertTrue(shortHistory.isAvailable)
        assertEquals(null, buildSparklineSeries(shortHistory.cpu, SparklineScale.PERCENT))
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
    fun cameraDetailFetchesOnceWhenUncachedShowsWarningLineOnlyAndOpensHealth() {
        val vm = launchWithRole(role = "viewer")
        // Open healthy camera directly (without visiting Settings first): fetches once, shows no health notice.
        compose.runOnIdle { vm.nav.push(Overlay.CameraDetail("back_yard")) }
        compose.awaitMain { vm.health.value is Remote.Ready }
        compose.onNodeWithText("Unstable connection", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Working", substring = true).assertDoesNotExist()

        // Warning camera shows its quiet reason line; tapping it opens Server health.
        compose.runOnIdle { vm.nav.replace(Overlay.CameraDetail("side_gate")) }
        compose.awaitText("Unstable connection · 7 freezes in the last hour")
        compose.onNodeWithText("Unstable connection · 7 freezes in the last hour").performClick()
        compose.runOnIdle { assertEquals(Overlay.Health, vm.nav.overlays.last()) }
    }

    @Test
    fun shareReportAndOpenSystemPageLaunchExpectedAndroidIntents() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val health = parseHealth(healthJson)
        compose.setContent {
            FrigateTheme {
                HealthScreen(
                    health = Remote.Ready(health),
                    cameraLabel = { it.replace('_', ' ').replaceFirstChar(Char::uppercase) },
                    onRetry = {},
                    onBack = {},
                    isAdmin = true,
                    serverBaseUrl = "https://admin:secret@nvr.lan:8971/",
                )
            }
        }
        compose.onNodeWithText("Share report").performScrollTo().performClick()
        val chooser = shadowOf(app).nextStartedActivity
        assertNotNull(chooser)
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        val inner = chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
        assertNotNull(inner)
        assertEquals(Intent.ACTION_SEND, inner!!.action)
        assertEquals("text/plain", inner.type)
        val body = inner.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
        assertTrue(body.contains("Frigate 0.18.4-abc123"))
        assertTrue("No credentials in report", "secret" !in body)

        compose.onNodeWithText("Open full system page").performScrollTo().performClick()
        val viewIntent = shadowOf(app).nextStartedActivity
        assertNotNull(viewIntent)
        assertEquals(Intent.ACTION_VIEW, viewIntent.action)
        assertEquals("https://nvr.lan:8971/system#health", viewIntent.dataString)
    }
}
