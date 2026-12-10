package com.jtn.frigateviewer.update

import android.content.Intent
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.runWithDeadline
import com.jtn.frigateviewer.ui.uiText
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AppUpdaterInstallRaceTest {
    @get:Rule val temp = TemporaryFolder()

    private val updaterScope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    @After
    fun tearDown() {
        updaterScope.cancel()
    }

    private fun newUpdater(
        baseUrl: String,
        installer: FakeUpdateInstaller,
        inspector: FakeUpdateInspector,
        events: Flow<InstallStatusEvent> = MutableSharedFlow(extraBufferCapacity = 4),
        io: CoroutineDispatcher = Dispatchers.IO,
        main: CoroutineContext = EmptyCoroutineContext,
        scope: CoroutineScope = updaterScope,
        logWarning: (String) -> Unit = {},
    ): AppUpdater = AppUpdater(
        scope = scope,
        preferences = null,
        client = UpdateClient(createUpdateHttpClient(), "jtn0123/frigate", baseUrl),
        verifier = ApkVerifier(inspector),
        installer = installer,
        enabled = true,
        currentVersionCode = 13,
        currentVersionName = "0.9.0",
        deviceSdk = 34,
        io = io,
        main = main,
        installEvents = events,
        logWarning = logWarning,
    )

    @Test
    fun pendingUserActionArrivingWhileLockedAbandonsEventSessionDirectly() = runTest {
        val events = MutableSharedFlow<InstallStatusEvent>(extraBufferCapacity = 4)
        val installer = FakeUpdateInstaller(File(temp.root, "locked-event-updates"), permitted = true)
        val updater = newUpdater("https://api.github.com", installer, FakeUpdateInspector(null, null), events)

        events.subscriptionCount.first { it > 0 }
        updater.onLockChanged(true)
        assertTrue(installer.abandonedSessions.isEmpty())
        events.emit(InstallStatusEvent.PendingUserAction(999, Intent()))

        awaitUpdaterState {
            installer.abandonedSessions.contains(999) &&
                updater.installState == UpdateInstallState.Error(uiText(R.string.update_locked_blocked))
        }
        assertEquals(UpdateInstallState.Error(uiText(R.string.update_locked_blocked)), updater.installState)
    }

    @Test
    fun broadcastArrivingDuringSessionCommitIsNotDropped() = runTest {
        val apkBytes = "apk-early-broadcast".toByteArray()
        val cert = "3".repeat(64)
        val events = MutableSharedFlow<InstallStatusEvent>(extraBufferCapacity = 4)
        val eventHandled = CompletableDeferred<Unit>()
        // emit() runs the collector inline, so completing after emit() proves handleEvent finished before install() returns.
        val trackedEvents = flow {
            events.collect { event ->
                emit(event)
                eventHandled.complete(Unit)
            }
        }
        val confirmIntent = Intent()
        startTestReleaseServer(apkBytes = apkBytes).use { server ->
            val installer = FakeUpdateInstaller(
                updatesDir = File(temp.root, "early-broadcast-updates"),
                permitted = true,
                onInstall = { sessionId ->
                    // Broadcast arrives and finishes handling before install() returns to verifyAndCommit().
                    assertTrue(events.tryEmit(InstallStatusEvent.PendingUserAction(sessionId, confirmIntent)))
                    runWithDeadline("early install broadcast to be handled") { eventHandled.await() }
                },
            )
            val inspector = FakeUpdateInspector(
                archive = ApkMetadata("com.jtn.frigateviewer", 14L, setOf(cert)),
                installed = ApkMetadata("com.jtn.frigateviewer", 13L, setOf(cert)),
            )
            val updater = newUpdater(server.url("/").toString(), installer, inspector, trackedEvents)

            events.subscriptionCount.first { it > 0 }
            updater.checkNow()?.join()
            updater.startInstall()?.join()

            assertTrue(
                "Early broadcast handled during commit must not be dropped",
                updater.installState is UpdateInstallState.PendingConfirmation,
            )
            val state = updater.installState as UpdateInstallState.PendingConfirmation
            assertEquals(100, state.sessionId)
            assertSame(confirmIntent, state.confirmIntent)
        }
    }

    @Test
    fun lockBeforeSessionCreatedCallbackAbandonsCommittedSession() = runTest {
        val apkBytes = "apk-pre-callback-lock-race".toByteArray()
        val cert = "9".repeat(64)
        val enteredBeforeCallback = CompletableDeferred<Unit>()
        val releaseBeforeCallback = CompletableDeferred<Unit>()
        startTestReleaseServer(apkBytes = apkBytes).use { server ->
            val updatesDir = File(temp.root, "pre-callback-lock-updates")
            val installer = FakeUpdateInstaller(
                updatesDir = updatesDir,
                permitted = true,
                onBeforeSessionCreated = {
                    enteredBeforeCallback.complete(Unit)
                    runWithDeadline("pre-callback lock gate") { releaseBeforeCallback.await() }
                },
            )
            val inspector = FakeUpdateInspector(
                archive = ApkMetadata("com.jtn.frigateviewer", 14L, setOf(cert)),
                installed = ApkMetadata("com.jtn.frigateviewer", 13L, setOf(cert)),
            )
            val updater = newUpdater(server.url("/").toString(), installer, inspector)

            updater.checkNow()?.join()
            val job = requireNotNull(updater.startInstall())
            enteredBeforeCallback.await()
            updater.onLockChanged(true)
            assertTrue("abort() has no session id to abandon before onSessionCreated runs", installer.abandonedSessions.isEmpty())
            releaseBeforeCallback.complete(Unit)
            job.join()

            assertEquals("Post-commit lock check must abandon the session", listOf(100), installer.abandonedSessions)
            assertTrue("Temp APK must be deleted", updatesDir.listFiles().orEmpty().isEmpty())
            assertEquals(UpdateInstallState.Error(uiText(R.string.update_locked_blocked)), updater.installState)
        }
    }

    @Test
    fun lockDuringSessionCommitAbandonsCommittedSession() = runTest {
        val apkBytes = "apk-commit-race".toByteArray()
        val cert = "7".repeat(64)
        val enteredCommit = CompletableDeferred<Unit>()
        val releaseCommit = CompletableDeferred<Unit>()
        startTestReleaseServer(apkBytes = apkBytes).use { server ->
            val updatesDir = File(temp.root, "commit-lock-updates")
            val installer = FakeUpdateInstaller(
                updatesDir = updatesDir,
                permitted = true,
                onInstall = {
                    enteredCommit.complete(Unit)
                    runBlocking { releaseCommit.await() }
                },
            )
            val inspector = FakeUpdateInspector(
                archive = ApkMetadata("com.jtn.frigateviewer", 14L, setOf(cert)),
                installed = ApkMetadata("com.jtn.frigateviewer", 13L, setOf(cert)),
            )
            val updater = newUpdater(server.url("/").toString(), installer, inspector)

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
        startTestReleaseServer(apkBytes = apkBytes).use { server ->
            val updatesDir = File(temp.root, "verify-lock-updates")
            val installer = FakeUpdateInstaller(updatesDir, permitted = true)
            val inspector = FakeUpdateInspector(
                archive = ApkMetadata("com.jtn.frigateviewer", 14L, setOf(cert)),
                installed = ApkMetadata("com.jtn.frigateviewer", 13L, setOf(cert)),
                onInspectArchive = {
                    enteredVerify.complete(Unit)
                    runBlocking { releaseVerify.await() }
                },
            )
            val updater = newUpdater(server.url("/").toString(), installer, inspector)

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
    fun cancellingAndRetryingUsesUniqueTempFiles() = runTest {
        val apkBytes = "retry-apk-bytes".toByteArray()
        val cert = "4".repeat(64)
        val firstDownloadStarted = CompletableDeferred<Unit>()
        val firstDownloadGate = CompletableDeferred<Unit>()
        val attempt = AtomicInteger(0)

        startTestReleaseServer(
            apkBytes = apkBytes,
            onDownloadRequest = {
                if (attempt.incrementAndGet() == 1) {
                    firstDownloadStarted.complete(Unit)
                    runBlocking { firstDownloadGate.await() }
                }
            },
        ).use { server ->
            val updatesDir = File(temp.root, "retry-updates")
            val installer = FakeUpdateInstaller(updatesDir, permitted = true)
            val inspector = FakeUpdateInspector(
                archive = ApkMetadata("com.jtn.frigateviewer", 14L, setOf(cert)),
                installed = ApkMetadata("com.jtn.frigateviewer", 13L, setOf(cert)),
            )
            val updater = newUpdater(server.url("/").toString(), installer, inspector)

            updater.checkNow()?.join()
            val firstJob = requireNotNull(updater.startInstall())
            firstDownloadStarted.await()
            val firstFiles = updatesDir.listFiles().orEmpty().toList()
            updater.cancelInstall()
            firstDownloadGate.complete(Unit)
            firstJob.join()

            requireNotNull(updater.startInstall()).join()

            assertEquals(1, installer.installedFiles.size)
            if (firstFiles.isNotEmpty()) {
                assertNotEquals(firstFiles.single().name, installer.installedFiles.single().name)
            }
            assertEquals(UpdateInstallState.Installing, updater.installState)
        }
    }

    @Test
    fun staleEventsAfterCommitAreIgnoredAndDoNotTriggerCleanup() = runTest {
        val apkBytes = "stale-event-apk".toByteArray()
        val cert = "4".repeat(64)
        val events = MutableSharedFlow<InstallStatusEvent>(extraBufferCapacity = 4)
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { serialIo ->
            startTestReleaseServer(apkBytes = apkBytes).use { server ->
                val installer = FakeUpdateInstaller(File(temp.root, "stale-events-updates"), permitted = true)
                val inspector = FakeUpdateInspector(
                    archive = ApkMetadata("com.jtn.frigateviewer", 14L, setOf(cert)),
                    installed = ApkMetadata("com.jtn.frigateviewer", 13L, setOf(cert)),
                )
                val updater = newUpdater(server.url("/").toString(), installer, inspector, events, io = serialIo)

                events.subscriptionCount.first { it > 0 }
                updater.checkNow()?.join()
                requireNotNull(updater.startInstall()).join()
                assertEquals(UpdateInstallState.Installing, updater.installState)

                // Drain startup and download-setup work on the FIFO IO dispatcher before snapshotting cleanup count.
                withContext(serialIo) {}
                val cleanupsBefore = installer.cleanupCalls.get()
                val realConfirm = Intent()
                events.emit(InstallStatusEvent.Aborted(999))
                events.emit(InstallStatusEvent.Failed(998, uiText(R.string.update_error_install)))
                events.emit(InstallStatusEvent.PendingUserAction(997, Intent()))
                events.emit(InstallStatusEvent.PendingUserAction(100, realConfirm))

                awaitUpdaterState {
                    (updater.installState as? UpdateInstallState.PendingConfirmation)?.confirmIntent === realConfirm
                }
                // Drain any cleanup tasks that unfiltered stale Aborted/Failed events would have queued on serialIo.
                withContext(serialIo) {}
                assertEquals("Stale Aborted/Failed must not trigger cleanup", cleanupsBefore, installer.cleanupCalls.get())

                events.emit(InstallStatusEvent.Success(100))
                awaitUpdaterState { updater.installState == UpdateInstallState.Installed }
                withContext(serialIo) {}
                assertEquals("Matching Success must trigger cleanup", cleanupsBefore + 1, installer.cleanupCalls.get())
            }
        }
    }

    @Test
    fun illegalStateFromPackageInstallerSetsErrorWithoutCrashing() = runTest {
        val apkBytes = "apk-illegal-state".toByteArray()
        val cert = "6".repeat(64)
        startTestReleaseServer(apkBytes = apkBytes).use { server ->
            val updatesDir = File(temp.root, "illegal-state-updates")
            val installer = FakeUpdateInstaller(
                updatesDir = updatesDir,
                permitted = true,
                throwOnInstall = IllegalStateException("too many sessions"),
            )
            val inspector = FakeUpdateInspector(
                archive = ApkMetadata("com.jtn.frigateviewer", 14L, setOf(cert)),
                installed = ApkMetadata("com.jtn.frigateviewer", 13L, setOf(cert)),
            )
            val updater = newUpdater(server.url("/").toString(), installer, inspector)

            updater.checkNow()?.join()
            updater.startInstall()?.join()

            assertEquals(UpdateInstallState.Error(uiText(R.string.update_error_install)), updater.installState)
            assertTrue(updatesDir.listFiles().orEmpty().isEmpty())
        }
    }

    private class ManualMainDispatcher : CoroutineDispatcher() {
        private val queue = ConcurrentLinkedQueue<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            queue.add(block)
        }

        fun drainAll() {
            while (true) {
                val next = queue.poll() ?: break
                next.run()
            }
        }
    }

    private suspend fun assertProgressAfterAbortDoesNotOverwriteState(
        dirName: String,
        triggerAbort: (AppUpdater) -> Unit,
        expectedState: UpdateInstallState,
    ) {
        val apkBytes = "apk-progress-race".toByteArray()
        val cert = "a".repeat(64)
        val downloadStarted = CompletableDeferred<Unit>()
        val releaseDownload = CompletableDeferred<Unit>()
        startTestReleaseServer(
            apkBytes = apkBytes,
            downloadGate = releaseDownload,
            onDownloadRequest = { downloadStarted.complete(Unit) },
        ).use { server ->
            val manualMain = ManualMainDispatcher()
            val installer = FakeUpdateInstaller(File(temp.root, dirName), permitted = true)
            val inspector = FakeUpdateInspector(
                archive = ApkMetadata("com.jtn.frigateviewer", 14L, setOf(cert)),
                installed = ApkMetadata("com.jtn.frigateviewer", 13L, setOf(cert)),
            )
            val updater = newUpdater(server.url("/").toString(), installer, inspector, main = manualMain)

            updater.checkNow()?.join()
            val job = requireNotNull(updater.startInstall())
            manualMain.drainAll()
            awaitUpdaterState {
                manualMain.drainAll()
                downloadStarted.isCompleted && updater.installState is UpdateInstallState.Downloading
            }

            // Progress runs asynchronously on the main dispatcher rather than mutating state inline on the caller thread.
            updater.installs.reportDownloadProgress(job, 512L, 1024L)
            assertEquals(UpdateInstallState.Downloading(0L, apkBytes.size.toLong()), updater.installState)
            manualMain.drainAll()
            assertEquals(UpdateInstallState.Downloading(512L, 1024L), updater.installState)

            // Queue another progress update, then abort before main drains: state must remain expectedState.
            updater.installs.reportDownloadProgress(job, 768L, 1024L)
            triggerAbort(updater)
            assertEquals(expectedState, updater.installState)
            manualMain.drainAll()
            assertEquals(expectedState, updater.installState)

            // Late progress fired after abort must also leave expectedState intact.
            updater.installs.reportDownloadProgress(job, 1024L, 1024L)
            manualMain.drainAll()
            assertEquals(expectedState, updater.installState)
            releaseDownload.complete(Unit)
            awaitUpdaterState {
                manualMain.drainAll()
                job.isCompleted
            }
            assertEquals(expectedState, updater.installState)
        }
    }

    @Test
    fun downloadProgressAfterCancelLeavesStateIdle() = runTest {
        assertProgressAfterAbortDoesNotOverwriteState(
            dirName = "progress-cancel-updates",
            triggerAbort = { it.cancelInstall() },
            expectedState = UpdateInstallState.Idle,
        )
    }

    @Test
    fun downloadProgressAfterLockLeavesLockedError() = runTest {
        assertProgressAfterAbortDoesNotOverwriteState(
            dirName = "progress-lock-updates",
            triggerAbort = { it.onLockChanged(true) },
            expectedState = UpdateInstallState.Error(uiText(R.string.update_locked_blocked)),
        )
    }

    @Test
    fun cancelDuringSessionCommitAbandonsSessionAndLeavesIdle() = runTest {
        val apkBytes = "apk-commit-cancel".toByteArray()
        val cert = "7".repeat(64)
        val enteredCommit = CompletableDeferred<Unit>()
        val releaseCommit = CompletableDeferred<Unit>()
        startTestReleaseServer(apkBytes = apkBytes).use { server ->
            val updatesDir = File(temp.root, "commit-cancel-updates")
            val installer = FakeUpdateInstaller(
                updatesDir = updatesDir,
                permitted = true,
                onInstall = {
                    enteredCommit.complete(Unit)
                    runBlocking { releaseCommit.await() }
                },
            )
            val inspector = FakeUpdateInspector(
                archive = ApkMetadata("com.jtn.frigateviewer", 14L, setOf(cert)),
                installed = ApkMetadata("com.jtn.frigateviewer", 13L, setOf(cert)),
            )
            val updater = newUpdater(server.url("/").toString(), installer, inspector)

            updater.checkNow()?.join()
            val job = requireNotNull(updater.startInstall())
            enteredCommit.await()
            updater.cancelInstall()
            releaseCommit.complete(Unit)
            job.join()

            assertTrue("Cancelled commit session must be abandoned", installer.abandonedSessions.contains(100))
            assertTrue("Temp APK must be deleted", updatesDir.listFiles().orEmpty().isEmpty())
            assertEquals(UpdateInstallState.Idle, updater.installState)
        }
    }

    @Test
    fun cancelBeforeCommitSkipsCommitAndAbandonsSession() = runTest {
        val apkBytes = "apk-pre-commit-cancel".toByteArray()
        val cert = "7".repeat(64)
        val enteredBeforeCallback = CompletableDeferred<Unit>()
        val releaseBeforeCallback = CompletableDeferred<Unit>()
        val events = MutableSharedFlow<InstallStatusEvent>(extraBufferCapacity = 4)
        startTestReleaseServer(apkBytes = apkBytes).use { server ->
            val updatesDir = File(temp.root, "pre-commit-cancel-updates")
            val installer = FakeUpdateInstaller(
                updatesDir = updatesDir,
                permitted = true,
                onBeforeSessionCreated = {
                    enteredBeforeCallback.complete(Unit)
                    runWithDeadline("pre-commit cancel gate") { releaseBeforeCallback.await() }
                },
            )
            val inspector = FakeUpdateInspector(
                archive = ApkMetadata("com.jtn.frigateviewer", 14L, setOf(cert)),
                installed = ApkMetadata("com.jtn.frigateviewer", 13L, setOf(cert)),
            )
            val updater = newUpdater(server.url("/").toString(), installer, inspector, events = events)

            events.subscriptionCount.first { it > 0 }
            updater.checkNow()?.join()
            val job = requireNotNull(updater.startInstall())
            enteredBeforeCallback.await()
            updater.cancelInstall()
            releaseBeforeCallback.complete(Unit)
            job.join()

            assertTrue("Cancelled install must never commit", installer.installedFiles.isEmpty())
            assertEquals("Uncommitted session must be abandoned", listOf(100), installer.abandonedSessions)
            assertTrue("Temp APK must be deleted", updatesDir.listFiles().orEmpty().isEmpty())
            assertEquals(UpdateInstallState.Idle, updater.installState)

            // No activeSessionId was registered, so a stray broadcast for session 100 cannot trigger confirmation.
            events.emit(InstallStatusEvent.PendingUserAction(100, Intent()))
            assertEquals(UpdateInstallState.Idle, updater.installState)
        }
    }

    @Test
    fun throwingCleanupAndAbandonNeverEscapeLaunchedCoroutines() = runTest {
        val apkBytes = "apk-cleanup-throw".toByteArray()
        val cert = "8".repeat(64)
        val events = MutableSharedFlow<InstallStatusEvent>(extraBufferCapacity = 4)
        val uncaught = CopyOnWriteArrayList<Throwable>()
        val warnings = CopyOnWriteArrayList<String>()
        // Plain Job() (not SupervisorJob) so any uncaught exception cancels the scope too.
        val unguardedScope = CoroutineScope(Dispatchers.Default + Job() + CoroutineExceptionHandler { _, e -> uncaught += e })
        val abandonErrors = ArrayDeque<Throwable>(
            listOf(
                IllegalStateException("/data/user/0/session-secret"),
                SecurityException("/data/user/0/locked-session-secret"),
            ),
        )
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { serialIo ->
            try {
                startTestReleaseServer(apkBytes = apkBytes).use { server ->
                    val installer = FakeUpdateInstaller(
                        updatesDir = File(temp.root, "throw-cleanup-updates"),
                        permitted = true,
                        throwOnAbandon = { abandonErrors.removeFirstOrNull() },
                        throwOnCleanup = { IOException("/data/user/0/cache-secret.apk") },
                    )
                    val inspector = FakeUpdateInspector(
                        archive = ApkMetadata("com.jtn.frigateviewer", 14L, setOf(cert)),
                        installed = ApkMetadata("com.jtn.frigateviewer", 13L, setOf(cert)),
                    )
                    val updater = newUpdater(
                        server.url("/").toString(),
                        installer,
                        inspector,
                        events = events,
                        io = serialIo,
                        scope = unguardedScope,
                        logWarning = { warnings += it },
                    )

                    events.subscriptionCount.first { it > 0 }
                    updater.checkNow()?.join()
                    requireNotNull(updater.startInstall()).join()
                    updater.cancelInstall()
                    withContext(serialIo) {}

                    updater.onLockChanged(true)
                    events.emit(InstallStatusEvent.PendingUserAction(555, Intent()))
                    awaitUpdaterState { installer.abandonedSessions.contains(555) }
                    withContext(serialIo) {}

                    assertTrue("No exception may escape cleanup coroutines: $uncaught", uncaught.isEmpty())
                    assertTrue("Scope must remain active after caught cleanup failures", unguardedScope.isActive)
                    assertTrue("Cleanup must still run even after abandon throws", installer.cleanupCalls.get() >= 3)
                    assertTrue(warnings.any { it.contains("IOException") })
                    assertTrue(warnings.any { it.contains("IllegalStateException") })
                    assertTrue(warnings.any { it.contains("SecurityException") })
                    assertTrue("Warnings must not leak filesystem paths", warnings.none { it.contains("/data/user") })
                }
            } finally {
                unguardedScope.cancel()
            }
        }
    }
}
