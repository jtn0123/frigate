package com.jtn.frigateviewer.update

import android.content.Intent
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.ui.testSettingsStore
import com.jtn.frigateviewer.ui.uiText
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AppUpdaterTest {
    @get:Rule val temp = TemporaryFolder()

    private val storeScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val updaterScope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    @After
    fun tearDown() {
        updaterScope.cancel()
        storeScope.cancel()
    }

    private class FakeInspector(
        var archive: ApkMetadata?,
        var installed: ApkMetadata?,
    ) : ApkInspector {
        override fun inspectArchive(apkFile: File): ApkMetadata? = archive

        override fun inspectInstalled(): ApkMetadata? = installed
    }

    private class FakeInstaller(
        override val updatesDir: File,
        var permitted: Boolean = true,
    ) : ApkInstaller {
        val installedFiles = mutableListOf<File>()
        val abandonedSessions = mutableListOf<Int>()
        var cleanupCount = 0
        private var nextSession = 100

        override fun canRequestPackageInstalls(): Boolean = permitted

        override fun install(apkFile: File): Int {
            installedFiles += apkFile
            return nextSession++
        }

        override fun abandonSession(sessionId: Int) {
            abandonedSessions += sessionId
        }

        override fun cleanupOldDownloads() {
            cleanupCount++
            if (updatesDir.exists()) {
                updatesDir.listFiles()?.forEach { it.delete() }
            }
        }
    }

    private fun startReleaseServer(
        apkBytes: ByteArray = "signed-apk-content".toByteArray(),
        manifestSha: String = sha256Hex(apkBytes),
        versionCode: Int = 14,
        versionName: String = "0.10.0",
        minSdk: Int = 29,
        releasesCode: Int = 200,
        requestsCounter: AtomicInteger = AtomicInteger(0),
        downloadGate: CompletableDeferred<Unit>? = null,
    ): MockWebServer {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val base = server.url("/").toString().trimEnd('/')
                return when (request.url.encodedPath) {
                    "/repos/jtn0123/frigate/releases" -> {
                        requestsCounter.incrementAndGet()
                        if (releasesCode != 200) {
                            MockResponse.Builder().code(releasesCode).body("error").build()
                        } else {
                            MockResponse.Builder().code(200).body(
                                """
                                [
                                  {
                                    "tag_name": "android-v$versionName",
                                    "draft": false,
                                    "prerelease": false,
                                    "body": "Release notes for $versionName",
                                    "assets": [
                                      {"name": "release.json", "browser_download_url": "$base/release.json", "size": 120},
                                      {"name": "frigate-viewer-$versionName.apk", "browser_download_url": "$base/app.apk", "size": ${apkBytes.size}}
                                    ]
                                  }
                                ]
                                """.trimIndent(),
                            ).build()
                        }
                    }
                    "/release.json" -> MockResponse.Builder().code(200).body(
                        """{"versionCode":$versionCode,"versionName":"$versionName",""" +
                            """"apk":"frigate-viewer-$versionName.apk","sha256":"$manifestSha","minSdk":$minSdk}""",
                    ).build()
                    "/app.apk" -> {
                        if (downloadGate != null) {
                            runBlocking { downloadGate.await() }
                        }
                        MockResponse.Builder().code(200).body(Buffer().write(apkBytes)).build()
                    }
                    else -> MockResponse.Builder().code(404).build()
                }
            }
        }
        server.start()
        return server
    }

    @Test
    fun disabledUpdaterNeverChecksOrInstalls() = runTest {
        val hits = AtomicInteger(0)
        startReleaseServer(requestsCounter = hits).use { server ->
            val store = testSettingsStore(File(temp.root, "disabled.preferences_pb"), storeScope)
            val installer = FakeInstaller(File(temp.root, "updates"))
            val updater = AppUpdater(
                scope = updaterScope,
                preferences = store.updates,
                client = UpdateClient(createUpdateHttpClient(), "jtn0123/frigate", server.url("/").toString()),
                verifier = ApkVerifier(FakeInspector(null, null)),
                installer = installer,
                enabled = false,
            )

            assertNull(updater.checkIfDue())
            assertNull(updater.checkNow())
            assertNull(updater.startInstall())
            assertFalse(updater.hasUpdate)
            assertEquals(0, hits.get())
        }
    }

    @Test
    fun dailyThrottleSkipsWithin24HoursAndManualCheckIgnoresLimit() = runTest {
        val hits = AtomicInteger(0)
        val now = AtomicLong(1_000_000_000L)
        startReleaseServer(requestsCounter = hits).use { server ->
            val store = testSettingsStore(File(temp.root, "throttle.preferences_pb"), storeScope)
            val installer = FakeInstaller(File(temp.root, "updates"))
            val updater = AppUpdater(
                scope = updaterScope,
                preferences = store.updates,
                client = UpdateClient(createUpdateHttpClient(), "jtn0123/frigate", server.url("/").toString()),
                verifier = ApkVerifier(FakeInspector(null, null)),
                installer = installer,
                enabled = true,
                currentVersionCode = 13,
                currentVersionName = "0.9.0",
                deviceSdk = 34,
                clock = now::get,
            )

            // First foreground check executes and persists lastCheckMs + available update.
            updater.checkIfDue()?.join()
            assertEquals(1, hits.get())
            assertEquals("0.10.0", updater.available?.versionName)
            val saved = store.updates.record.first()
            assertEquals(1_000_000_000L, saved.lastCheckMs)
            assertEquals(14, saved.available?.versionCode)

            // 23 hours later: automatic check is throttled (no network call).
            now.addAndGet(AppUpdater.CHECK_INTERVAL_MS - 1_000L)
            updater.checkIfDue()?.join()
            assertEquals(1, hits.get())

            // Manual "Check now" ignores the 24 h throttle.
            updater.checkNow()?.join()
            assertEquals(2, hits.get())

            // 24 hours after manual check: automatic check runs again.
            now.addAndGet(AppUpdater.CHECK_INTERVAL_MS)
            updater.checkIfDue()?.join()
            assertEquals(3, hits.get())
        }
    }

    @Test
    fun automaticCheckFailsQuietlyOn403WhileManualCheckShowsError() = runTest {
        startReleaseServer(releasesCode = 403).use { server ->
            val store = testSettingsStore(File(temp.root, "quiet403.preferences_pb"), storeScope)
            val existing = AvailableUpdate(
                tagName = "android-v0.10.0",
                versionCode = 14,
                versionName = "0.10.0",
                minSdk = 29,
                apkName = "app.apk",
                apkUrl = server.url("/app.apk").toString(),
                apkSize = 100L,
                sha256 = "a".repeat(64),
                releaseNotes = "Saved notes",
            )
            store.updates.saveCheck(checkedAtMs = 1L, available = existing)

            val updater = AppUpdater(
                scope = updaterScope,
                preferences = store.updates,
                client = UpdateClient(createUpdateHttpClient(), "jtn0123/frigate", server.url("/").toString()),
                verifier = ApkVerifier(FakeInspector(null, null)),
                installer = FakeInstaller(File(temp.root, "updates")),
                enabled = true,
                currentVersionCode = 13,
                currentVersionName = "0.9.0",
                deviceSdk = 34,
                clock = { 1L + AppUpdater.CHECK_INTERVAL_MS + 1_000L },
            )

            // Automatic check fails quietly on 403: no error shown, previously known update untouched.
            updater.checkIfDue()?.join()
            assertNull(updater.checkError)
            assertEquals(existing, updater.available)

            // Manual check shows the rate-limit error.
            updater.checkNow()?.join()
            assertEquals(uiText(R.string.update_error_rate_limited), updater.checkError)
        }
    }

    @Test
    fun staleStoredUpdateIsClearedAfterAppUpgrade() = runTest {
        startReleaseServer().use { server ->
            val store = testSettingsStore(File(temp.root, "upgraded.preferences_pb"), storeScope)
            store.updates.saveCheck(
                checkedAtMs = 5_000L,
                available = AvailableUpdate(
                    tagName = "android-v0.10.0",
                    versionCode = 14,
                    versionName = "0.10.0",
                    minSdk = 29,
                    apkName = "app.apk",
                    apkUrl = server.url("/app.apk").toString(),
                    apkSize = 100L,
                    sha256 = "a".repeat(64),
                    releaseNotes = "Notes",
                ),
            )

            val updater = AppUpdater(
                scope = updaterScope,
                preferences = store.updates,
                client = UpdateClient(createUpdateHttpClient(), "jtn0123/frigate", server.url("/").toString()),
                verifier = ApkVerifier(FakeInspector(null, null)),
                installer = FakeInstaller(File(temp.root, "updates")),
                enabled = true,
                currentVersionCode = 14,
                currentVersionName = "0.10.0",
                deviceSdk = 34,
                clock = { 6_000L },
            )

            updater.checkIfDue()?.join()
            assertNull(updater.available)
            assertFalse(updater.hasUpdate)
            assertNull(store.updates.record.first().available)
        }
    }

    @Test
    fun fullDownloadVerifyAndInstallFlowHandlesPendingUserActionAndSuccess() = runTest {
        val apkBytes = "valid-release-apk-bytes".toByteArray()
        val cert = "9".repeat(64)
        val events = MutableSharedFlow<InstallStatusEvent>(extraBufferCapacity = 4)
        startReleaseServer(apkBytes = apkBytes).use { server ->
            val store = testSettingsStore(File(temp.root, "install.preferences_pb"), storeScope)
            val updatesDir = File(temp.root, "updates").apply {
                mkdirs()
                File(this, "stale-old.apk").writeText("old")
            }
            val installer = FakeInstaller(updatesDir, permitted = true)
            val updater = AppUpdater(
                scope = updaterScope,
                preferences = store.updates,
                client = UpdateClient(createUpdateHttpClient(), "jtn0123/frigate", server.url("/").toString()),
                verifier = ApkVerifier(
                    FakeInspector(
                        archive = ApkMetadata("com.jtn.frigateviewer", 14L, setOf(cert)),
                        installed = ApkMetadata("com.jtn.frigateviewer", 13L, setOf(cert)),
                    ),
                ),
                installer = installer,
                enabled = true,
                currentVersionCode = 13,
                currentVersionName = "0.9.0",
                deviceSdk = 34,
                installEvents = events,
            )

            updater.checkNow()?.join()
            assertNotNull(updater.available)

            updater.startInstall()?.join()
            assertEquals(1, installer.installedFiles.size)
            assertFalse("Stale download must be cleaned up", File(updatesDir, "stale-old.apk").exists())
            assertFalse("Cached APK must be deleted after streaming to PackageInstaller", installer.installedFiles.single().exists())
            assertEquals(UpdateInstallState.Installing, updater.installState)

            // STATUS_PENDING_USER_ACTION transitions to PendingConfirmation.
            val confirmIntent = Intent("android.content.pm.action.CONFIRM_INSTALL")
            events.emit(InstallStatusEvent.PendingUserAction(100, confirmIntent))
            awaitState { updater.installState is UpdateInstallState.PendingConfirmation }
            updater.installs.confirmationLaunched(100)
            assertEquals(UpdateInstallState.Installing, updater.installState)

            // STATUS_SUCCESS finishes cleanly.
            events.emit(InstallStatusEvent.Success(100))
            awaitState { updater.installState == UpdateInstallState.Installed }
        }
    }

    private suspend fun assertVerificationRejected(
        label: String,
        apkBytes: ByteArray,
        manifestSha: String,
        archive: ApkMetadata?,
        installedCert: String,
        expectedErrorRes: Int,
    ) {
        startReleaseServer(apkBytes = apkBytes, manifestSha = manifestSha).use { server ->
            val updatesDir = File(temp.root, "updates-${label.replace(' ', '_')}")
            val installer = FakeInstaller(updatesDir, permitted = true)
            val updater = AppUpdater(
                scope = updaterScope,
                preferences = null,
                client = UpdateClient(createUpdateHttpClient(), "jtn0123/frigate", server.url("/").toString()),
                verifier = ApkVerifier(
                    FakeInspector(archive = archive, installed = ApkMetadata("com.jtn.frigateviewer", 13L, setOf(installedCert))),
                ),
                installer = installer,
                enabled = true,
                currentVersionCode = 13,
                currentVersionName = "0.9.0",
                deviceSdk = 34,
            )
            updater.checkNow()?.join()
            updater.startInstall()?.join()
            assertEquals(label, UpdateInstallState.Error(uiText(expectedErrorRes)), updater.installState)
            assertTrue("$label: installer must never be called", installer.installedFiles.isEmpty())
            assertTrue("$label: rejected APK must be deleted", updatesDir.listFiles().orEmpty().isEmpty())
        }
    }

    @Test
    fun verificationFailuresDeleteFileAndNeverInvokeInstaller() = runTest {
        val apkBytes = "tampered-apk".toByteArray()
        val sha = sha256Hex(apkBytes)
        val certA = "1".repeat(64)
        val certB = "2".repeat(64)

        assertVerificationRejected(
            "sha mismatch",
            apkBytes,
            "0".repeat(64),
            ApkMetadata("com.jtn.frigateviewer", 14L, setOf(certA)),
            certA,
            R.string.update_error_sha256,
        )
        assertVerificationRejected(
            "package mismatch",
            apkBytes,
            sha,
            ApkMetadata("com.evil.app", 14L, setOf(certA)),
            certA,
            R.string.update_error_package,
        )
        assertVerificationRejected(
            "version not newer",
            apkBytes,
            sha,
            ApkMetadata("com.jtn.frigateviewer", 13L, setOf(certA)),
            certA,
            R.string.update_error_version,
        )
        assertVerificationRejected(
            "cert mismatch",
            apkBytes,
            sha,
            ApkMetadata("com.jtn.frigateviewer", 14L, setOf(certB)),
            certA,
            R.string.update_error_signature,
        )
    }

    @Test
    fun permissionGateRequiresUnknownAppSourcesBeforeDownloading() = runTest {
        val apkBytes = "apk".toByteArray()
        val cert = "5".repeat(64)
        startReleaseServer(apkBytes = apkBytes).use { server ->
            val installer = FakeInstaller(File(temp.root, "perm-updates"), permitted = false)
            val updater = AppUpdater(
                scope = updaterScope,
                preferences = null,
                client = UpdateClient(createUpdateHttpClient(), "jtn0123/frigate", server.url("/").toString()),
                verifier = ApkVerifier(
                    FakeInspector(
                        archive = ApkMetadata("com.jtn.frigateviewer", 14L, setOf(cert)),
                        installed = ApkMetadata("com.jtn.frigateviewer", 13L, setOf(cert)),
                    ),
                ),
                installer = installer,
                enabled = true,
                currentVersionCode = 13,
                currentVersionName = "0.9.0",
                deviceSdk = 34,
            )

            updater.checkNow()?.join()
            assertNull(updater.startInstall())
            assertEquals(UpdateInstallState.PermissionRequired, updater.installState)
            assertTrue(installer.installedFiles.isEmpty())

            // After permission is granted, returning from settings starts download & install.
            installer.permitted = true
            updater.onPermissionSettingsReturned()
            awaitState { installer.installedFiles.size == 1 }
        }
    }

    @Test
    fun lockedStateBlocksInstallCancelsInFlightDownloadAndDropsPendingConfirmation() = runTest {
        val apkBytes = "apk-bytes".toByteArray()
        val cert = "7".repeat(64)
        val gate = CompletableDeferred<Unit>()
        val events = MutableSharedFlow<InstallStatusEvent>(extraBufferCapacity = 4)
        startReleaseServer(apkBytes = apkBytes, downloadGate = gate).use { server ->
            val updatesDir = File(temp.root, "lock-updates")
            val installer = FakeInstaller(updatesDir, permitted = true)
            val updater = AppUpdater(
                scope = updaterScope,
                preferences = null,
                client = UpdateClient(createUpdateHttpClient(), "jtn0123/frigate", server.url("/").toString()),
                verifier = ApkVerifier(
                    FakeInspector(
                        archive = ApkMetadata("com.jtn.frigateviewer", 14L, setOf(cert)),
                        installed = ApkMetadata("com.jtn.frigateviewer", 13L, setOf(cert)),
                    ),
                ),
                installer = installer,
                enabled = true,
                currentVersionCode = 13,
                currentVersionName = "0.9.0",
                deviceSdk = 34,
                installEvents = events,
            )

            updater.checkNow()?.join()

            // Locked before startInstall: blocked immediately.
            updater.onLockChanged(true)
            assertNull(updater.startInstall())
            assertEquals(UpdateInstallState.Error(uiText(R.string.update_locked_blocked)), updater.installState)
            assertTrue(installer.installedFiles.isEmpty())

            // Unlock, start download, then lock mid-download -> cancels and drops.
            updater.onLockChanged(false)
            updater.dismissInstallState()
            val job = requireNotNull(updater.startInstall())
            awaitState { updater.installState is UpdateInstallState.Downloading }
            updater.onLockChanged(true)
            gate.complete(Unit)
            job.join()
            assertEquals(UpdateInstallState.Error(uiText(R.string.update_locked_blocked)), updater.installState)
            assertTrue("Locked download must not install", installer.installedFiles.isEmpty())

            // Unlock and complete install commit, then lock before STATUS_PENDING_USER_ACTION arrives.
            updater.onLockChanged(false)
            updater.dismissInstallState()
            updater.startInstall()?.join()
            assertEquals(1, installer.installedFiles.size)

            updater.onLockChanged(true)
            events.emit(InstallStatusEvent.PendingUserAction(100, Intent("confirm")))
            awaitState { installer.abandonedSessions.contains(100) }
            assertEquals(UpdateInstallState.Error(uiText(R.string.update_locked_blocked)), updater.installState)
        }
    }

    private fun awaitState(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!condition()) {
            if (System.nanoTime() > deadline) {
                throw AssertionError("Timed out waiting for updater state")
            }
            Thread.sleep(10)
        }
    }
}
