package com.jtn.frigateviewer.work

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.await
import androidx.work.workDataOf
import com.jtn.frigateviewer.container
import com.jtn.frigateviewer.data.ClipRequest
import com.jtn.frigateviewer.data.ExportException
import com.jtn.frigateviewer.data.ExportExpired
import com.jtn.frigateviewer.data.ExportIssue
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.MediaFiles
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.UntrustedNetwork
import com.jtn.frigateviewer.data.cleartextAccess
import com.jtn.frigateviewer.data.failureOf
import com.jtn.frigateviewer.data.recoverExport
import com.jtn.frigateviewer.data.saveClip
import com.jtn.frigateviewer.ui.ClipJobs
import com.jtn.frigateviewer.ui.ClipState
import java.io.EOFException
import java.io.IOException
import java.net.ProtocolException
import java.net.SocketException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.transformWhile

/**
 * Saves one clip in the background, so it finishes after the app is left: as
 * a foreground service (data sync) with a progress notification where Android
 * allows one, then a notification saying it was saved, or why not. It signs in
 * from the saved settings, as the widget does.
 */
class ClipWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val notifications = ClipNotifications(context)

    /** Export IDs this work started, so work stopped and started again waits for the same export. */
    private val exports: SharedPreferences = context.getSharedPreferences(EXPORTS, Context.MODE_PRIVATE)

    private val exportKey get() = id.toString()
    private val replacementKey get() = "$id.replaced"
    private val postingKey get() = "$id.posting"

    /** The export this work waits for, told to the screens following it so Saved Clips can list it. */
    private var waitingFor: String? = null

    override suspend fun doWork(): Result {
        val request = clipRequestOf(inputData) ?: return Result.failure()
        return saveRequest(request)
    }

    private suspend fun saveRequest(request: ClipRequest): Result {
        val container = applicationContext.container
        val outcome = container.remoteAccess?.holds?.hold().use {
            val saved = container.settingsStore.settings.first()
            try {
                saved.cleartextAccess(container.settingsStore.routes)?.path()
            } catch (_: UntrustedNetwork) {
                return if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.failure(Failure.Offline.toData())
            }
            promote(request, downloading = request.existingExportId != null)
            val media = container.mediaFiles ?: return Result.failure()
            coroutineScope {
                val session = container.resumeSession(saved, this)
                if (session == null) Remote.Failed(Failure.SessionExpired) else saveOutcome(session.api, media, request)
            }
        }
        return resultFor(request, outcome)
    }

    private fun resultFor(request: ClipRequest, outcome: Remote<String>): Result {
        if (outcome is Remote.Failed && outcome.failure.retryable && runAttemptCount < MAX_RETRIES) return Result.retry()
        exports.edit {
            remove(exportKey)
            remove(replacementKey)
            remove(postingKey)
        }
        return finished(request, outcome)
    }

    private suspend fun saveOutcome(api: FrigateApi, media: MediaFiles, request: ClipRequest): Remote<String> = try {
        Remote.Ready(resumeSave(api, media, request))
    } catch (e: IOException) {
        currentCoroutineContext().ensureActive()
        val failure = failureOf(e)
        val disconnected = generateSequence<Throwable>(e) { it.cause }.any {
            it is SocketException || it is EOFException || it is ProtocolException
        }
        Remote.Failed(if (failure is Failure.Other && disconnected) Failure.Offline else failure)
    } catch (e: IllegalArgumentException) {
        Remote.Failed(failureOf(e))
    }

    private suspend fun resumeSave(api: FrigateApi, media: MediaFiles, request: ClipRequest): String {
        val checkpoint = exports.getString(exportKey, null)
        // Only a request that may have reached the server can have started an export
        // whose reply was lost. Any other earlier attempt is safe to start afresh.
        val export = if (checkpoint == null && exports.getBoolean(postingKey, false)) {
            // save() makes it the checkpoint before anything else.
            api.recoverExport(request) ?: throw ExportException(ExportIssue.UNCONFIRMED)
        } else {
            checkpoint
        }
        return try {
            save(api, media, request, export)
        } catch (e: ExportExpired) {
            if (checkpoint == null || exports.getBoolean(replacementKey, false)) throw e
            exports.edit(commit = true) {
                remove(exportKey)
                putBoolean(replacementKey, true)
            }
            promote(request, downloading = false)
            save(api, media, request, null)
        }
    }

    // WorkManager clears progress between attempts, so keep the ID in a durable per-work checkpoint.
    // The screens following the work are told it too, so Saved Clips can list the export.
    private suspend fun rememberExport(export: String) {
        exports.edit(commit = true) {
            putString(exportKey, export)
            remove(postingKey)
        }
        waitingFor = export
        setProgress(workDataOf(KEY_EXPORT to export))
    }

    private fun posting(sent: Boolean) = exports.edit(commit = true) { if (sent) putBoolean(postingKey, true) else remove(postingKey) }

    private suspend fun save(api: FrigateApi, media: MediaFiles, request: ClipRequest, started: String?): String {
        started?.let { rememberExport(it) }
        return api.saveClip(
            media,
            request,
            exportId = started,
            onPosting = { posting(sent = true) },
            onNotSent = { posting(sent = false) },
            onStarted = { rememberExport(it) },
        ) {
            setProgress(workDataOf(KEY_STAGE to STAGE_DOWNLOADING, KEY_EXPORT to waitingFor))
            if (request.existingExportId == null) promote(request, downloading = true)
        }
    }

    /** Says how it went, and gives the clip's URI, or the failure, to the screens. */
    private fun finished(request: ClipRequest, outcome: Remote<String>): Result = when (outcome) {
        is Remote.Ready -> {
            notifications.saved(request, outcome.value)
            Result.success(workDataOf(KEY_URI to outcome.value, KEY_EXPORT to waitingFor))
        }
        is Remote.Failed -> {
            notifications.failed(request, outcome.failure)
            Result.failure(outcome.failure.toData())
        }
        Remote.Loading -> Result.failure()
    }

    /**
     * Runs on as a foreground service with the progress notification. Android
     * refuses one started from the background; the work then goes on as it is.
     */
    private suspend fun promote(request: ClipRequest, downloading: Boolean) {
        try {
            setForeground(notifications.progress(request, downloading))
        } catch (_: IllegalStateException) {
            // Not allowed from the background, as on Android 12 and later: saving goes on without it.
        }
    }

    /** Asked for before Android 12, where expedited work runs as a foreground service. */
    override suspend fun getForegroundInfo(): ForegroundInfo {
        val request = clipRequestOf(inputData) ?: ClipRequest("", "", 0, 0, "")
        return notifications.progress(request, downloading = request.existingExportId != null)
    }

    internal companion object {
        const val TAG = "clip"
        const val KEY_URI = "uri"
        const val KEY_STAGE = "stage"
        const val KEY_EXPORT = "export"
        const val MAX_RETRIES = 5
        const val STAGE_DOWNLOADING = "downloading"
        const val EXPORTS = "clip_exports"
    }
}

