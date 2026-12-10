package com.jtn.frigateviewer.update

import android.content.Intent
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.ui.testSettingsStore
import com.jtn.frigateviewer.ui.uiText
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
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
import org.junit.Assert.assertNotEquals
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
        var onInspectArchive: (() -> Unit)? = null,
    ) : ApkInspector {
        override fun inspectArchive(apkFile: File): ApkMetadata? {
            onInspectArchive?.invoke()
            return archive
        }

        override fun inspectInstalled(): ApkMetadata? = installed
    }

    private class FakeInstaller(
        override val updatesDir: File,
        var permitted: Boolean = true,
        var onInstall: (() -> Unit)? = null,
        var throwOnInstall: RuntimeException? = null,
    ) : ApkInstaller {
        val installedFiles = CopyOnWriteArrayList<File>()
        val abandonedSessions = CopyOnWriteArrayList<Int>()
        private val nextSession = AtomicInteger(100)

        override fun canRequestPackageInstalls(): Boolean = permitted

        override fun install(apkFile: File, expectedSha256: String): Int {
            onInstall?.invoke()
            throwOnInstall?.let { throw it }
            installedFiles += apkFile
            return nextSession.getAndIncrement()
        }

        override fun abandonSession(sessionId: Int) {
            abandonedSessions += sessionId
        }

        override fun cleanupOldDownloads(keep: File?) {
            val keepPath = keep?.canonicalPath
            if (updatesDir.exists()) {
                updatesDir.listFiles()?.forEach { file ->
                    if (keepPath == null || file.canonicalPath != keepPath) file.delete()
                }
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
        manifestCode: Int = 200,
        requestsCounter: AtomicInteger = AtomicInteger(0),
        downloadGate: CompletableDeferred<Unit>? = null,
        onDownloadRequest: (() -> Unit)? = null,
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
                    "/release.json" -> if (manifestCode != 200) {
                        MockResponse.Builder().code(manifestCode).body("error").build()
                    } else {
                        MockResponse.Builder().code(200).body(
                            """{"versionCode":$versionCode,"versionName":"$versionName",""" +
                                """"apk":"frigate-viewer-$versionName.apk","sha256":"$manifestSha","minSdk":$minSdk}""",
                        ).build()
                    }
                    "/app.apk" -> {
                        onDownloadRequest?.invoke()
                        if (downloadGate != null) runBlocking { downloadGate.await() }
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

            updater.checkIfDue()?.join()
            assertEquals(1, hits.get())
            assertEquals("0.10.0", updater.available?.versionName)
            val saved = store.updates.record.first()
            assertEquals(1_000_000_000L, saved.lastCheckMs)
            assertEquals(14, saved.available?.versionCode)

            now.addAndGet(AppUpdater.CHECK_INTERVAL_MS - 1_000L)
            updater.checkIfDue()?.join()
            assertEquals(1, hits.get())

            updater.checkNow()?.join()
            assertEquals(2, hits.get())

            now.addAndGet(AppUpdater.CHECK_INTERVAL_MS)
            updater.checkIfDue()?.join()
            assertEquals(3, hits.get())
        }
    }

    @Test
    fun failedAutomaticCheckIsThrottledFor24HoursWhileManualCheckIgnoresThrottle() = runTest {
        val hits = AtomicInteger(0)
        val now = AtomicLong(2_000_000_000L)
        startReleaseServer(releasesCode = 403, requestsCounter = hits).use { server ->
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
                clock = now::get,
            )

            // First automatic check fails quietly on 403, preserves stored update, and records attempt time.
            updater.checkIfDue()?.join()
            assertEquals(1, hits.get())
            assertNull(updater.checkError)
            assertEquals(existing, updater.available)
            assertEquals(2_000_000_000L, store.updates.record.first().lastCheckMs)

            // Second automatic check within 24 hours is throttled (no extra network call).
            now.addAndGet(AppUpdater.CHECK_INTERVAL_MS - 5_000L)
            updater.checkIfDue()?.join()
            assertEquals(1, hits.get())

            // Manual check ignores the 24-hour throttle and displays the rate-limit error.
            updater.checkNow()?.join()
            assertEquals(2, hits.get())
            assertEquals(uiText(R.string.update_error_rate_limited), updater.checkError)

            // After 24 hours, automatic check runs again.
            now.addAndGet(10_000L)
            updater.checkIfDue()?.join()
            assertEquals(3, hits.get())
        }
    }

    @Test
    fun failedManifestFetchPreservesStoredUpdateAndShowsManualError() = runTest {
        startReleaseServer(manifestCode = 500).use { server ->
            val store = testSettingsStore(File(temp.root, "manifest-fail.preferences_pb"), storeScope)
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

            updater.checkIfDue()?.join()
            assertEquals("Manifest failure must not clear stored update as UpToDate", existing, updater.available)
            assertNull(updater.checkError)

            updater.checkNow()?.join()
            assertEquals(uiText(R.string.update_error_invalid_response), updater.checkError)
            assertEquals(existing, updater.available)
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

            val confirmIntent = Intent("android.content.pm.action.CONFIRM_INSTALL")
            events.emit(InstallStatusEvent.PendingUserAction(100, confirmIntent))
            awaitState { updater.installState is UpdateInstallState.PendingConfirmation }
            updater.installs.confirmationLaunched(100)
            assertEquals(UpdateInstallState.Installing, updater.installState)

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

            installer.permitted = true
            updater.onPermissionSettingsReturned()
            awaitState { installer.installedFiles.size == 1 }
        }
    }

    @Test
    fun pendingUserActionArrivingWhileLockedAbandonsEventSessionDirectly() = runTest {
        val events = MutableSharedFlow<InstallStatusEvent>(extraBufferCapacity = 4)
        val installer = FakeInstaller(File(temp.root, "locked-event-updates"), permitted = true)
        val updater = AppUpdater(
            scope = updaterScope,
            preferences = null,
            client = UpdateClient(createUpdateHttpClient()),
            verifier = ApkVerifier(FakeInspector(null, null)),
            installer = installer,
            enabled = true,
            currentVersionCode = 13,
            currentVersionName = "0.9.0",
            deviceSdk = 34,
            installEvents = events,
        )

        // Lock BEFORE any activeSessionId exists, then deliver a PendingUserAction for session 999.
        updater.onLockChanged(true)
        assertTrue(installer.abandonedSessions.isEmpty())
        events.emit(InstallStatusEvent.PendingUserAction(999, Intent("confirm")))

        awaitState { installer.abandonedSessions.contains(999) }
        assertEquals(UpdateInstallState.Error(uiText(R.string.update_locked_blocked)), updater.installState)
    }

    @Test
    fun lockDuringSessionCommitAbandonsCommittedSession() = runTest {
        val apkBytes = "apk-commit-race".toByteArray()
        val cert = "7".repeat(64)
        val enteredCommit = CompletableDeferred<Unit>()
        val releaseCommit = CompletableDeferred<Unit>()
        startReleaseServer(apkBytes = apkBytes).use { server ->
            val updatesDir = File(temp.root, "commit-lock-updates")
            val installer = FakeInstaller(
                updatesDir = updatesDir,
                permitted = true,
                onInstall = {
                    enteredCommit.complete(Unit)
                    runBlocking { releaseCommit.await() }
                },
            )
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
            val job = requireNotNull(updater.startInstall())
            enteredCommit.await()
            updater.onLockChanged(true)
            releaseCommit.complete(Unit)
            job.join()

            assertTrue("Session committed during lock must be abandoned", installer.abandonedSessions.contains(100))
            assertTrue("Temp APK must be deleted", updatesDir.listFiles().orEmpty().isEmpty())
            assertEquals(UpdateInstallState.Error(uiText(R.string.update_locked_blocked)), updater.installState)
        }
    }

    @Test
    fun lockDuringVerificationDeletesApkAndNeverInstalls() = runTest {
        val apkBytes = "apk-verify-race".toByteArray()
        val cert = "8".repeat(64)
        val enteredVerify = CompletableDeferred<Unit>()
        val releaseVerify = CompletableDeferred<Unit>()
        startReleaseServer(apkBytes = apkBytes).use { server ->
            val updatesDir = File(temp.root, "verify-lock-updates")
            val installer = FakeInstaller(updatesDir, permitted = true)
            val updater = AppUpdater(
                scope = updaterScope,
                preferences = null,
                client = UpdateClient(createUpdateHttpClient(), "jtn0123/frigate", server.url("/").toString()),
                verifier = ApkVerifier(
                    FakeInspector(
                        archive = ApkMetadata("com.jtn.frigateviewer", 14L, setOf(cert)),
                        installed = ApkMetadata("com.jtn.frigateviewer", 13L, setOf(cert)),
                        onInspectArchive = {
                            enteredVerify.complete(Unit)
                            runBlocking { releaseVerify.await() }
                        },
                    ),
                ),
                installer = installer,
                enabled = true,
                currentVersionCode = 13,
                currentVersionName = "0.9.0",
                deviceSdk = 34,
            )

            updater.checkNow()?.join()
            val job = requireNotNull(updater.startInstall())
            enteredVerify.await()
            updater.onLockChanged(true)
            releaseVerify.complete(Unit)
            job.join()

            assertTrue("Locked verification must never invoke installer", installer.installedFiles.isEmpty())
            assertTrue("APK file must be deleted on lock during verify", updatesDir.listFiles().orEmpty().isEmpty())
            assertEquals(UpdateInstallState.Error(uiText(R.string.update_locked_blocked)), updater.installState)
        }
    }

    @Test
    fun cancellingAndRetryingUsesUniqueTempFilesAndIgnoresStaleSessionEvents() = runTest {
        val apkBytes = "retry-apk-bytes".toByteArray()
        val cert = "4".repeat(64)
        val events = MutableSharedFlow<InstallStatusEvent>(extraBufferCapacity = 4)
        val firstDownloadStarted = CompletableDeferred<Unit>()
        val firstDownloadGate = CompletableDeferred<Unit>()
        val attempt = AtomicInteger(0)

        startReleaseServer(
            apkBytes = apkBytes,
            onDownloadRequest = {
                if (attempt.incrementAndGet() == 1) {
                    firstDownloadStarted.complete(Unit)
                    runBlocking { firstDownloadGate.await() }
                }
            },
        ).use { server ->
            val updatesDir = File(temp.root, "retry-updates")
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
            val firstJob = requireNotNull(updater.startInstall())
            firstDownloadStarted.await()
            val firstFiles = updatesDir.listFiles().orEmpty().toList()
            updater.cancelInstall()
            firstDownloadGate.complete(Unit)
            firstJob.join()

            // Start second attempt and emit a stale Aborted event from a previously abandoned session (999).
            val secondJob = requireNotNull(updater.startInstall())
            events.emit(InstallStatusEvent.Aborted(999))
            secondJob.join()

            assertEquals(1, installer.installedFiles.size)
            if (firstFiles.isNotEmpty()) {
                assertNotEquals(firstFiles.single().name, installer.installedFiles.single().name)
            }
            assertEquals(UpdateInstallState.Installing, updater.installState)
        }
    }

    @Test
    fun illegalStateFromPackageInstallerSetsErrorWithoutCrashing() = runTest {
        val apkBytes = "apk-illegal-state".toByteArray()
        val cert = "6".repeat(64)
        startReleaseServer(apkBytes = apkBytes).use { server ->
            val updatesDir = File(temp.root, "illegal-state-updates")
            val installer = FakeInstaller(
                updatesDir = updatesDir,
                permitted = true,
                throwOnInstall = IllegalStateException("too many sessions"),
            )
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
            updater.startInstall()?.join()

            assertEquals(UpdateInstallState.Error(uiText(R.string.update_error_install)), updater.installState)
            assertTrue(updatesDir.listFiles().orEmpty().isEmpty())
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
