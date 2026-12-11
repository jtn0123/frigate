package com.jtn.frigateviewer.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import com.jtn.frigateviewer.data.CameraStreamHealth
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.HealthFallback
import com.jtn.frigateviewer.data.HealthIssue
import com.jtn.frigateviewer.data.HealthService
import com.jtn.frigateviewer.data.HealthStorage
import com.jtn.frigateviewer.data.HealthVerdict
import com.jtn.frigateviewer.data.IssueSeverity
import com.jtn.frigateviewer.data.RecordingsStorageHealth
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.ServerHealth
import com.jtn.frigateviewer.data.ServiceUpdate
import com.jtn.frigateviewer.data.VerdictStatus
import com.jtn.frigateviewer.data.buildHttpClient
import com.jtn.frigateviewer.data.health
import com.jtn.frigateviewer.data.isNewerRelease
import com.jtn.frigateviewer.data.parseHealth
import com.jtn.frigateviewer.data.updateSession
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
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

@RunWith(RobolectricTestRunner::class)
class HealthScreenTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val serverRule = MockWebServerRule()

    @get:Rule val temp = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val healthJson = javaClass.classLoader!!.getResource("health.json")!!.readText()
    private val statsJson = javaClass.classLoader!!.getResource("stats.json")!!.readText()

    @After
    fun tearDown() {
        scope.cancel()
    }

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
    private val legacyConfig = """
        {
          "cameras": {
            "driveway": {"friendly_name": "Driveway", "enabled": true},
            "garage": {"friendly_name": "Garage", "enabled": false}
          }
        }
    """.trimIndent()

    private fun labels(name: String): String = when (name) {
        "front_porch" -> "Front porch"
        "back_yard" -> "Back yard"
        "side_gate" -> "Side gate"
        "shed_cam" -> "Shed cam"
        else -> name
    }

    @Test
    fun settingsOpensHealthAndRendersSummarySortedWithTapThroughAndMoreDetails() {
        val vm = compose.showApp(serverRule.server, temp.root, scope) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/health" -> json(healthJson)
                "/api/fork/app/config" -> json(config)
                else -> null
            }
        }
        compose.runOnIdle { vm.nav.tab = Tab.SETTINGS }

        val build = "${com.jtn.frigateviewer.BuildConfig.VERSION_NAME} (build ${com.jtn.frigateviewer.BuildConfig.VERSION_CODE})"
        compose.onNode(hasText("App version") and hasText(build)).performScrollTo().assertExists()
        compose.onNodeWithText("Live video comes from your Frigate server. If it cannot play, you see still pictures instead.")
            .performScrollTo()
            .assertExists()
            .assertHasNoClickAction()
        compose.onNodeWithText("Server health").performScrollTo().performClick()
        compose.awaitText("1 problem, 2 things need attention")

        compose.runOnIdle { assertEquals(Overlay.Health, vm.nav.overlays.last()) }
        compose.onNodeWithText("Front porch is offline", substring = true).assertExists()
        compose.onNodeWithText("Side gate has an unstable connection").assertExists()
        compose.onNodeWithText("Coral detector is slow (62.4 ms per frame)").assertExists()

        val porchTop = compose.onNode(hasContentDescription("Front porch, Offline", substring = true)).getUnclippedBoundsInRoot().top
        val gateTop = compose.onNode(hasContentDescription("Side gate, Unstable", substring = true)).getUnclippedBoundsInRoot().top
        val yardTop = compose.onNode(hasContentDescription("Back yard, Working", substring = true)).getUnclippedBoundsInRoot().top
        val shedTop = compose.onNode(hasContentDescription("Shed cam, Turned off", substring = true)).getUnclippedBoundsInRoot().top
        assertTrue("Problem before warning", porchTop < gateTop)
        assertTrue("Warning before healthy", gateTop < yardTop)
        assertTrue("Healthy before disabled", yardTop < shedTop)

        compose.onNodeWithContentDescription("Show more details for Back yard").performScrollTo().performClick()
        compose.onNodeWithText("Live stream: connected (h264, aac)").performScrollTo().assertExists()
        compose.onNodeWithText("Network ping: 2.4 ms").performScrollTo().assertExists()
        compose.onNodeWithText("Audio level: -42.5 dB").performScrollTo().assertExists()
        compose.onNodeWithContentDescription("Hide details for Back yard").performScrollTo().performClick()
        compose.onNodeWithText("Audio level: -42.5 dB").assertDoesNotExist()

        compose.onNodeWithText("Holds about 9.2 days of video.", substring = true).performScrollTo().assertExists()
        compose.onNodeWithText("Slower than usual: 62.4 ms (usual 9.1 ms) · 35% busy · 54°C").performScrollTo().assertExists()
        compose.onNodeWithText("Intel Quick Sync").performScrollTo().assertExists()
        compose.onNodeWithText("Frigate 0.18.4-abc123 · Update available (0.18.5-20261210)").performScrollTo().assertExists()

        compose.onNode(hasContentDescription("Front porch, Offline", substring = true)).performScrollTo().performClick()
        compose.runOnIdle { assertEquals(Overlay.CameraDetail("front_porch"), vm.nav.overlays.last()) }
    }

    private val verdictFixedNow = 1730140805_000L

    private fun okVerdictHealth(): ServerHealth {
        val base = parseHealth(healthJson)
        return base.copy(
            verdict = HealthVerdict(VerdictStatus.OK, 0, 0, emptyList()),
            service = HealthService(uptimeSeconds = 273600L, version = "0.18.4", update = ServiceUpdate("available", "fork/0.18.5", 1)),
            cameras = listOf(base.cameras.first { it.name == "back_yard" }),
            detectors = emptyList(),
        )
    }

    private fun setVerdictContent(current: () -> ServerHealth) {
        compose.setContent {
            CompositionLocalProvider(LocalClock provides { verdictFixedNow }) {
                FrigateTheme {
                    HealthScreen(
                        health = Remote.Ready(current()),
                        cameraLabel = ::labels,
                        onRetry = {},
                        onBack = {},
                        updatedAt = verdictFixedNow - 10_000L,
                    )
                }
            }
        }
    }

    @Test
    fun unavailableVerdictReadersDowngradeTheHeaderAndOthersOnlyAddANote() {
        val okHealth = okVerdictHealth()
        var current by mutableStateOf(okHealth)
        setVerdictContent { current }
        compose.onNodeWithText("Everything is working").assertExists()

        // Non-verdict readers (updates, ping, camera_history, oldest_recording) keep the OK
        // header and show the banner note beneath it. camera_history only feeds the 24 h strip.
        compose.runOnIdle {
            current = okHealth.copy(unavailable = listOf("updates", "ping", "camera_history", "oldest_recording"))
        }
        compose.onNodeWithText("Everything is working").assertExists()
        compose.onNodeWithText("Some details are missing").assertDoesNotExist()
        compose.onNodeWithText("Some health details were unavailable from the server.").assertExists()

        // Verdict-feeding readers downgrade the OK header and omit the duplicate banner note.
        compose.runOnIdle {
            current = okHealth.copy(unavailable = listOf("storage_usages"))
        }
        compose.onNodeWithText("Some details are missing").assertExists()
        compose.onNodeWithText("Everything is working").assertDoesNotExist()
        compose.onNodeWithText("Some health details were unavailable from the server.").assertDoesNotExist()

        // system_history supplies the detector baselines, so losing it can hide a slow detector.
        compose.runOnIdle {
            current = okHealth.copy(unavailable = listOf("system_history"))
        }
        compose.onNodeWithText("Some details are missing").assertExists()
        compose.onNodeWithText("Everything is working").assertDoesNotExist()
    }

    @Test
    fun verdictStatesRenderPlainLanguageAndStartingTilesSayStarting() {
        val okHealth = okVerdictHealth()
        var current by mutableStateOf(okHealth)
        setVerdictContent { current }

        compose.onNodeWithText("Everything is working").assertExists()
        compose.onNodeWithText("Updated 10 s ago · Up 3d 4h").assertExists()

        compose.runOnIdle {
            current = okHealth.copy(
                verdict = HealthVerdict(VerdictStatus.STARTING, 0, 0, emptyList()),
                service = HealthService(uptimeSeconds = 30L, version = "0.18.4"),
            )
        }
        compose.onNodeWithText("Frigate is starting up").assertExists()
        compose.onNodeWithText("Checks begin in a minute or two.").assertExists()
        compose.onNodeWithText("Updated 10 s ago · Just started").assertExists()
        compose.onNodeWithContentDescription("CPU 24 percent, starting").performScrollTo().assertExists()
        compose.onNodeWithContentDescription("Memory 41 percent, starting").performScrollTo().assertExists()

        compose.runOnIdle {
            current = okHealth.copy(
                statsAgeSeconds = 180L,
                verdict = HealthVerdict(VerdictStatus.UNKNOWN, 0, 0, emptyList()),
            )
        }
        compose.onNodeWithText("Cannot tell right now").assertExists()
        compose.onNodeWithText("Frigate has not reported for 3 minutes.").assertExists()
    }

    @Test
    fun singleProblemOpensCameraShowAllTogglesAndSectionClickLabelsMatchAvailableSections() {
        val base = parseHealth(healthJson)
        val singleProblem = base.copy(
            verdict = HealthVerdict(
                VerdictStatus.PROBLEM,
                problemCount = 1,
                warningCount = 0,
                issues = listOf(HealthIssue("offline", IssueSeverity.PROBLEM, "camera", "front_porch")),
            ),
            cameras = listOf(base.cameras.first { it.name == "back_yard" }),
            detectors = emptyList(),
        )
        var current by mutableStateOf(singleProblem)
        val opened = mutableListOf<String>()
        val fixedNow = 1730140805_000L

        compose.setContent {
            CompositionLocalProvider(LocalClock provides { fixedNow }) {
                FrigateTheme {
                    HealthScreen(
                        health = Remote.Ready(current),
                        cameraLabel = ::labels,
                        onRetry = {},
                        onBack = {},
                        onOpenCamera = { opened += it },
                        updatedAt = fixedNow - 10_000L,
                    )
                }
            }
        }

        compose.onNodeWithText("1 problem: Front porch is offline").assertExists().performClick()
        assertEquals(listOf("front_porch"), opened)

        compose.runOnIdle {
            current = singleProblem.copy(
                verdict = HealthVerdict(
                    VerdictStatus.PROBLEM,
                    problemCount = 1,
                    warningCount = 3,
                    issues = listOf(
                        HealthIssue("system_mem_high", IssueSeverity.PROBLEM, "system", value = 96.0),
                        HealthIssue("detector_slow", IssueSeverity.WARNING, "detector", "coral", value = 62.0),
                        HealthIssue("unstable", IssueSeverity.WARNING, "camera", "side_gate"),
                        HealthIssue("shm_too_low", IssueSeverity.WARNING, "storage"),
                    ),
                ),
                system = base.system?.copy(memPercent = 96.0),
            )
        }
        // System issue has explicit Jump to System click label and Memory tile agrees with system_mem_high.
        val jumpSystem = SemanticsMatcher("clicks to Jump to System") {
            it.config.getOrNull(SemanticsActions.OnClick)?.label == "Jump to System"
        }
        compose.onNode(jumpSystem).assertExists()
        // Detectors list is empty so detector issue row has no click action.
        compose.onNodeWithText("Coral detector is slow (62 ms per frame)").assertHasNoClickAction()
        compose.onNodeWithText("Frigate's working memory is too small").assertDoesNotExist()
        compose.onNodeWithText("Show all (4)").performClick()
        compose.onNodeWithText("Frigate's working memory is too small").assertExists()
        compose.onNodeWithText("Show fewer").performClick()
        compose.onNodeWithText("Frigate's working memory is too small").assertDoesNotExist()
        compose.onNodeWithContentDescription("Memory 96 percent, very high").performScrollTo().assertExists()
    }

    @Test
    fun viewerLimitedUnavailableNoteNullStorageAndTalkBackSemanticsArePresent() {
        val limited = parseHealth(healthJson).copy(
            limited = true,
            role = "viewer",
            unavailable = listOf("storage_usages"),
            storage = HealthStorage(recordings = null, shm = null),
        )
        val fixedNow = 1730140805_000L
        compose.setContent {
            CompositionLocalProvider(LocalClock provides { fixedNow }) {
                FrigateTheme {
                    HealthScreen(
                        health = Remote.Ready(limited),
                        cameraLabel = ::labels,
                        onRetry = {},
                        onBack = {},
                        updatedAt = fixedNow - 12_000L,
                    )
                }
            }
        }

        compose.onNodeWithText("Showing the cameras you can see. Some server details are admin only.").assertExists()
        compose.onNodeWithText("Some health details were unavailable from the server.").assertExists()
        compose.onNodeWithText("Storage figures are not available.").performScrollTo().assertExists()
        compose.onNodeWithContentDescription("Updated 12 seconds ago, Up 3 days 4 hours").assertExists()
        compose.onNode(hasContentDescription("Front porch, Offline", substring = true)).performScrollTo().assertHasClickAction()
        compose.onNodeWithContentDescription("Uptime 3 days 4 hours").performScrollTo().assertExists()
        compose.onNodeWithContentDescription("CPU 24 percent, normal").performScrollTo().assertExists()
        compose.onNodeWithContentDescription("Memory 41 percent, normal").performScrollTo().assertExists()
    }

    @Test
    fun pullToRefreshSwipeUpdatesDataAndTogglesManualRefreshing() {
        val calls = AtomicInteger(0)
        val pullStarted = CountDownLatch(1)
        val allowPullReply = CountDownLatch(1)
        val okJson = """
            {
              "generated": 1730140810,
              "role": "admin",
              "limited": false,
              "verdict": {"status": "ok", "counts": {"problem": 0, "warning": 0}, "issues": []},
              "service": {"uptime_seconds": 273610, "version": "0.18.4"}
            }
        """.trimIndent()
        val vm = compose.showApp(serverRule.server, temp.root, scope) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/health" -> if (calls.incrementAndGet() == 1) {
                    json(healthJson)
                } else {
                    pullStarted.countDown()
                    allowPullReply.await(5, TimeUnit.SECONDS)
                    json(okJson)
                }
                "/api/fork/app/config" -> json(config)
                else -> null
            }
        }
        compose.runOnIdle { vm.nav.push(Overlay.Health) }
        compose.awaitText("1 problem, 2 things need attention")

        compose.onNode(hasScrollAction()).performTouchInput { swipeDown() }
        assertTrue("Swipe triggered a refresh request", pullStarted.await(5, TimeUnit.SECONDS))
        compose.awaitMain { vm.health.manualRefreshing }
        allowPullReply.countDown()
        compose.awaitText("Everything is working")
        compose.awaitMain { !vm.health.manualRefreshing }
    }

    @Test
    fun fallsBackToStatsOn404AndKeepsDisabledCameraOutOfProblems() {
        val vm = compose.showApp(serverRule.server, temp.root, scope) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/health" -> json("{}", code = 404)
                "/api/stats" -> json(statsJson)
                "/api/fork/app/config" -> json(legacyConfig)
                else -> null
            }
        }
        compose.awaitMain { vm.cameras is Remote.Ready }
        compose.runOnIdle { vm.nav.push(Overlay.Health) }
        compose.awaitText("Showing basic health from this Frigate version.")

        compose.onNode(hasContentDescription("Garage, Turned off", substring = true)).performScrollTo().assertExists()
        compose.onNode(hasContentDescription("Driveway, Working", substring = true)).performScrollTo().assertExists()
    }

    @Test
    fun fallbackFlagsDashboardHiddenOfflineCameraAndRespectsAllowedCameras() {
        val dashboardHiddenConfig = """
            {
              "cameras": {
                "driveway": {"friendly_name": "Driveway", "enabled": true},
                "garage": {"friendly_name": "Garage", "enabled": true, "ui": {"dashboard": false}}
              }
            }
        """.trimIndent()
        val vm = compose.showApp(serverRule.server, temp.root, scope) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/health" -> json("{}", code = 404)
                "/api/stats" -> json(statsJson)
                "/api/fork/app/config" -> json(dashboardHiddenConfig)
                else -> null
            }
        }
        compose.awaitMain { vm.cameras is Remote.Ready }
        compose.runOnIdle { vm.nav.push(Overlay.Health) }
        compose.awaitText("1 problem: garage is offline")
        compose.onNode(hasContentDescription("garage, Offline", substring = true)).performScrollTo().assertExists()
    }

    @Test
    fun aFailedLoadOffersRetryAndRefreshFailureShowsCachedLineWithoutFallback() {
        val fail = AtomicBoolean(true)
        val statsCalled = AtomicBoolean(false)
        val vm = compose.showApp(serverRule.server, temp.root, scope) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/health" -> if (fail.get()) json("{}", code = 500) else json(healthJson)
                "/api/stats" -> {
                    statsCalled.set(true)
                    json(statsJson)
                }
                "/api/fork/app/config" -> json(config)
                else -> null
            }
        }
        compose.runOnIdle { vm.nav.push(Overlay.Health) }
        compose.awaitText("Could not load this")
        assertFalse("HTTP 500 must not fall back to /api/stats", statsCalled.get())

        fail.set(false)
        compose.onNodeWithText("Retry").performScrollTo().performClick()
        compose.awaitText("1 problem, 2 things need attention")

        fail.set(true)
        com.jtn.frigateviewer.runMainLooper(HEALTH_REFRESH_MS + 50)
        compose.awaitText("Health update failed", substring = true)
        assertFalse("Refresh HTTP 500 keeps cache without /api/stats fallback", statsCalled.get())
        compose.onNodeWithText("1 problem, 2 things need attention").assertExists()

        fail.set(false)
        compose.onNodeWithText("Retry").performClick()
        compose.awaitMain { vm.health.status.cachedAt == null }
        compose.onNodeWithText("1 problem, 2 things need attention").assertExists()
    }

    @Test
    fun http403DoesNotFallBackToStats() {
        val statsCalled = AtomicBoolean(false)
        val vm = compose.showApp(serverRule.server, temp.root, scope) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/health" -> json("{}", code = 403)
                "/api/stats" -> {
                    statsCalled.set(true)
                    json(statsJson)
                }
                "/api/fork/app/config" -> json(config)
                else -> null
            }
        }
        compose.runOnIdle { vm.nav.push(Overlay.Health) }
        compose.awaitMain { vm.health.value == Remote.Failed(Failure.Forbidden) }
        compose.onNodeWithText(Failure.Forbidden.text.english(), substring = true).assertExists()
        assertFalse("HTTP 403 must not fall back to /api/stats", statsCalled.get())
    }

    @Test
    fun timeoutDoesNotFallBackToStats() {
        val statsCalled = AtomicBoolean(false)
        serverRule.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
                "/api/fork/app/health" -> MockResponse.Builder()
                    .code(200)
                    .headersDelay(1, TimeUnit.SECONDS)
                    .body(healthJson)
                    .build()
                "/api/stats" -> {
                    statsCalled.set(true)
                    json(statsJson)
                }
                else -> json("{}")
            }
        }
        val shortTimeoutClient = buildHttpClient(null, pin = null)
            .newBuilder()
            .readTimeout(150, TimeUnit.MILLISECONDS)
            .build()
        val api = FrigateApi(shortTimeoutClient, serverRule.server.url("/").toString())
        val fallback = HealthFallback()
        val polled = Polled(scope, onSessionLost = {}) { it.health(endpointFallback = fallback) }

        compose.setContent {
            FrigateTheme {
                HealthScreen(
                    health = polled.value,
                    cameraLabel = ::labels,
                    onRetry = { polled.retry(api) },
                    onBack = {},
                    follow = { polled.follow(api, HEALTH_REFRESH_MS) },
                )
            }
        }

        compose.awaitMain(what = "health timeout failure") { polled.value == Remote.Failed(Failure.Timeout) }
        compose.onNodeWithText("The server did not answer in time", substring = true).assertExists()
        assertFalse("Timeout must not fall back to /api/stats", statsCalled.get())
        assertFalse("Timeout must not arm the 404 fallback cache", fallback.shouldSkipEndpoint())
    }

    @Test
    fun fallbackCacheSkipsPollsWithinTenMinutesManualPullReprobesAndSignOutResets() {
        val now = AtomicLong(1_000L)
        val healthProbes = AtomicInteger(0)
        val statsCalls = AtomicInteger(0)
        val upgraded = AtomicBoolean(false)
        val vm = compose.showApp(
            serverRule.server,
            temp.root,
            scope,
            elapsed = now::get,
        ) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/health" -> {
                    healthProbes.incrementAndGet()
                    if (upgraded.get()) json(healthJson) else json("{}", code = 404)
                }
                "/api/stats" -> {
                    statsCalls.incrementAndGet()
                    json(statsJson)
                }
                "/api/fork/app/config" -> json(legacyConfig)
                else -> null
            }
        }
        compose.awaitMain { vm.cameras is Remote.Ready }
        compose.runOnIdle { vm.nav.push(Overlay.Health) }
        compose.awaitText("Showing basic health from this Frigate version.")
        assertEquals(1, healthProbes.get())
        assertEquals(1, statsCalls.get())

        // Automatic poll within 10 minutes skips /api/fork/app/health and reads /api/stats directly.
        now.addAndGet(HEALTH_REFRESH_MS)
        com.jtn.frigateviewer.runMainLooper(HEALTH_REFRESH_MS + 50)
        compose.awaitMain(what = "second stats poll") { statsCalls.get() >= 2 }
        assertEquals("Poll within 10 minutes must skip health endpoint", 1, healthProbes.get())

        // Manual pull to refresh re-probes immediately even within 10 minutes.
        upgraded.set(true)
        compose.onNode(hasScrollAction()).performTouchInput { swipeDown() }
        compose.awaitText("1 problem, 2 things need attention")
        assertEquals("Manual pull to refresh re-probes immediately", 2, healthProbes.get())

        // Re-arm 404 cache, then verify sign-out resets it for the next session within 10 minutes.
        upgraded.set(false)
        now.addAndGet(HEALTH_REFRESH_MS)
        com.jtn.frigateviewer.runMainLooper(HEALTH_REFRESH_MS + 50)
        compose.awaitText("Showing basic health from this Frigate version.")
        val probesBeforeSignOut = healthProbes.get()
        assertTrue(probesBeforeSignOut >= 3)

        compose.runOnIdle { vm.logout() }
        compose.awaitMain(what = "signed out") { vm.session == null }
        compose.runOnIdle { vm.login(serverRule.server.url("/").toString(), "", "", selfSignedCert = false) }
        compose.awaitMain(what = "signed back in") { vm.session != null && vm.cameras is Remote.Ready }
        compose.runOnIdle { vm.nav.push(Overlay.Health) }
        compose.awaitMain(what = "re-probe after sign-out") { healthProbes.get() > probesBeforeSignOut }
    }

    @Test
    fun pollingResumesAfterSameServerSessionRestartWhileHealthScreenIsOpen() {
        val healthCalls = AtomicInteger(0)
        val okJson = """
            {
              "generated": 1730140810,
              "role": "admin",
              "limited": false,
              "verdict": {"status": "ok", "counts": {"problem": 0, "warning": 0}, "issues": []},
              "service": {"uptime_seconds": 273610, "version": "0.18.4"}
            }
        """.trimIndent()
        val store = testSettingsStore(File(temp.root, "restart.preferences_pb"), scope)
        val vm = compose.showApp(
            serverRule.server,
            temp.root,
            scope,
            settingsStore = store,
        ) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/health" -> if (healthCalls.incrementAndGet() == 1) json(healthJson) else json(okJson)
                "/api/fork/app/config" -> json(config)
                else -> null
            }
        }
        compose.runOnIdle { vm.nav.push(Overlay.Health) }
        compose.awaitText("1 problem, 2 things need attention")
        assertEquals(1, healthCalls.get())

        // Trigger a same-server session restart (sameSession == true, canReuseClient == false).
        val firstSession = requireNotNull(vm.session)
        runBlocking { store.updateSession(firstSession.settings) { it.copy(tokenCookie = "frigate_token_restarted") } }
        compose.awaitMain(what = "same-server session restart") {
            vm.session != null && vm.session !== firstSession
        }
        compose.runOnIdle { assertEquals(Overlay.Health, vm.nav.overlays.last()) }

        // Polling must resume immediately on the new session and continue on the poll interval.
        compose.awaitText("Everything is working")
        val callsAfterRestart = healthCalls.get()
        assertTrue("Restarted session resumed polling immediately", callsAfterRestart >= 2)

        com.jtn.frigateviewer.runMainLooper(HEALTH_REFRESH_MS + 50)
        compose.awaitMain(what = "periodic poll after session restart") { healthCalls.get() > callsAfterRestart }
    }

    @Test
    fun idleStreamAndNullConfiguredDaysRenderNeutrallyWithoutAppDerivedAlarms() {
        val base = parseHealth(healthJson)
        val idleYard = base.cameras.first { it.name == "back_yard" }.copy(
            stream = CameraStreamHealth(connected = false, codecs = emptyList()),
        )
        val noConfiguredDays = base.copy(
            verdict = HealthVerdict(VerdictStatus.OK, 0, 0, emptyList()),
            cameras = listOf(idleYard),
            detectors = emptyList(),
            storage = HealthStorage(
                recordings = RecordingsStorageHealth(
                    totalMb = 1_048_576.0,
                    usedMb = 946_176.0,
                    daysCapacity = 9.2,
                    daysConfigured = null,
                    retentionUnmet = false,
                ),
            ),
            system = base.system?.copy(cpuPercent = 96.0, memPercent = 95.0),
        )
        val fixedNow = 1730140805_000L
        compose.setContent {
            CompositionLocalProvider(LocalClock provides { fixedNow }) {
                FrigateTheme {
                    HealthScreen(
                        health = Remote.Ready(noConfiguredDays),
                        cameraLabel = ::labels,
                        onRetry = {},
                        onBack = {},
                        updatedAt = fixedNow - 5_000L,
                    )
                }
            }
        }

        compose.onNodeWithText("Everything is working").assertExists()
        compose.onNodeWithContentDescription("Show more details for Back yard").performScrollTo().performClick()
        compose.onNodeWithText("Live stream: idle").performScrollTo().assertExists()
        compose.onNodeWithText("Holds about 9.2 days of video. 924 GB of 1 TB used.").performScrollTo().assertExists()
        compose.onNodeWithText("Your setting keeps", substring = true).assertDoesNotExist()
        compose.onNodeWithContentDescription("CPU 96 percent, normal").performScrollTo().assertExists()
        compose.onNodeWithContentDescription("Memory 95 percent, normal").performScrollTo().assertExists()
    }

    @Test
    fun uptimeAndSizesReadNaturally() {
        assertEquals("8m", formatUptime(500).english())
        assertEquals("5h 12m", formatUptime(5 * 3600 + 12 * 60).english())
        assertEquals("512 MB", size(512.0).english())
        assertEquals("3.5 GB", size(3.5 * 1024).english())
    }

    @Test
    fun onlyANewerReleaseCountsAsAnUpdate() {
        assertTrue(isNewerRelease("0.17.1", "0.17.0-abc123"))
        assertTrue(isNewerRelease("0.18.0", "0.17.9"))
        assertFalse("A build of the same release", isNewerRelease("0.18.0-20261017.51", "0.18.0-621de23a2"))
        assertFalse(isNewerRelease("0.17.0", "0.18.0"))
    }
}
