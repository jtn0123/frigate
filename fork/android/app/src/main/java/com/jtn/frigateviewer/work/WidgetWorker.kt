package com.jtn.frigateviewer.work

import android.content.Context
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import androidx.core.content.edit
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.await
import androidx.work.workDataOf
import com.jtn.frigateviewer.widget.WidgetUpdates
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Requests arriving while a job is queued share its persisted set of widget IDs. */
class WidgetWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        running.withLock {
            val name = requireNotNull(inputData.getString(BATCH))
            val prefs = pending(applicationContext)
            val ids = synchronized(lock) {
                if (prefs.getString(BATCH, null) == name) prefs.edit { remove(BATCH) }
                prefs.getStringSet(name, emptySet()).orEmpty().map(String::toInt).toIntArray()
            }
            val retry = WidgetUpdates(applicationContext).refresh(ids)
            if (retry.isNotEmpty() && runAttemptCount < MAX_RETRIES) {
                prefs.edit { putStringSet(name, retry.map(Int::toString).toSet()) }
                Result.retry()
            } else {
                prefs.edit { remove(name) }
                Result.success()
            }
        }
    }

    internal companion object {
        const val BATCH = "widget-batch"
        private const val MAX_RETRIES = 2
        private val running = Mutex()
        private val lock = Any()

        private fun pending(context: Context) = context.getSharedPreferences("widget-work", Context.MODE_PRIVATE)

        suspend fun enqueue(context: Context, ids: IntArray): String {
            val prefs = pending(context)
            val name = synchronized(lock) {
                val queued = prefs.getString(BATCH, null) ?: "widgets-${UUID.randomUUID()}"
                val requested = prefs.getStringSet(queued, emptySet()).orEmpty() + ids.map(Int::toString)
                prefs.edit(commit = true) {
                    putString(BATCH, queued)
                    putStringSet(queued, requested)
                }
                queued
            }
            val work = OneTimeWorkRequestBuilder<WidgetWorker>()
                .setConstraints(
                    Constraints.Builder().setRequiredNetworkRequest(
                        NetworkRequest.Builder().removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(),
                        NetworkType.CONNECTED,
                    ).build(),
                )
                .setInputData(workDataOf(BATCH to name))
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(name, ExistingWorkPolicy.KEEP, work).await()
            return name
        }
    }
}
