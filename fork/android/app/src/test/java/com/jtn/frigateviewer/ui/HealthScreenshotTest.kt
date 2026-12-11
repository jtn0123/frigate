package com.jtn.frigateviewer.ui

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.Density
import com.github.takahirom.roborazzi.captureRoboImage
import com.jtn.frigateviewer.data.CameraHealthStatus
import com.jtn.frigateviewer.data.DetectorStatus
import com.jtn.frigateviewer.data.HealthHistory
import com.jtn.frigateviewer.data.HealthHistoryRange
import com.jtn.frigateviewer.data.HealthIssue
import com.jtn.frigateviewer.data.HealthService
import com.jtn.frigateviewer.data.HealthStorage
import com.jtn.frigateviewer.data.HealthVerdict
import com.jtn.frigateviewer.data.IssueSeverity
import com.jtn.frigateviewer.data.RecordingsStorageHealth
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.ServerHealth
import com.jtn.frigateviewer.data.ShmStorageHealth
import com.jtn.frigateviewer.data.VerdictStatus
import com.jtn.frigateviewer.data.healthFromStats
import com.jtn.frigateviewer.data.parseHealth
import com.jtn.frigateviewer.data.parseHealthHistory
import com.jtn.frigateviewer.data.parseStats
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Roborazzi baselines for the Server health screen across states, themes, and font scale. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h891dp-xxhdpi")
class HealthScreenshotTest {
    @get:Rule val compose = createComposeRule()

    private val fixedNow = 1730140805_000L
    private val fixture by lazy { parseHealth(javaClass.classLoader!!.getResource("health.json")!!.readText()) }
    private val historyFixture by lazy {
        parseHealthHistory(javaClass.classLoader!!.getResource("health_history.json")!!.readText())
    }
    private val statsFixture by lazy { parseStats(javaClass.classLoader!!.getResource("stats.json")!!.readText()) }

    private fun label(name: String): String = when (name) {
        "front_porch" -> "Front porch"
        "back_yard" -> "Back yard"
        "side_gate" -> "Side gate"
        "shed_cam" -> "Shed cam"
        "driveway" -> "Driveway"
        "garage" -> "Garage"
        else -> name
    }

    private fun healthySample(): ServerHealth = fixture.copy(
        verdict = HealthVerdict(VerdictStatus.OK, problemCount = 0, warningCount = 0, issues = emptyList()),
        cameras = fixture.cameras.map { cam ->
            if (cam.enabled) {
                cam.copy(
                    status = CameraHealthStatus.OK,
                    reasons = emptyList(),
                    cameraFps = 5.0,
                    expectedFps = 5.0,
                    outageSince = null,
                    states24h = List(24) { com.jtn.frigateviewer.data.DayCellState.OK },
                )
            } else {
                cam
            }
        },
        detectors = fixture.detectors.map { it.copy(status = DetectorStatus.OK, inferenceMs = 8.4, baselineMs = 8.2) },
    )

