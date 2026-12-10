package com.jtn.frigateviewer.update

import android.app.Activity
import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResult
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.ui.App
import com.jtn.frigateviewer.ui.AppViewModel
import com.jtn.frigateviewer.ui.FrigateTheme
import com.jtn.frigateviewer.ui.LockGate
import com.jtn.frigateviewer.ui.awaitMain
import com.jtn.frigateviewer.ui.awaitText
import com.jtn.frigateviewer.ui.json
import com.jtn.frigateviewer.ui.testSettingsStore
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class UpdateSettingsTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val temp = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    @After
    fun tearDown() {
        scope.cancel()
    }

    private class CapturingRegistry : ActivityResultRegistry() {
        val launched = mutableListOf<Pair<Int, Intent>>()

        override fun <I, O> onLaunch(
            requestCode: Int,
            contract: ActivityResultContract<I, O>,
            input: I,
            options: ActivityOptionsCompat?,
        ) {
            if (input is Intent) {
                launched += requestCode to input
            }
        }
    }

    private class FakeLifecycleOwner(initial: Lifecycle.State = Lifecycle.State.RESUMED) : LifecycleOwner {
        val registry = LifecycleRegistry(this).apply { currentState = initial }
        override val lifecycle: Lifecycle get() = registry
    }

    private class FakeInstaller(
        override val updatesDir: File,
        var permitted: Boolean = true,
    ) : ApkInstaller {
        val installed = mutableListOf<File>()
        val abandoned = mutableListOf<Int>()

        override fun canRequestPackageInstalls(): Boolean = permitted

        override fun install(
            apkFile: File,
            expectedSha256: String,
            onSessionCreated: (Int) -> Unit,
        ): Int {
            onSessionCreated(77)
            installed += apkFile
            return 77
        }

        override fun abandonSession(sessionId: Int) {
            abandoned += sessionId
        }

        override fun cleanupOldDownloads(keep: File?) {
            val keepPath = keep?.canonicalPath
            updatesDir.listFiles()?.forEach { file ->
                if (keepPath == null || file.canonicalPath != keepPath) file.delete()
            }
        }
    }

    private fun startGithubServer(
        apkBytes: ByteArray = "signed-apk".toByteArray(),
        versionCode: Int = 14,
        versionName: String = "0.10.0",
        notes: String = "New <b>updater</b> from [GitHub](https://example.test)",
        checkGate: CompletableDeferred<Unit>? = null,
    ): MockWebServer {
        val server = MockWebServer()
        val sha = sha256Hex(apkBytes)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val base = server.url("/").toString().trimEnd('/')
                return when (request.url.encodedPath) {
                    "/repos/jtn0123/frigate/releases" -> {
                        if (checkGate != null) runBlocking { checkGate.await() }
                        MockResponse.Builder().code(200).body(
                            """
                            [
                              {
                                "tag_name": "android-v$versionName",
                                "draft": false,
                                "prerelease": false,
                                "body": ${kotlinx.serialization.json.Json.encodeToString(notes)},
                                "assets": [
                                  {"name": "release.json", "browser_download_url": "$base/release.json", "size": 100},
                                  {"name": "frigate-viewer-$versionName.apk", "browser_download_url": "$base/app.apk", "size": ${apkBytes.size}}
                                ]
                              }
                            ]
                            """.trimIndent(),
                        ).build()
                    }
                    "/release.json" -> MockResponse.Builder().code(200).body(
                        """{"versionCode":$versionCode,"versionName":"$versionName",""" +
                            """"apk":"frigate-viewer-$versionName.apk","sha256":"$sha","minSdk":29}""",
                    ).build()
                    "/app.apk" -> MockResponse.Builder().code(200).body(Buffer().write(apkBytes)).build()
                    else -> MockResponse.Builder().code(404).build()
                }
            }
        }
        server.start()
        return server
    }

    @Test
    fun settingsRowShowsUpToDateCheckingAndAvailableStatesWithPlainTextNotes() {
        val gate = CompletableDeferred<Unit>()
        startGithubServer(checkGate = gate).use { server ->
            val updater = AppUpdater(
                scope = scope,
                preferences = null,
                client = UpdateClient(createUpdateHttpClient(), "jtn0123/frigate", server.url("/").toString()),
                verifier = ApkVerifier(
                    object : ApkInspector {
                        override fun inspectArchive(apkFile: File): ApkMetadata? = null

                        override fun inspectInstalled(): ApkMetadata? = null
                    },
                ),
                installer = FakeInstaller(File(temp.root, "updates")),
                enabled = true,
                currentVersionCode = 13,
                currentVersionName = "0.9.0",
                deviceSdk = 34,
            )

            compose.setContent {
                FrigateTheme {
                    Column { UpdateSettings(updater) }
                }
            }

            compose.onNodeWithText("Up to date (0.9.0)").assertIsDisplayed()
            compose.onNodeWithText("Check now").performClick()
            compose.awaitText("Checking…")

            gate.complete(Unit)
            compose.awaitText("Update available: 0.10.0")
            compose.onNodeWithText("New updater from GitHub").assertIsDisplayed()
        }
    }

    private fun mountLockAwareUpdateSettings(
        updater: AppUpdater,
        registry: CapturingRegistry,
        owner: FakeLifecycleOwner,
        isLocked: () -> Boolean,
    ) {
        val resultOwner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry: ActivityResultRegistry = registry
        }
        compose.setContent {
            CompositionLocalProvider(
                LocalActivityResultRegistryOwner provides resultOwner,
                LocalLifecycleOwner provides owner,
            ) {
                FrigateTheme {
                    LockGate(isLocked = isLocked, lock = { Text("Locked") }) {
                        Column { UpdateSettings(updater) }
                    }
                }
            }
        }
    }

    @Test
    fun unknownSourcesPermissionOpensSettingsAndDropsReturnWhenAppLocks() {
        val cert = "a".repeat(64)
        startGithubServer().use { server ->
            val installer = FakeInstaller(File(temp.root, "perm-updates"), permitted = false)
            val updater = AppUpdater(
                scope = scope,
                preferences = null,
                client = UpdateClient(createUpdateHttpClient(), "jtn0123/frigate", server.url("/").toString()),
                verifier = ApkVerifier(
                    object : ApkInspector {
                        override fun inspectArchive(apkFile: File) = ApkMetadata("com.jtn.frigateviewer", 14L, setOf(cert))

                        override fun inspectInstalled() = ApkMetadata("com.jtn.frigateviewer", 13L, setOf(cert))
                    },
                ),
                installer = installer,
                enabled = true,
                currentVersionCode = 13,
                currentVersionName = "0.9.0",
                deviceSdk = 34,
            )
            runBlocking { updater.checkNow()?.join() }

            val registry = CapturingRegistry()
            val owner = FakeLifecycleOwner()
            var locked by mutableStateOf(false)
            mountLockAwareUpdateSettings(updater, registry, owner) { locked }

            compose.onNodeWithText("Update available: 0.10.0").performClick()
            compose.awaitText("Download and install")
            compose.onNodeWithText("Download and install").performClick()

            // Permission explanation dialog opens, then tapping Open settings launches ACTION_MANAGE_UNKNOWN_APP_SOURCES.
            compose.awaitText("Allow installing updates")
            compose.onNodeWithText("Open settings").performClick()
            assertEquals(1, registry.launched.size)
            val (reqCode, intent) = registry.launched.single()
            assertEquals(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, intent.action)
            assertTrue(intent.data.toString().startsWith("package:"))

            // Simulate user granting permission, then returning after grace period so app locks before STARTED.
            installer.permitted = true
            compose.runOnIdle {
                owner.registry.currentState = Lifecycle.State.CREATED
                registry.dispatchResult(reqCode, ActivityResult(Activity.RESULT_OK, null))
                locked = true
                updater.onLockChanged(true)
                owner.registry.currentState = Lifecycle.State.RESUMED
            }
            compose.waitForIdle()
            assertTrue("Locked app must drop unknown-sources return without installing", installer.installed.isEmpty())

            compose.runOnIdle {
                locked = false
                updater.onLockChanged(false)
            }
            compose.awaitText("The app locked before the update could continue. Unlock and try again.")
            assertTrue(installer.installed.isEmpty())
        }
    }

    @Test
    fun pendingUserActionLaunchesConfirmIntentWhenUnlocked() {
        val cert = "c".repeat(64)
        val events = MutableSharedFlow<InstallStatusEvent>(extraBufferCapacity = 4)
        startGithubServer().use { server ->
            val installer = FakeInstaller(File(temp.root, "confirm-updates"), permitted = true)
            val updater = AppUpdater(
                scope = scope,
                preferences = null,
                client = UpdateClient(createUpdateHttpClient(), "jtn0123/frigate", server.url("/").toString()),
                verifier = ApkVerifier(
                    object : ApkInspector {
                        override fun inspectArchive(apkFile: File) = ApkMetadata("com.jtn.frigateviewer", 14L, setOf(cert))

                        override fun inspectInstalled() = ApkMetadata("com.jtn.frigateviewer", 13L, setOf(cert))
                    },
                ),
                installer = installer,
                enabled = true,
                currentVersionCode = 13,
                currentVersionName = "0.9.0",
                deviceSdk = 34,
                installEvents = events,
            )
            runBlocking { updater.checkNow()?.join() }

            val registry = CapturingRegistry()
            val owner = FakeLifecycleOwner()
            val resultOwner = object : ActivityResultRegistryOwner {
                override val activityResultRegistry: ActivityResultRegistry = registry
            }
            compose.setContent {
                CompositionLocalProvider(
                    LocalActivityResultRegistryOwner provides resultOwner,
                    LocalLifecycleOwner provides owner,
                ) {
                    FrigateTheme { Column { UpdateSettings(updater) } }
                }
            }

            compose.onNodeWithText("Update available: 0.10.0").performClick()
            compose.awaitText("Download and install")
            compose.onNodeWithText("Download and install").performClick()
            compose.awaitMain(what = "installer commit") { installer.installed.size == 1 }

            val confirm = Intent("android.content.pm.action.CONFIRM_INSTALL")
            runBlocking { events.emit(InstallStatusEvent.PendingUserAction(77, confirm)) }
            compose.awaitMain(what = "confirmation intent launched") { registry.launched.size == 1 }
            assertEquals("android.content.pm.action.CONFIRM_INSTALL", registry.launched.single().second.action)
        }
    }

    @Test
    fun installingDialogOffersCancelThatAbandonsSession() {
        val cert = "e".repeat(64)
        startGithubServer().use { server ->
            val installer = FakeInstaller(File(temp.root, "cancel-installing-updates"), permitted = true)
            val updater = AppUpdater(
                scope = scope,
                preferences = null,
                client = UpdateClient(createUpdateHttpClient(), "jtn0123/frigate", server.url("/").toString()),
                verifier = ApkVerifier(
                    object : ApkInspector {
                        override fun inspectArchive(apkFile: File) = ApkMetadata("com.jtn.frigateviewer", 14L, setOf(cert))

                        override fun inspectInstalled() = ApkMetadata("com.jtn.frigateviewer", 13L, setOf(cert))
                    },
                ),
                installer = installer,
                enabled = true,
                currentVersionCode = 13,
                currentVersionName = "0.9.0",
                deviceSdk = 34,
            )
            runBlocking { updater.checkNow()?.join() }

            mountLockAwareUpdateSettings(updater, CapturingRegistry(), FakeLifecycleOwner()) { false }

            compose.onNodeWithText("Update available: 0.10.0").performClick()
            compose.awaitText("Download and install")
            compose.onNodeWithText("Download and install").performClick()
            compose.awaitText("Preparing installation…")

            compose.onNodeWithText("Cancel").assertIsDisplayed().performClick()
            compose.awaitMain(what = "session abandoned on cancel") {
                installer.abandoned.contains(77) && updater.installState == UpdateInstallState.Idle
            }
            compose.awaitText("Later")
        }
    }

    @Test
    fun pendingConfirmationDialogOffersCancelThatAbandonsSession() {
        val cert = "f".repeat(64)
        val events = MutableSharedFlow<InstallStatusEvent>(extraBufferCapacity = 4)
        startGithubServer().use { server ->
            val installer = FakeInstaller(File(temp.root, "cancel-confirm-updates"), permitted = true)
            val updater = AppUpdater(
                scope = scope,
                preferences = null,
                client = UpdateClient(createUpdateHttpClient(), "jtn0123/frigate", server.url("/").toString()),
                verifier = ApkVerifier(
                    object : ApkInspector {
                        override fun inspectArchive(apkFile: File) = ApkMetadata("com.jtn.frigateviewer", 14L, setOf(cert))

                        override fun inspectInstalled() = ApkMetadata("com.jtn.frigateviewer", 13L, setOf(cert))
                    },
                ),
                installer = installer,
                enabled = true,
                currentVersionCode = 13,
                currentVersionName = "0.9.0",
                deviceSdk = 34,
                installEvents = events,
            )
            runBlocking {
                events.subscriptionCount.first { it > 0 }
                updater.checkNow()?.join()
                updater.startInstall()?.join()
                events.emit(InstallStatusEvent.PendingUserAction(77, Intent("android.content.pm.action.CONFIRM_INSTALL")))
            }
            awaitUpdaterState { updater.installState is UpdateInstallState.PendingConfirmation }

            // Hold lifecycle at CREATED so LaunchedEffect waits before transitioning PendingConfirmation to Installing.
            val owner = FakeLifecycleOwner(Lifecycle.State.CREATED)
            mountLockAwareUpdateSettings(updater, CapturingRegistry(), owner) { false }

            compose.onNodeWithText("Update available: 0.10.0").performClick()
            compose.awaitText("Preparing installation…")
            compose.onNodeWithText("Cancel").assertIsDisplayed().performClick()

            compose.awaitMain(what = "pending confirmation session abandoned") {
                installer.abandoned.contains(77) && updater.installState == UpdateInstallState.Idle
            }
            compose.awaitText("Later")
        }
    }

    @Test
    fun pendingConfirmationWhileLockedDoesNotLaunchConfirmIntent() {
        val cert = "d".repeat(64)
        val events = MutableSharedFlow<InstallStatusEvent>(extraBufferCapacity = 4)
        startGithubServer().use { server ->
            val installer = FakeInstaller(File(temp.root, "locked-confirm-updates"), permitted = true)
            val updater = AppUpdater(
                scope = scope,
                preferences = null,
                client = UpdateClient(createUpdateHttpClient(), "jtn0123/frigate", server.url("/").toString()),
                verifier = ApkVerifier(
                    object : ApkInspector {
                        override fun inspectArchive(apkFile: File) = ApkMetadata("com.jtn.frigateviewer", 14L, setOf(cert))

                        override fun inspectInstalled() = ApkMetadata("com.jtn.frigateviewer", 13L, setOf(cert))
                    },
                ),
                installer = installer,
                enabled = true,
                currentVersionCode = 13,
                currentVersionName = "0.9.0",
                deviceSdk = 34,
                installEvents = events,
            )
            runBlocking {
                events.subscriptionCount.first { it > 0 }
                updater.checkNow()?.join()
                updater.startInstall()?.join()
                // Deliver PendingUserAction while unlocked so PendingConfirmation is queued, before mounting UI while locked.
                events.emit(InstallStatusEvent.PendingUserAction(77, Intent("android.content.pm.action.CONFIRM_INSTALL")))
            }
            val deadline = System.nanoTime() + 5_000_000_000L
            while (updater.installState !is UpdateInstallState.PendingConfirmation && System.nanoTime() < deadline) {
                Thread.sleep(10)
            }
            assertTrue(updater.installState is UpdateInstallState.PendingConfirmation)

            val registry = CapturingRegistry()
            val owner = FakeLifecycleOwner()
            mountLockAwareUpdateSettings(updater, registry, owner) { true }
            compose.waitForIdle()

            assertTrue("Locked UI must not launch confirmation intent", registry.launched.isEmpty())
            assertTrue("Locked UI must abandon session 77", installer.abandoned.contains(77))
        }
    }

    @Test
    fun settingsNavTabShowsUpdateDotWhenUpdateIsAvailable() {
        startGithubServer().use { github ->
            MockWebServer().use { frigate ->
                frigate.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
                        "/api/fork/app/config" -> json("""{"cameras": {}}""")
                        "/api/review" -> json("[]")
                        "/api/version" -> json("0.18.3")
                        else -> json("{}")
                    }
                }
                frigate.start()
                val store = testSettingsStore(File(temp.root, "nav-dot.preferences_pb"), scope)
                runBlocking { store.save(ServerSettings(baseUrl = frigate.url("/").toString())) }
                val vm = AppViewModel(
                    saved = SavedStateHandle(),
                    store = store,
                )
                val updater = AppUpdater(
                    scope = scope,
                    preferences = store.updates,
                    client = UpdateClient(createUpdateHttpClient(), "jtn0123/frigate", github.url("/").toString()),
                    verifier = ApkVerifier(
                        object : ApkInspector {
                            override fun inspectArchive(apkFile: File): ApkMetadata? = null

                            override fun inspectInstalled(): ApkMetadata? = null
                        },
                    ),
                    installer = FakeInstaller(File(temp.root, "nav-updates")),
                    enabled = true,
                    currentVersionCode = 13,
                    currentVersionName = "0.9.0",
                    deviceSdk = 34,
                )

                compose.setContent { FrigateTheme { App(vm, updater) } }
                compose.awaitMain(what = "update dot appears on Settings tab") { updater.hasUpdate }
                compose.onNode(hasContentDescription("Update available"), useUnmergedTree = true).assertIsDisplayed()
            }
        }
    }
}
