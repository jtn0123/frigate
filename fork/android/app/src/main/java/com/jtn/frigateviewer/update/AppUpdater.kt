package com.jtn.frigateviewer.update

import android.content.Context
import android.os.Build
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.jtn.frigateviewer.BuildConfig
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.SettingsStore
import com.jtn.frigateviewer.ui.UiText
import com.jtn.frigateviewer.ui.uiText
import java.io.File
import java.io.IOException
import java.util.logging.Logger
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Coordinates daily quiet update checks, manual checks, APK download,
 * cryptographic/package/signing verification, and PackageInstaller handoff.
 *
 * All actions are disabled outside the release build type (via [enabled]),
 * and all download/install actions and results are blocked or dropped while
 * the app is locked.
 */
class AppUpdater internal constructor(
    private val scope: CoroutineScope,
    private val preferences: UpdatePreferences?,
    private val client: UpdateClient,
    verifier: ApkVerifier,
    installer: ApkInstaller,
    val enabled: Boolean = BuildConfig.UPDATES_ENABLED,
    val currentVersionCode: Int = BuildConfig.VERSION_CODE,
    val currentVersionName: String = BuildConfig.VERSION_NAME,
    expectedPackageName: String = DEFAULT_PACKAGE_NAME,
    private val deviceSdk: Int = Build.VERSION.SDK_INT,
    private val clock: () -> Long = System::currentTimeMillis,
    io: CoroutineDispatcher = Dispatchers.IO,
    main: CoroutineContext = EmptyCoroutineContext,
    installEvents: Flow<InstallStatusEvent> = UpdateInstallBus.events,
    logWarning: (String) -> Unit = Logger.getLogger(LOG_TAG)::warning,
) {
    var available by mutableStateOf<AvailableUpdate?>(null)
        private set

    var checking by mutableStateOf(false)
        private set

    var checkError by mutableStateOf<UiText?>(null)
        private set

    @Volatile
    private var locked = false
    private var lastCheckMs: Long = 0L
    private var retryIntervalMs: Long = CHECK_INTERVAL_MS
    private var loadedFromStore = preferences == null
    private var checkJob: Job? = null
    private var checkSequence = 0L

    internal val installs = UpdateInstallRunner(
        scope = scope,
        client = client,
        verifier = verifier,
        installer = installer,
        expectedPackageName = expectedPackageName,
        currentVersionCode = currentVersionCode.toLong(),
        isLocked = { locked },
        io = io,
        main = main,
        logWarning = logWarning,
    )

    val installState: UpdateInstallState
        get() = installs.state

    val hasUpdate: Boolean
        get() = enabled && available != null

    init {
        if (enabled) {
            scope.launch(io) {
                runUpdateCleanupSafely("Clean old update downloads", logWarning) {
                    installer.cleanupOldDownloads()
                }
            }
            if (preferences != null) {
                scope.launch { preferences.record.collect(::applyStoredRecord) }
            }
            scope.launch { installEvents.collect(installs::handleEvent) }
        }
    }

    private suspend fun applyStoredRecord(record: UpdateRecord) {
        lastCheckMs = record.lastCheckMs
        retryIntervalMs = record.retryIntervalMs
        loadedFromStore = true
        val stored = record.available
        val valid = stored != null && stored.versionCode > currentVersionCode && stored.minSdk <= deviceSdk
        available = if (valid) stored else null
        if (stored != null && !valid) preferences?.clearAvailable()
    }

    /** Updates lock state; locking cancels in-flight actions and drops pending results. */
    fun onLockChanged(isLocked: Boolean) {
        val wasLocked = locked
        locked = isLocked
        if (!isLocked || wasLocked) return
        checkJob?.cancel()
        checking = false
        installs.abortIfActive(markLockedError = true)
    }

    /**
     * Runs a quiet update check once the current retry interval has elapsed
     * (24 hours after success or rate limiting, 1 hour after transient failures).
     */
    fun checkIfDue(): Job? {
        if (!enabled || locked || checkJob?.isActive == true) return null
        val seq = ++checkSequence
        return scope.launch {
            if (!loadedFromStore && preferences != null) {
                applyStoredRecord(preferences.record.first())
            }
            val elapsed = clock() - lastCheckMs
            val due = lastCheckMs == 0L || elapsed !in 0L until retryIntervalMs
            if (due) performCheck(manual = false, sequence = seq)
        }.also { checkJob = it }
    }

    /** Runs a manual update check immediately, ignoring the 24-hour throttle. */
    fun checkNow(): Job? {
        if (!enabled || locked) return null
        checkJob?.cancel()
        val seq = ++checkSequence
        return scope.launch {
            performCheck(manual = true, sequence = seq)
        }.also { checkJob = it }
    }

    private suspend fun performCheck(manual: Boolean, sequence: Long) {
        checking = true
        if (manual) checkError = null
        try {
            val result = client.checkForUpdate(currentVersionCode, deviceSdk)
            if (!locked && sequence == checkSequence) {
                applyCheckResult(result, manual)
            }
        } finally {
            if (sequence == checkSequence) checking = false
        }
    }

    private suspend fun applyCheckResult(result: UpdateCheckResult, manual: Boolean) {
        when (result) {
            is UpdateCheckResult.Available -> {
                val now = clock()
                lastCheckMs = now
                retryIntervalMs = CHECK_INTERVAL_MS
                available = result.update
                checkError = null
                preferences?.saveCheck(now, result.update)
            }
            UpdateCheckResult.UpToDate -> {
                val now = clock()
                lastCheckMs = now
                retryIntervalMs = CHECK_INTERVAL_MS
                available = null
                checkError = null
                preferences?.saveCheck(now, null)
            }
            is UpdateCheckResult.Failed -> {
                if (manual) {
                    checkError = result.reason.toUiText()
                } else {
                    // Keep 24 h backoff when rate limited, but retry transient failures after 1 h.
                    val now = clock()
                    val interval = if (result.reason == UpdateFailure.RATE_LIMITED) {
                        CHECK_INTERVAL_MS
                    } else {
                        FAILURE_RETRY_INTERVAL_MS
                    }
                    lastCheckMs = now
                    retryIntervalMs = interval
                    preferences?.saveAttemptTime(now, interval)
                }
            }
        }
    }

    /** Starts downloading, verifying, and installing the available update when unlocked. */
    fun startInstall(): Job? = if (enabled) installs.start(available) else null

    fun cancelInstall() = installs.abort(markLockedError = false)

    fun dismissInstallState() = installs.dismiss()

    fun onPermissionSettingsReturned() = installs.onPermissionReturned(available)

    companion object {
        const val CHECK_INTERVAL_MS = 24L * 60L * 60L * 1000L
        const val FAILURE_RETRY_INTERVAL_MS = 60L * 60L * 1000L
        private const val DEFAULT_PACKAGE_NAME = "com.jtn.frigateviewer"
        private const val LOG_TAG = "FrigateUpdate"

        /** Creates the production updater wired to Android's PackageManager, PackageInstaller, and SettingsStore. */
        fun create(
            context: Context,
            scope: CoroutineScope,
            store: SettingsStore,
            enabled: Boolean = BuildConfig.UPDATES_ENABLED,
        ): AppUpdater {
            val appContext = context.applicationContext
            return AppUpdater(
                scope = scope,
                preferences = store.updates,
                client = UpdateClient(
                    repo = BuildConfig.UPDATE_GITHUB_REPO,
                    apiBaseUrl = BuildConfig.UPDATE_API_BASE_URL,
                ),
                verifier = ApkVerifier(AndroidApkInspector(appContext)),
                installer = AndroidApkInstaller(appContext),
                enabled = enabled,
                currentVersionCode = BuildConfig.VERSION_CODE,
                currentVersionName = BuildConfig.VERSION_NAME,
                expectedPackageName = appContext.packageName,
                main = Dispatchers.Main.immediate,
                logWarning = { Log.w(LOG_TAG, it) },
            )
        }
    }
}

