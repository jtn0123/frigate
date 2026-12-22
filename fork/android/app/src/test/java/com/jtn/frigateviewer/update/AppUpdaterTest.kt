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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

internal class FakeUpdateInspector(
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

internal class FakeUpdateInstaller(
    override val updatesDir: File,
    var permitted: Boolean = true,
    var onBeforeSessionCreated: (() -> Unit)? = null,
    var onInstall: ((Int) -> Unit)? = null,
    var throwOnInstall: RuntimeException? = null,
    var throwOnAbandon: (() -> Throwable?)? = null,
    var throwOnCleanup: (() -> Throwable?)? = null,
) : ApkInstaller {
    val installedFiles = CopyOnWriteArrayList<File>()
    val abandonedSessions = CopyOnWriteArrayList<Int>()
    val cleanupCalls = AtomicInteger(0)
    private val nextSession = AtomicInteger(100)

    override fun canRequestPackageInstalls(): Boolean = permitted

    override fun install(
        apkFile: File,
        expectedSha256: String,
        onSessionCreated: (Int) -> Unit,
    ): Int {
        onBeforeSessionCreated?.invoke()
        val sessionId = nextSession.getAndIncrement()
        var committed = false
        try {
            onSessionCreated(sessionId)
            onInstall?.invoke(sessionId)
            throwOnInstall?.let { throw it }
            installedFiles += apkFile
            committed = true
            return sessionId
        } finally {
            if (!committed) abandonSession(sessionId)
        }
    }

    override fun abandonSession(sessionId: Int) {
        abandonedSessions += sessionId
        throwOnAbandon?.invoke()?.let { throw it }
    }

    override fun cleanupOldDownloads(keep: File?) {
        cleanupCalls.incrementAndGet()
        throwOnCleanup?.invoke()?.let { throw it }
        val keepPath = keep?.canonicalPath
        if (updatesDir.exists()) {
            updatesDir.listFiles()?.forEach { file ->
                if (keepPath == null || file.canonicalPath != keepPath) file.delete()
            }
        }
    }
}

internal fun startTestReleaseServer(
    apkBytes: ByteArray = "signed-apk-content".toByteArray(),
    manifestSha: String = sha256Hex(apkBytes),
    versionCode: Int = 14,
    versionName: String = "0.10.0",
    minSdk: Int = 29,
    releasesCode: Int = 200,
    manifestCode: Int = 200,
    requestsCounter: AtomicInteger = AtomicInteger(0),
    releaseGate: CompletableDeferred<Unit>? = null,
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
                    if (releaseGate != null) runBlocking { releaseGate.await() }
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

internal fun awaitUpdaterState(condition: () -> Boolean) {
    val deadline = System.nanoTime() + 5_000_000_000L
    while (!condition()) {
        if (System.nanoTime() > deadline) {
            throw AssertionError("Timed out waiting for updater state")
        }
        Thread.sleep(10)
    }
}

class AppUpdaterTest {
    @get:Rule val temp = TemporaryFolder()

    private val storeScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val updaterScope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    @After
    fun tearDown() {
        updaterScope.cancel()
        storeScope.cancel()
    }

    @Test
    fun disabledUpdaterNeverChecksOrInstalls() = runTest {
        val hits = AtomicInteger(0)
        startTestReleaseServer(requestsCounter = hits).use { server ->
            val store = testSettingsStore(File(temp.root, "disabled.preferences_pb"), storeScope)
            val installer = FakeUpdateInstaller(File(temp.root, "updates"))
            val updater = AppUpdater(
                scope = updaterScope,
                preferences = store.updates,
                client = UpdateClient(createUpdateHttpClient(), "jtn0123/frigate", server.url("/").toString()),
                verifier = ApkVerifier(FakeUpdateInspector(null, null)),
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
    fun dailyThrottleAllowsManualChecksAfterFifteenMinutes() = runTest {
        val hits = AtomicInteger(0)
        val now = AtomicLong(1_000_000_000L)
        startTestReleaseServer(requestsCounter = hits).use { server ->
            val store = testSettingsStore(File(temp.root, "throttle.preferences_pb"), storeScope)
            val installer = FakeUpdateInstaller(File(temp.root, "updates"))
            val updater = AppUpdater(
                scope = updaterScope,
                preferences = store.updates,
                client = UpdateClient(createUpdateHttpClient(), "jtn0123/frigate", server.url("/").toString()),
                verifier = ApkVerifier(FakeUpdateInspector(null, null)),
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

            now.addAndGet(15L * 60_000L - 1L)
            repeat(10) { updater.checkNow()?.join() }
            assertEquals(1, hits.get())
            assertTrue(updater.recentlyChecked)
            now.incrementAndGet()
            updater.checkIfDue()?.join()
            assertEquals(1, hits.get())

            updater.checkNow()?.join()
            assertEquals(2, hits.get())
            assertFalse(updater.recentlyChecked)

            now.addAndGet(AppUpdater.CHECK_INTERVAL_MS)
            updater.checkIfDue()?.join()
            assertEquals(3, hits.get())
        }
    }

    @Test
    fun lockingDuringARequestKeepsTheCooldownAfterUnlock() = runTest {
        val hits = AtomicInteger(0)
        val gate = CompletableDeferred<Unit>()
        startTestReleaseServer(requestsCounter = hits, releaseGate = gate).use { server ->
            val store = testSettingsStore(File(temp.root, "lock.preferences_pb"), storeScope)
            val updater = AppUpdater(
                scope = updaterScope,
                preferences = store.updates,
                client = UpdateClient(createUpdateHttpClient(), "jtn0123/frigate", server.url("/").toString()),
                verifier = ApkVerifier(FakeUpdateInspector(null, null)),
                installer = FakeUpdateInstaller(File(temp.root, "updates")),
                enabled = true,
                currentVersionCode = 13,
                currentVersionName = "0.9.0",
                deviceSdk = 34,
                clock = { 4_000_000_000L },
            )
            val pending = requireNotNull(updater.checkIfDue())
            try {
                awaitUpdaterState { hits.get() == 1 }
                assertNull(updater.checkNow())
                assertEquals(4_000_000_000L, store.updates.record.first().lastCheckMs)
                updater.onLockChanged(true)
            } finally {
                gate.complete(Unit)
            }
            pending.join()
            updater.onLockChanged(false)
            updater.checkIfDue()?.join()
            updater.checkNow()?.join()
            assertEquals(1, hits.get())
            assertNull(updater.available)
        }
    }

    @Test
    fun manualRateLimitPersistsAcrossRestartsAndDelaysAutomaticRetry() = runTest {
        val hits = AtomicInteger(0)
        val now = AtomicLong(2_000_000_000L)
        startTestReleaseServer(releasesCode = 403, requestsCounter = hits).use { server ->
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

            fun newUpdater() = AppUpdater(
                scope = updaterScope,
                preferences = store.updates,
                client = UpdateClient(createUpdateHttpClient(), "jtn0123/frigate", server.url("/").toString()),
                verifier = ApkVerifier(FakeUpdateInspector(null, null)),
                installer = FakeUpdateInstaller(File(temp.root, "updates")),
                enabled = true,
                currentVersionCode = 13,
                currentVersionName = "0.9.0",
                deviceSdk = 34,
                clock = now::get,
            )

            val updater = newUpdater()
            updater.checkIfDue()?.join()
            assertEquals(1, hits.get())
            assertNull(updater.checkError)
            assertEquals(existing, updater.available)
            assertEquals(2_000_000_000L, store.updates.record.first().lastCheckMs)

            now.addAndGet(AppUpdater.CHECK_INTERVAL_MS - 5_000L)
            updater.checkIfDue()?.join()
            assertEquals(1, hits.get())

            updater.checkNow()?.join()
            assertEquals(2, hits.get())
            assertEquals(uiText(R.string.update_error_rate_limited), updater.checkError)

            now.addAndGet(10_000L)
            val restarted = newUpdater()
            restarted.checkIfDue()?.join()
            repeat(10) { restarted.checkNow()?.join() }
            assertEquals(2, hits.get())
            assertEquals(uiText(R.string.update_error_rate_limited), restarted.checkError)
            assertEquals(existing, restarted.available)
            now.addAndGet(60L * 60_000L - 10_001L)
            restarted.checkNow()?.join()
            assertEquals(2, hits.get())
            now.incrementAndGet()
            restarted.checkNow()?.join()
            assertEquals(3, hits.get())
        }
    }

    @Test
    fun networkFailureRetriesAfterSixHoursAndPersistsBackoff() = runTest {
        val now = AtomicLong(3_000_000_000L)
        val deadServer = MockWebServer()
        deadServer.start()
        val deadUrl = deadServer.url("/").toString()
        deadServer.close()

        val store = testSettingsStore(File(temp.root, "network-backoff.preferences_pb"), storeScope)
        val offlineUpdater = AppUpdater(
            scope = updaterScope,
            preferences = store.updates,
            client = UpdateClient(createUpdateHttpClient(), "jtn0123/frigate", deadUrl),
            verifier = ApkVerifier(FakeUpdateInspector(null, null)),
            installer = FakeUpdateInstaller(File(temp.root, "updates")),
            enabled = true,
            currentVersionCode = 13,
            currentVersionName = "0.9.0",
            deviceSdk = 34,
            clock = now::get,
        )
        offlineUpdater.checkIfDue()?.join()
        val saved = store.updates.record.first()
        assertEquals(3_000_000_000L, saved.lastCheckMs)
        assertEquals(AppUpdater.FAILURE_RETRY_INTERVAL_MS, saved.retryIntervalMs)

        // Fresh updater after restart honors the 1-hour backoff, then retries once 1 hour passes.
        val hits = AtomicInteger(0)
        startTestReleaseServer(requestsCounter = hits).use { liveServer ->
            val recovered = AppUpdater(
                scope = updaterScope,
                preferences = store.updates,
                client = UpdateClient(createUpdateHttpClient(), "jtn0123/frigate", liveServer.url("/").toString()),
                verifier = ApkVerifier(FakeUpdateInspector(null, null)),
                installer = FakeUpdateInstaller(File(temp.root, "updates")),
                enabled = true,
                currentVersionCode = 13,
                currentVersionName = "0.9.0",
                deviceSdk = 34,
                clock = now::get,
            )

            now.addAndGet(AppUpdater.FAILURE_RETRY_INTERVAL_MS - 1_000L)
            recovered.checkIfDue()?.join()
            assertEquals(0, hits.get())

            now.addAndGet(1_000L)
            recovered.checkIfDue()?.join()
            assertEquals(1, hits.get())
            assertEquals("0.10.0", recovered.available?.versionName)
            assertEquals(AppUpdater.CHECK_INTERVAL_MS, store.updates.record.first().retryIntervalMs)

            // After succeeding, automatic checks return to the 24-hour throttle.
            now.addAndGet(AppUpdater.FAILURE_RETRY_INTERVAL_MS)
            recovered.checkIfDue()?.join()
            assertEquals(1, hits.get())
        }
    }

    @Test
    fun transientServerErrorUsesSixHourRetryWhileHttp429Keeps24HourThrottle() = runTest {
        val transientHits = AtomicInteger(0)
        val now = AtomicLong(4_000_000_000L)
        startTestReleaseServer(releasesCode = 500, requestsCounter = transientHits).use { server ->
            val store = testSettingsStore(File(temp.root, "http500.preferences_pb"), storeScope)
            val updater = AppUpdater(
                scope = updaterScope,
                preferences = store.updates,
                client = UpdateClient(createUpdateHttpClient(), "jtn0123/frigate", server.url("/").toString()),
                verifier = ApkVerifier(FakeUpdateInspector(null, null)),
                installer = FakeUpdateInstaller(File(temp.root, "updates")),
                enabled = true,
                currentVersionCode = 13,
                currentVersionName = "0.9.0",
                deviceSdk = 34,
                clock = now::get,
            )
            updater.checkIfDue()?.join()
            assertEquals(1, transientHits.get())
            now.addAndGet(AppUpdater.FAILURE_RETRY_INTERVAL_MS - 1_000L)
            updater.checkIfDue()?.join()
            assertEquals(1, transientHits.get())
            now.addAndGet(1_000L)
            updater.checkIfDue()?.join()
            assertEquals(2, transientHits.get())
        }

        val rateLimitHits = AtomicInteger(0)
        startTestReleaseServer(releasesCode = 429, requestsCounter = rateLimitHits).use { server ->
            val store = testSettingsStore(File(temp.root, "http429.preferences_pb"), storeScope)
            val updater = AppUpdater(
                scope = updaterScope,
                preferences = store.updates,
                client = UpdateClient(createUpdateHttpClient(), "jtn0123/frigate", server.url("/").toString()),
                verifier = ApkVerifier(FakeUpdateInspector(null, null)),
                installer = FakeUpdateInstaller(File(temp.root, "updates")),
                enabled = true,
                currentVersionCode = 13,
                currentVersionName = "0.9.0",
                deviceSdk = 34,
                clock = now::get,
            )
            updater.checkIfDue()?.join()
            assertEquals(1, rateLimitHits.get())
            assertEquals(AppUpdater.CHECK_INTERVAL_MS, store.updates.record.first().retryIntervalMs)
            now.addAndGet(AppUpdater.FAILURE_RETRY_INTERVAL_MS)
            updater.checkIfDue()?.join()
            assertEquals(1, rateLimitHits.get())
            now.addAndGet(AppUpdater.CHECK_INTERVAL_MS)
            updater.checkIfDue()?.join()
            assertEquals(2, rateLimitHits.get())
        }
    }

    @Test
    fun failedManifestFetchPreservesStoredUpdateAndShowsManualError() = runTest {
        startTestReleaseServer(manifestCode = 500).use { server ->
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
                verifier = ApkVerifier(FakeUpdateInspector(null, null)),
                installer = FakeUpdateInstaller(File(temp.root, "updates")),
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
        startTestReleaseServer().use { server ->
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
                verifier = ApkVerifier(FakeUpdateInspector(null, null)),
                installer = FakeUpdateInstaller(File(temp.root, "updates")),
                enabled = true,
                currentVersionCode = 14,
                currentVersionName = "0.10.0",
                deviceSdk = 34,
                clock = { 6_000L },
            )

            updater.checkIfDue()?.join()
            assertNull(updater.available)
            assertFalse(updater.hasUpdate)
            assertNull(store.updates.record.first { it.available == null }.available)
        }
    }

    @Test
    fun fullDownloadVerifyAndInstallFlowHandlesPendingUserActionAndSuccess() = runTest {
        val apkBytes = "valid-release-apk-bytes".toByteArray()
        val cert = "9".repeat(64)
        val events = MutableSharedFlow<InstallStatusEvent>(extraBufferCapacity = 4)
        startTestReleaseServer(apkBytes = apkBytes).use { server ->
            val store = testSettingsStore(File(temp.root, "install.preferences_pb"), storeScope)
            val updatesDir = File(temp.root, "updates").apply {
                mkdirs()
                File(this, "stale-old.apk").writeText("old")
            }
            val installer = FakeUpdateInstaller(updatesDir, permitted = true)
            val updater = AppUpdater(
                scope = updaterScope,
                preferences = store.updates,
                client = UpdateClient(createUpdateHttpClient(), "jtn0123/frigate", server.url("/").toString()),
                verifier = ApkVerifier(
                    FakeUpdateInspector(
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

            events.subscriptionCount.first { it > 0 }
            updater.checkNow()?.join()
            assertNotNull(updater.available)

            updater.startInstall()?.join()
            assertEquals(1, installer.installedFiles.size)
            assertFalse("Stale download must be cleaned up", File(updatesDir, "stale-old.apk").exists())
            assertFalse("Cached APK must be deleted after streaming to PackageInstaller", installer.installedFiles.single().exists())
            assertEquals(UpdateInstallState.Installing, updater.installState)

            val confirmIntent = Intent("android.content.pm.action.CONFIRM_INSTALL")
            events.emit(InstallStatusEvent.PendingUserAction(100, confirmIntent))
            awaitUpdaterState { updater.installState is UpdateInstallState.PendingConfirmation }
            updater.installs.confirmationLaunched(100)
            assertEquals(UpdateInstallState.Installing, updater.installState)

            events.emit(InstallStatusEvent.Success(100))
            awaitUpdaterState { updater.installState == UpdateInstallState.Installed }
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
        startTestReleaseServer(apkBytes = apkBytes, manifestSha = manifestSha).use { server ->
            val updatesDir = File(temp.root, "updates-${label.replace(' ', '_')}")
            val installer = FakeUpdateInstaller(updatesDir, permitted = true)
            val updater = AppUpdater(
                scope = updaterScope,
                preferences = null,
                client = UpdateClient(createUpdateHttpClient(), "jtn0123/frigate", server.url("/").toString()),
                verifier = ApkVerifier(
                    FakeUpdateInspector(archive = archive, installed = ApkMetadata("com.jtn.frigateviewer", 13L, setOf(installedCert))),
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
        startTestReleaseServer(apkBytes = apkBytes).use { server ->
            val installer = FakeUpdateInstaller(File(temp.root, "perm-updates"), permitted = false)
            val updater = AppUpdater(
                scope = updaterScope,
                preferences = null,
                client = UpdateClient(createUpdateHttpClient(), "jtn0123/frigate", server.url("/").toString()),
                verifier = ApkVerifier(
                    FakeUpdateInspector(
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
            awaitUpdaterState { installer.installedFiles.size == 1 }
        }
    }
}