    private fun captureHealth(
        health: ServerHealth,
        fontScale: Float = 1f,
        lightTheme: Boolean = false,
        history: HealthHistory? = null,
        isAdmin: Boolean = false,
        serverBaseUrl: String = "",
    ) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            val baseDensity = LocalDensity.current
            val screen: @Composable () -> Unit = {
                CompositionLocalProvider(
                    LocalClock provides { fixedNow },
                    LocalDensity provides Density(baseDensity.density, fontScale),
                ) {
                    Surface(Modifier.fillMaxSize()) {
                        HealthScreen(
                            health = Remote.Ready(health),
                            cameraLabel = ::label,
                            onRetry = {},
                            onBack = {},
                            updatedAt = fixedNow - 5_000L,
                            history = history,
                            historyRange = history?.range ?: HealthHistoryRange.TWENTY_FOUR_HOURS,
                            hasUsableHistory = history?.isAvailable == true,
                            isAdmin = isAdmin,
                            serverBaseUrl = serverBaseUrl,
                        )
                    }
                }
            }
            if (lightTheme) {
                CompositionLocalProvider(LocalThemeColors provides LIGHT_COLORS) {
                    MaterialTheme(colorScheme = LIGHT_SCHEME, content = screen)
                }
            } else {
                FrigateTheme(content = screen)
            }
        }
        compose.waitForIdle()
        compose.onRoot().captureRoboImage(roborazziOptions = ScreenshotTest.options)
    }

    @Test
    fun serverHealthHealthy() = captureHealth(healthySample())

    @Test
    fun serverHealthProblemAndWarnings() = captureHealth(fixture)

    @Test
    fun serverHealthStarting() = captureHealth(
        healthySample().copy(
            verdict = HealthVerdict(VerdictStatus.STARTING, problemCount = 0, warningCount = 0, issues = emptyList()),
            service = HealthService(uptimeSeconds = 45L, version = "0.18.4-abc123"),
            cameras = fixture.cameras.map { cam ->
                if (cam.enabled) cam.copy(status = CameraHealthStatus.STARTING, reasons = emptyList(), states24h = emptyList()) else cam
            },
        ),
    )

    @Test
    fun serverHealthViewerLimited() = captureHealth(
        healthySample().copy(
            role = "viewer",
            limited = true,
            cameras = listOf(healthySample().cameras.first { it.name == "back_yard" }.copy(cpuPercent = null, storage = null)),
            system = fixture.system?.copy(processes = emptyList()),
        ),
    )

    @Test
    fun serverHealthLargeText() = captureHealth(fixture, fontScale = 2f)

    @Test
    @Config(qualifiers = "w411dp-h3600dp-xxhdpi")
    fun serverHealthLargeTextFull() = captureHealth(fixture, fontScale = 2f)

    @Test
    fun serverHealthLightTheme() = captureHealth(fixture, lightTheme = true)

    @Test
    fun serverHealthFallback() = captureHealth(
        healthFromStats(
            statsFixture,
            cameraEnabled = mapOf("driveway" to true, "garage" to false),
        ),
    )

    @Test
    fun serverHealthUnavailableDetails() = captureHealth(
        healthySample().copy(
            unavailable = listOf("storage_usages", "ping"),
            storage = HealthStorage(recordings = null, shm = null),
        ),
    )

    @Test
    @Config(qualifiers = "w411dp-h1400dp-xxhdpi")
    fun serverHealthWithSparklines() = captureHealth(
        health = healthySample().copy(
            cameras = listOf(healthySample().cameras.first { it.name == "back_yard" }),
            storage = null,
            system = fixture.system?.copy(gpus = emptyList(), processes = emptyList(), go2rtc = null),
        ),
        history = historyFixture,
    )

    @Test
    @Config(qualifiers = "w411dp-h1400dp-xxhdpi")
    fun serverHealthWithAdminActions() = captureHealth(
        health = healthySample().copy(
            cameras = listOf(healthySample().cameras.first { it.name == "back_yard" }),
            storage = null,
            system = fixture.system?.copy(gpus = emptyList(), processes = emptyList(), go2rtc = null),
        ),
        history = historyFixture,
        isAdmin = true,
        serverBaseUrl = "https://nvr.lan:8971/",
    )

    private companion object {
        val LIGHT_COLORS = ThemeColors(
            background = Color(0xFFF6F6F7),
            surface = Color(0xFFFFFFFF),
            surfaceHigh = Color(0xFFECEEF1),
            chrome = Color(0xFFECEEF1),
            outline = Color(0xFFD6DAE0),
            text = Color(0xFF111318),
            textMuted = Color(0xFF555C68),
            accent = Color(0xFF2563EB),
            onAccent = Color.White,
            accentText = Color(0xFF1D4ED8),
            accentSurface = Color(0xFFDBEAFE),
            alert = Color(0xFFDC2626),
            detection = Color(0xFFB45309),
        )
        val LIGHT_SCHEME = lightColorScheme(
            primary = LIGHT_COLORS.accentText,
            onPrimary = Color.White,
            background = LIGHT_COLORS.background,
            onBackground = LIGHT_COLORS.text,
            surface = LIGHT_COLORS.background,
            onSurface = LIGHT_COLORS.text,
            surfaceVariant = LIGHT_COLORS.surface,
            onSurfaceVariant = LIGHT_COLORS.textMuted,
            outline = LIGHT_COLORS.outline,
            error = LIGHT_COLORS.alert,
        )
    }
}

/** Shared sample rendered by [ScreenshotTest.serverHealthStorage] to replace the old near-empty baseline. */
@Composable
internal fun HealthStorageProblemPreview() {
    val base = parseHealth(HealthScreenshotTest::class.java.classLoader!!.getResource("health.json")!!.readText())
    val fixedNow = 1730140805_000L
    val storageProblem = base.copy(
        verdict = HealthVerdict(
            status = VerdictStatus.PROBLEM,
            problemCount = 1,
            warningCount = 1,
            issues = listOf(
                HealthIssue("retention_unmet", IssueSeverity.PROBLEM, "storage", "recordings"),
                HealthIssue("shm_too_low", IssueSeverity.WARNING, "storage", "shm"),
            ),
        ),
        cameras = listOf(base.cameras.first { it.name == "back_yard" }),
        storage = HealthStorage(
            recordings = RecordingsStorageHealth(
                totalMb = 1_048_576.0,
                usedMb = 1_024_000.0,
                freeMb = 24_576.0,
                mbPerHour = 1_400.0,
                retentionUnmet = true,
                daysCapacity = 4.2,
                daysConfigured = 7.0,
            ),
            shm = ShmStorageHealth(totalMb = 64.0, usedMb = 62.0, minMb = 128.0, ok = false),
        ),
    )
    CompositionLocalProvider(LocalClock provides { fixedNow }) {
        HealthScreen(
            health = Remote.Ready(storageProblem),
            cameraLabel = { name -> name.replace('_', ' ').replaceFirstChar { it.uppercase() } },
            onRetry = {},
            onBack = {},
            updatedAt = fixedNow - 5_000L,
        )
    }
}