/**
 * Saves clips with [ClipWorker]: one job per review item, kept if it is
 * already underway, and followed through WorkManager. The job, not the
 * collecting screen, owns the save, so it goes on after the app is left.
 */
class WorkClipJobs(private val context: Context) : ClipJobs {
    private val manager by lazy { WorkManager.getInstance(context) }

    override fun save(api: FrigateApi, request: ClipRequest, onExport: (String) -> Unit): Flow<ClipState?> = flow {
        val name = uniqueName(request.itemId)
        val work = OneTimeWorkRequestBuilder<ClipWorker>()
            .setInputData(request.toData())
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .addTag(ClipWorker.TAG)
            .build()
        manager.enqueueUniqueWork(name, ExistingWorkPolicy.KEEP, work).await()
        val followed = manager.getWorkInfosForUniqueWorkFlow(name).mapNotNull { it.lastOrNull() }.transformWhile { info ->
            (info.progress.getString(ClipWorker.KEY_EXPORT) ?: info.outputData.getString(ClipWorker.KEY_EXPORT))?.let(onExport)
            emit(clipStateOf(info, request.existingExportId != null))
            !info.state.isFinished
        }
        // WorkManager reports each change to the work; the screens need only those of its state.
        emitAll(followed.distinctUntilChanged())
    }

