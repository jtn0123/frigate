package com.jtn.frigateviewer.ui

import android.app.Application
import android.content.Intent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsEnabled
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class HealthScreenStatesTest {
    @get:Rule val compose = createComposeRule()

    private val healthJson = javaClass.classLoader!!.getResource("health.json")!!.readText()

    @Test
    fun appTunnelHidesSystemPageDemotionClosesDialogAndRestartsLineAppearsInSystemCard() {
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
        compose.onNodeWithText("Restarted 2 times in the last day").performScrollTo().assertExists()
        compose.onNodeWithText("Restart Frigate").assertDoesNotExist()
        compose.onNodeWithText("Open full system page").assertDoesNotExist()

        compose.runOnIdle { isAdmin = true }
        compose.onNodeWithText("Restart Frigate").performScrollTo().assertExists()
        compose.onNodeWithText("Open full system page").assertDoesNotExist()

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
    fun okHistoryWithUnderThreePointsRendersHistorySwitchWithoutSparklines() {
        val base = parseHealth(healthJson)
        val shortHistory = HealthHistory(
            status = HealthHistoryStatus.OK,
            range = HealthHistoryRange.TWENTY_FOUR_HOURS,
            cellSeconds = 1800,
            cpu = listOf(12.0, 18.0),
            mem = listOf(40.0, null),
            detectorInferenceMs = mapOf("coral" to listOf(8.0, 9.0)),
        )
        compose.setContent {
            FrigateTheme {
                HealthScreen(
                    health = Remote.Ready(base),
                    cameraLabel = { it.replace('_', ' ').replaceFirstChar(Char::uppercase) },
                    onRetry = {},
                    onBack = {},
                    history = shortHistory,
                    historyRange = HealthHistoryRange.TWENTY_FOUR_HOURS,
                )
            }
        }
        compose.onNodeWithText("History").performScrollTo().assertExists()
        compose.onNodeWithContentDescription("History, last hour").performScrollTo().assertExists()
        compose.onNode(hasContentDescription("CPU over the last", substring = true)).assertDoesNotExist()
        compose.onNode(hasContentDescription("Memory over the last", substring = true)).assertDoesNotExist()
        compose.onNode(hasContentDescription("Coral over the last", substring = true)).assertDoesNotExist()
    }

    @Test
    fun timedOutAndDidNotRestartBannersRenderAndReEnableRestartRow() {
        val base = parseHealth(healthJson)
        var restartState by mutableStateOf<RestartState>(RestartState.TimedOut)
        compose.setContent {
            FrigateTheme {
                HealthScreen(
                    health = Remote.Ready(base),
                    cameraLabel = { it.replace('_', ' ').replaceFirstChar(Char::uppercase) },
                    onRetry = {},
                    onBack = {},
                    isAdmin = true,
                    serverBaseUrl = "https://nvr.lan:8971/",
                    restartState = restartState,
                )
            }
        }
        compose.onNodeWithText("The server did not return within three minutes. Check the server or try again.").assertExists()
        compose.onNodeWithText("Restart Frigate").performScrollTo().assertIsEnabled()

        compose.runOnIdle { restartState = RestartState.DidNotRestart }
        compose.onNodeWithText("The server is still running the same session.").assertExists()
        compose.onNodeWithText("Restart Frigate").performScrollTo().assertIsEnabled()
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