/** Manages APK download, verification, PackageInstaller session lifecycle, and lock cancellation. */
internal class UpdateInstallRunner(
    private val scope: CoroutineScope,
    private val client: UpdateClient,
    private val verifier: ApkVerifier,
    private val installer: ApkInstaller,
    private val expectedPackageName: String,
    private val currentVersionCode: Long,
    private val isLocked: () -> Boolean,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val main: CoroutineContext = EmptyCoroutineContext,
    private val logWarning: (String) -> Unit = Logger.getLogger("FrigateUpdate")::warning,
) {
    var state by mutableStateOf<UpdateInstallState>(UpdateInstallState.Idle)
        private set

    @Volatile
    private var downloadJob: Job? = null

    @Volatile
    private var activeSessionId: Int? = null

    @Volatile
    private var activeApkFile: File? = null

    fun start(update: AvailableUpdate?): Job? {
        if (isLocked()) {
            state = UpdateInstallState.Error(uiText(R.string.update_locked_blocked))
            return null
        }
        val target = update ?: return null
        return when {
            downloadJob?.isActive == true -> downloadJob
            !installer.canRequestPackageInstalls() -> {
                state = UpdateInstallState.PermissionRequired
                null
            }
            else -> {
                val job = scope.launch(main, start = CoroutineStart.LAZY) { runPipeline(target) }
                downloadJob = job
                job.start()
                job
            }
        }
    }

    private suspend fun runPipeline(update: AvailableUpdate) {
        val job = currentCoroutineContext().job
        var apkFile: File? = null
        var installingPhase = false
        try {
            apkFile = withContext(io) {
                installer.updatesDir.mkdirs()
                val file = File.createTempFile("update-${update.versionCode}-", ".apk", installer.updatesDir)
                activeApkFile = file
                runUpdateCleanupSafely("Clean old update downloads", logWarning) {
                    installer.cleanupOldDownloads(keep = file)
                }
                file
            }
            state = UpdateInstallState.Downloading(0L, update.apkSize)
            client.downloadApk(update, apkFile) { downloaded, total ->
                reportDownloadProgress(job, downloaded, total)
            }
            verifyAndCommit(update, apkFile) { installingPhase = true }
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable + io) { apkFile?.delete() }
            if (isLocked()) state = UpdateInstallState.Error(uiText(R.string.update_locked_blocked))
            throw cancelled
        } catch (_: IOException) {
            withContext(NonCancellable + io) { apkFile?.delete() }
            if (!isLocked()) {
                val resId = if (installingPhase) R.string.update_error_install else R.string.update_error_download
                state = UpdateInstallState.Error(uiText(resId))
            }
        } catch (_: SecurityException) {
            withContext(NonCancellable + io) { apkFile?.delete() }
            if (!isLocked()) state = UpdateInstallState.Error(uiText(R.string.update_error_install))
        } catch (_: IllegalStateException) {
            withContext(NonCancellable + io) { apkFile?.delete() }
            if (!isLocked()) state = UpdateInstallState.Error(uiText(R.string.update_error_install))
        } finally {
            if (activeApkFile == apkFile) activeApkFile = null
            if (downloadJob === job) downloadJob = null
        }
    }

    internal fun reportDownloadProgress(job: Job, downloadedBytes: Long, totalBytes: Long) {
        if (!isCurrentActiveDownload(job)) return
        scope.launch(main) {
            if (isCurrentActiveDownload(job) && state is UpdateInstallState.Downloading) {
                state = UpdateInstallState.Downloading(downloadedBytes, totalBytes)
            }
        }
    }

    private val isCurrentActiveDownload: (Job) -> Boolean = { job ->
        downloadJob === job && job.isActive && !isLocked()
    }

    private suspend fun verifyAndCommit(
        update: AvailableUpdate,
        apkFile: File,
        onInstalling: () -> Unit,
    ) {
        if (isLocked()) {
            withContext(NonCancellable + io) { apkFile.delete() }
            state = UpdateInstallState.Error(uiText(R.string.update_locked_blocked))
            return
        }
        state = UpdateInstallState.Verifying
        val verification = withContext(io) {
            verifier.verify(apkFile, update.sha256, expectedPackageName, currentVersionCode)
        }
        if (verification is ApkVerificationResult.Rejected || isLocked()) {
            withContext(NonCancellable + io) { apkFile.delete() }
            state = UpdateInstallState.Error(rejectionOrLockText(isLocked(), verification))
            return
        }
        onInstalling()
        state = UpdateInstallState.Installing
        // Keep pre-commit lock check, session id registration, commit, cleanup, and abandonment atomic.
        val parentJob = currentCoroutineContext().job
        val committed = withContext(NonCancellable + io) {
            if (isInstallAborted(parentJob, isLocked)) {
                apkFile.delete()
                return@withContext false
            }
            var recordedId: Int? = null
            var succeeded = false
            try {
                val id = installer.install(apkFile, update.sha256) { createdId ->
                    if (isInstallAborted(parentJob, isLocked)) {
                        throw CancellationException("Install aborted before commit")
                    }
                    recordedId = createdId
                    activeSessionId = createdId
                }
                apkFile.delete()
                if (isInstallAborted(parentJob, isLocked)) {
                    runUpdateCleanupSafely("Abandon install session", logWarning) {
                        installer.abandonSession(id)
                    }
                    false
                } else {
                    succeeded = true
                    true
                }
            } finally {
                if (!succeeded && recordedId != null && activeSessionId == recordedId) {
                    activeSessionId = null
                }
            }
        }
        if (!committed && isLocked()) {
            state = UpdateInstallState.Error(uiText(R.string.update_locked_blocked))
        }
    }

    fun abortIfActive(markLockedError: Boolean) {
        if (active) abort(markLockedError)
    }

    fun dismiss() {
        if (!active) state = UpdateInstallState.Idle
    }

    fun confirmationLaunched(sessionId: Int) {
        val current = state
        if (current is UpdateInstallState.PendingConfirmation && current.sessionId == sessionId) {
            state = UpdateInstallState.Installing
        }
    }

    fun onConfirmationLaunchFailed() {
        abort(markLockedError = false)
        state = UpdateInstallState.Error(uiText(R.string.update_error_install))
    }

    fun onPermissionReturned(available: AvailableUpdate?) {
        if (isLocked()) {
            abort(markLockedError = true)
        } else if (installer.canRequestPackageInstalls()) {
            start(available)
        }
    }

    fun handleEvent(event: InstallStatusEvent) {
        val eventSessionId = event.sessionId()
        if (isLocked()) {
            abort(markLockedError = true)
            if (eventSessionId >= 0) {
                scope.launch(io) {
                    runUpdateCleanupSafely("Abandon install session", logWarning) {
                        installer.abandonSession(eventSessionId)
                    }
                }
            }
            return
        }
        val expected = activeSessionId
        if (expected == null || eventSessionId != expected) return
        when (event) {
            is InstallStatusEvent.PendingUserAction -> {
                state = UpdateInstallState.PendingConfirmation(eventSessionId, event.confirmIntent)
            }
            is InstallStatusEvent.Success -> {
                activeSessionId = null
                scope.launch(io) {
                    runUpdateCleanupSafely("Clean old update downloads", logWarning) {
                        installer.cleanupOldDownloads(keep = activeApkFile)
                    }
                }
                state = UpdateInstallState.Installed
            }
            is InstallStatusEvent.Aborted -> {
                activeSessionId = null
                scope.launch(io) {
                    runUpdateCleanupSafely("Clean old update downloads", logWarning) {
                        installer.cleanupOldDownloads(keep = activeApkFile)
                    }
                }
                state = UpdateInstallState.Idle
            }
            is InstallStatusEvent.Failed -> {
                activeSessionId = null
                scope.launch(io) {
                    runUpdateCleanupSafely("Clean old update downloads", logWarning) {
                        installer.cleanupOldDownloads(keep = activeApkFile)
                    }
                }
                state = UpdateInstallState.Error(event.message)
            }
        }
    }

    private val active: Boolean
        get() = downloadJob?.isActive == true ||
            activeSessionId != null ||
            state is UpdateInstallState.Downloading ||
            state is UpdateInstallState.Verifying ||
            state is UpdateInstallState.Installing ||
            state is UpdateInstallState.PendingConfirmation ||
            state is UpdateInstallState.PermissionRequired

    fun abort(markLockedError: Boolean) {
        downloadJob?.cancel()
        downloadJob = null
        val sessionId = activeSessionId
        activeSessionId = null
        scope.launch(io) {
            if (sessionId != null) {
                runUpdateCleanupSafely("Abandon install session", logWarning) {
                    installer.abandonSession(sessionId)
                }
            }
            runUpdateCleanupSafely("Clean old update downloads", logWarning) {
                installer.cleanupOldDownloads(keep = activeApkFile)
            }
        }
        state = if (markLockedError) UpdateInstallState.Error(uiText(R.string.update_locked_blocked)) else UpdateInstallState.Idle
    }
}