    override fun cancelAll() {
        manager.cancelAllWorkByTag(ClipWorker.TAG)
    }

    private companion object {
        fun uniqueName(itemId: String) = "clip-$itemId"

        /** How work [info] is going; null once it was cancelled. */
        fun clipStateOf(info: WorkInfo, existing: Boolean): ClipState? = when (info.state) {
            WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED -> if (existing) ClipState.Downloading else ClipState.Preparing
            WorkInfo.State.RUNNING -> {
                val downloading = info.progress.getString(ClipWorker.KEY_STAGE) == ClipWorker.STAGE_DOWNLOADING
                if (downloading || existing) ClipState.Downloading else ClipState.Preparing
            }
            WorkInfo.State.SUCCEEDED -> ClipState.Saved(info.outputData.getString(ClipWorker.KEY_URI).orEmpty())
            WorkInfo.State.FAILED -> ClipState.Failed(failureOf(info.outputData))
            WorkInfo.State.CANCELLED -> null
        }
    }
}

private val Failure.retryable get() = when (this) {
    Failure.Offline, Failure.Timeout, Failure.ServerNotFound -> true
    is Failure.Http -> code in 500..599 || code == 408 || code == 429
    else -> false
}

private const val KEY_ITEM = "item"
private const val KEY_CAMERA = "camera"
private const val KEY_START = "start"
private const val KEY_END = "end"
private const val KEY_NAME = "name"

internal fun ClipRequest.toData(): Data =
    workDataOf(
        KEY_ITEM to itemId,
        KEY_CAMERA to camera,
        KEY_START to start,
        KEY_END to end,
        KEY_NAME to name,
        "existingExportId" to existingExportId,
        "cameraLabel" to cameraLabel,
    )

internal fun clipRequestOf(data: Data): ClipRequest? {
    val item = data.getString(KEY_ITEM) ?: return null
    val camera = data.getString(KEY_CAMERA) ?: return null
    return ClipRequest(
        item,
        camera,
        data.getLong(KEY_START, 0),
        data.getLong(KEY_END, 0),
        data.getString(KEY_NAME).orEmpty(),
        data.getString("existingExportId"),
        data.getString("cameraLabel") ?: camera,
    )
}

private const val KEY_FAILURE = "failure"
private const val KEY_CODE = "code"
private const val KEY_PATH = "path"
private const val KEY_DETAIL = "detail"

/** The failures that carry nothing, by name. */
private val plainFailures: Map<String, Failure> = listOf(
    Failure.SessionExpired,
    Failure.ServerNotFound,
    Failure.Offline,
    Failure.Timeout,
    Failure.Forbidden,
    Failure.BadResponse,
    Failure.InvalidAddress,
    Failure.CertificateChanged,
    Failure.CertificateUntrusted,
    Failure.CertificateRejected,
).associateBy { it.toString() }

/** [Failure] as work output, for the screen following the work to say what happened. */
internal fun Failure.toData(): Data = when (this) {
    is Failure.Http -> workDataOf(KEY_FAILURE to "Http", KEY_CODE to code, KEY_PATH to path, KEY_DETAIL to reason)
    is Failure.Export -> workDataOf(KEY_FAILURE to issue.name, KEY_DETAIL to reason)
    is Failure.Other -> workDataOf(KEY_FAILURE to "Other", KEY_DETAIL to detail)
    else -> workDataOf(KEY_FAILURE to toString())
}

internal fun failureOf(data: Data): Failure = when (val kind = data.getString(KEY_FAILURE)) {
    "Http" -> Failure.Http(data.getInt(KEY_CODE, 0), data.getString(KEY_PATH), data.getString(KEY_DETAIL))
    "Other" -> Failure.Other(data.getString(KEY_DETAIL).orEmpty())
    else -> plainFailures[kind] ?: ExportIssue.entries.find { it.name == kind }?.let { Failure.Export(it, data.getString(KEY_DETAIL)) }
        ?: Failure.Other("")
}
