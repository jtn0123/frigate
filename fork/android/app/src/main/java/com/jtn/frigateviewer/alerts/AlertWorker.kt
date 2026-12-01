package com.jtn.frigateviewer.alerts

import android.content.Context
import androidx.core.content.edit
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.await
import com.jtn.frigateviewer.container
import com.jtn.frigateviewer.data.ServerSettings
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

class AlertWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val notifications = AlertNotifications(applicationContext)
        AlertCheck(applicationContext.container, notifications::permitted, notifications::show).run()
        return Result.success()
    }
}

internal object AlertWork {
    const val PERIODIC = "camera_alerts_periodic"
    const val FOREGROUND = "camera_alerts_foreground"
    private const val MINUTES = 15L
    private val network = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    /** Reconcile on process recreation as well as changes made while a poll is in flight. */
    suspend fun observe(context: Context, settings: Flow<ServerSettings>) {
        val notifications = AlertNotifications(context)
        // Survives a process death between saving the last opt-out and cancelling its jobs.
        val schedule = context.getSharedPreferences(PERIODIC, Context.MODE_PRIVATE)
        settings.map { saved ->
            saved.generation to if (saved.canResume && !saved.appLock) saved.cameraAlerts.keys else emptySet()
        }.distinctUntilChanged().collect { (generation, cameras) ->
            if (cameras.isEmpty() && !schedule.getBoolean("scheduled", false)) return@collect
            notifications.clearExcept(generation, cameras)
            if (cameras.isNotEmpty()) {
                schedule.edit(commit = true) { putBoolean("scheduled", true) }
                val request = PeriodicWorkRequestBuilder<AlertWorker>(MINUTES, TimeUnit.MINUTES).setConstraints(network).build()
                WorkManager.getInstance(context).enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.KEEP, request).await()
            } else {
                WorkManager.getInstance(context).apply {
                    cancelUniqueWork(PERIODIC).await()
                    cancelUniqueWork(FOREGROUND).await()
                }
                schedule.edit { remove("scheduled") }
            }
        }
    }

    fun foreground(context: Context, saved: ServerSettings) {
        if (saved.canResume && !saved.appLock && saved.cameraAlerts.isNotEmpty()) {
            val request = OneTimeWorkRequestBuilder<AlertWorker>().setConstraints(network).build()
            WorkManager.getInstance(context).enqueueUniqueWork(FOREGROUND, ExistingWorkPolicy.KEEP, request)
        }
    }
}