private fun isInstallAborted(parentJob: Job, isLocked: () -> Boolean): Boolean =
    !parentJob.isActive || isLocked()

private fun rejectionOrLockText(locked: Boolean, verification: ApkVerificationResult): UiText =
    if (locked) {
        uiText(R.string.update_locked_blocked)
    } else {
        (verification as ApkVerificationResult.Rejected).reason.toUiText()
    }

private fun InstallStatusEvent.sessionId(): Int = when (this) {
    is InstallStatusEvent.PendingUserAction -> sessionId
    is InstallStatusEvent.Success -> sessionId
    is InstallStatusEvent.Aborted -> sessionId
    is InstallStatusEvent.Failed -> sessionId
}

private inline fun runUpdateCleanupSafely(
    operation: String,
    logWarning: (String) -> Unit,
    block: () -> Unit,
) {
    try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: IOException) {
        logWarning("$operation failed: ${error.javaClass.simpleName}")
    } catch (error: SecurityException) {
        logWarning("$operation failed: ${error.javaClass.simpleName}")
    } catch (error: IllegalStateException) {
        logWarning("$operation failed: ${error.javaClass.simpleName}")
    } catch (error: IllegalArgumentException) {
        logWarning("$operation failed: ${error.javaClass.simpleName}")
    } catch (error: UnsupportedOperationException) {
        logWarning("$operation failed: ${error.javaClass.simpleName}")
    }
}
