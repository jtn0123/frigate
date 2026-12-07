package com.jtn.frigateviewer.alerts

import android.content.Context
import android.util.Log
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
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class AlertWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val notifications = AlertNotifications(applicationContext)
        val container = applicationContext.container
        AlertWork.refreshPermission()
        AlertCheck(container, notifications::permitted, notifications::show, notifications::expired).run()
        return Result.success()
    }
}

internal object AlertWork {
    const val PERIODIC = "camera_alerts_periodic"
    const val FOREGROUND = "camera_alerts_foreground"
    private const val MINUTES = 15L
    private val network = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    private val permissionChecks = MutableStateFlow(0L)

    fun refreshPermission() = permissionChecks.update { it + 1 }

    fun start(scope: CoroutineScope, context: Context, settings: Flow<ServerSettings>) = scope.launch(
        Dispatchers.IO + CoroutineExceptionHandler { _, error ->
            Log.w("FrigateAlerts", "Alert scheduler failed: ${error.javaClass.simpleName}")
        },
    ) { observe(context, settings, permissionChecks) }

    /** Reconcile on process recreation as well as changes made while a poll is in flight. */
    suspend fun observe(context: Context, settings: Flow<ServerSettings>, checks: Flow<Long>) {
        val notifications = AlertNotifications(context)
        // Survives a process death between saving the last opt-out and cancelling its jobs.
        val schedule = context.getSharedPreferences(PERIODIC, Context.MODE_PRIVATE)
        combine(settings, checks) { saved, _ ->
            Triple(saved.generation, activeCameras(saved, notifications), saved.alertLoginRequired)
        }.distinctUntilChanged().collect { (generation, cameras, loginRequired) ->
            if (cameras.isEmpty() && !schedule.getBoolean("scheduled", false)) return@collect
            notifications.clearExcept(generation, cameras, loginRequired)
            if (cameras.isNotEmpty()) {
                notifications.ensureChannel()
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

    private fun activeCameras(saved: ServerSettings, notifications: AlertNotifications): Set<String> {
        val selected = saved.cameraAlerts.keys
        if (selected.isEmpty() || !saved.canResume || saved.appLock) return emptySet()
        return if (notifications.permitted) selected else emptySet()
    }

    fun foreground(context: Context, saved: ServerSettings) {
        if (activeCameras(saved, AlertNotifications(context)).isNotEmpty()) {
            val request = OneTimeWorkRequestBuilder<AlertWorker>().setConstraints(network).build()
            WorkManager.getInstance(context).enqueueUniqueWork(FOREGROUND, ExistingWorkPolicy.KEEP, request)
        }
    }
}
