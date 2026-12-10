package com.jtn.frigateviewer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.update.ApkInspector
import com.jtn.frigateviewer.update.ApkInstaller
import com.jtn.frigateviewer.update.ApkMetadata
import com.jtn.frigateviewer.update.ApkVerifier
import com.jtn.frigateviewer.update.AppUpdater
import com.jtn.frigateviewer.update.AvailableUpdate
import com.jtn.frigateviewer.update.UpdateClient
import com.jtn.frigateviewer.update.UpdateSettings
import com.jtn.frigateviewer.update.createUpdateHttpClient
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Golden image of the Settings About section when an in-app GitHub update is available. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h891dp-xxhdpi")
class UpdateScreenshotTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val temp = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun settingsUpdateAvailable() {
        val store = testSettingsStore(File(temp.root, "update-shot.preferences_pb"), scope)
        val available = AvailableUpdate(
            tagName = "android-v0.10.0",
            versionCode = 14,
            versionName = "0.10.0",
            minSdk = 29,
            apkName = "frigate-viewer-0.10.0.apk",
            apkUrl = "https://github.com/jtn0123/frigate/releases/download/android-v0.10.0/frigate-viewer-0.10.0.apk",
            apkSize = 14_000_000L,
            sha256 = "a".repeat(64),
            releaseNotes = "In-app updates from GitHub releases, verified by SHA-256 and signing certificate.",
        )
        runBlocking { store.updates.saveCheck(checkedAtMs = 1_700_000_000_000L, available = available) }
        val updater = AppUpdater(
            scope = scope,
            preferences = store.updates,
            client = UpdateClient(createUpdateHttpClient()),
            verifier = ApkVerifier(
                object : ApkInspector {
                    override fun inspectArchive(apkFile: File): ApkMetadata? = null

                    override fun inspectInstalled(): ApkMetadata? = null
                },
            ),
            installer = object : ApkInstaller {
                override val updatesDir: File = File(temp.root, "updates")

                override fun canRequestPackageInstalls(): Boolean = true

                override fun install(
                    apkFile: File,
                    expectedSha256: String,
                    onSessionCreated: (Int) -> Unit,
                ): Int = 1

                override fun abandonSession(sessionId: Int) = Unit

                override fun cleanupOldDownloads(keep: File?) = Unit
            },
            enabled = true,
            currentVersionCode = 13,
            currentVersionName = "0.9.0",
            deviceSdk = 34,
        )

        compose.setContent {
            FrigateTheme {
                Surface(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxSize().background(Palette.Chrome)) {
                        Column(Modifier.padding(12.dp)) {
                            Group(stringResource(R.string.set_group_about)) {
                                Info(
                                    Icons.Outlined.Info,
                                    stringResource(R.string.set_app_version),
                                    stringResource(R.string.set_version_build, "0.9.0", 13),
                                )
                                UpdateSettings(updater)
                            }
                        }
                    }
                }
            }
        }
        compose.awaitText("Update available: 0.10.0")
        compose.onRoot().captureRoboImage()
    }
}
