package com.jtn.frigateviewer.widget

import android.appwidget.AppWidgetManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.util.Log
import android.widget.RemoteViews
import androidx.core.content.ContextCompat
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.container
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.StorageState
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class WidgetUpdates(private val context: Context) {
    private val choices = WidgetChoices(context)
    private val pictures = WidgetPictures(context)
    private val manager = AppWidgetManager.getInstance(context)

    /** The owner check and publication share one order with deletion, reconfiguration and privacy redaction. */
    private suspend fun <T> current(block: (ServerSettings) -> T): T = settingsLock.withLock {
        val settings = context.container.settingsStore.settings.first()
        synchronized(WidgetChoices.lock) {
            val recovering = choices.awaitingStorage
            if (choices.updateOwner(settings.widgetOwner)) {
                val ids = CameraWidget.ids(context)
                ids.forEach { show(it, settings.localContent()) }
                if (recovering && settings.canResume && !settings.appLock) CameraWidget.requestUpdate(context, ids)
            }
            block(settings)
        }
    }

    suspend fun observePrivacy(settings: Flow<ServerSettings>) {
        val unlock = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (choices.awaitingStorage) CameraWidget.requestUpdate(context)
            }
        }
        val filter = IntentFilter(Intent.ACTION_USER_PRESENT).apply { addAction(Intent.ACTION_USER_UNLOCKED) }
        ContextCompat.registerReceiver(context, unlock, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        try {
            observeOwner(settings)
        } finally {
            context.unregisterReceiver(unlock)
        }
    }

    private suspend fun observeOwner(settings: Flow<ServerSettings>) {
        var wait = PRIVACY_RETRY_MS
        while (true) {
            settings.map { it.widgetOwner }.distinctUntilChanged()
                // Unlocking a Keystore key does not emit new DataStore preferences.
                .takeWhile { current { latest -> latest.storage != StorageState.TEMPORARY } }
                .catch { error ->
                    if (error !is Exception || error is CancellationException) throw error
                    Log.w("FrigateWidget", "Privacy observation interrupted: ${error.javaClass.simpleName}")
                }
                .collect()
            // The settings flow can also complete after recovering from a storage read error.
            delay(wait)
            wait = if (choices.awaitingStorage) (wait * 2).coerceAtMost(MAX_PRIVACY_RETRY_MS) else PRIVACY_RETRY_MS
        }
    }

    private fun ServerSettings.localContent() = when {
        storage == StorageState.TEMPORARY -> WidgetContent.AwaitingStorage
        !canResume -> WidgetContent.SignedOut
        appLock -> WidgetContent.Locked
        else -> WidgetContent.Requested
    }

    /** Full, clickable local views before scheduling network-constrained work. */
    suspend fun local(ids: IntArray, onlyMissing: Boolean = false): IntArray = current { settings ->
        val local = settings.localContent()
        val state = if (local == WidgetContent.Requested && disconnected()) {
            WidgetContent.Failed(Failure.Offline)
        } else {
            local
        }
        ids.filter { id ->
            val choice = choices[id]
            val cached = if (onlyMissing && choice != null && !local.redacted) {
                choices.owner?.let { pictures.read(it, choice.camera) }
            } else {
                null
            }
            if (cached != null && choice != null) {
                resize(id, choice, cached)
                false
            } else {
                show(id, state)
                choice != null && (local == WidgetContent.Requested || local == WidgetContent.AwaitingStorage)
            }
        }.toIntArray()
    }

    private fun disconnected() = context.getSystemService(ConnectivityManager::class.java).activeNetwork == null

    private fun resize(id: Int, choice: WidgetChoice, cached: WidgetPicture) = CameraWidget.guarded(context, manager, id) {
        if (choices.hasPublished(id)) {
            // Keep the last badge, failure and click actions when only the launcher bounds changed.
            manager.partiallyUpdateAppWidget(
                id,
                RemoteViews(context.packageName, R.layout.widget_camera).apply {
                    fitLabel(context, id, choice.label)
                },
            )
        } else {
            manager.updateAppWidget(id, views(context, id, choice, WidgetContent.Ready(cached)))
        }
    }

    private fun show(id: Int, state: WidgetContent) {
        val choice = choices[id]
        CameraWidget.guarded(context, manager, id) {
            val cached = if (choice != null && state !is WidgetContent.Ready && !state.redacted) {
                choices.owner?.let { pictures.read(it, choice.camera) }
            } else {
                null
            }
            manager.updateAppWidget(id, views(context, id, choice, state, cached))
        }
    }

    /** The WorkManager job's HTTP session (and any token-save children) ends with the batch. */
    suspend fun refresh(ids: IntArray): Set<Int> = coroutineScope {
        val batch = current { settings ->
            val targets = ids.asList().mapNotNull { id -> choices[id]?.let { Target(id, it, choices.revision(id)) } }
            Batch(settings, choices.epoch, targets)
        }
        if (batch.settings.storage == StorageState.TEMPORARY) return@coroutineScope batch.targets.map { it.id }.toSet()
        val session = try {
            if (!batch.settings.appLock) context.container.resumeSession(batch.settings, this) else null
        } catch (_: IllegalArgumentException) {
            current {
                if (choices.epoch == batch.epoch) ids.forEach { show(it, WidgetContent.Failed(Failure.InvalidAddress)) }
            }
            null
        }
        val retry = mutableSetOf<Int>()
        if (session != null) {
            val pending = batch.targets.toMutableSet()
            try {
                current { batch.valid(pending).forEach { show(it.id, WidgetContent.Refreshing) } }
                session.api.widgetContents(batch.targets.map { it.choice }, batch.settings) { camera, content ->
                    current {
                        val targets = batch.valid(batch.targets).filter { it.choice.camera == camera }
                        if (targets.isNotEmpty()) {
                            publish(camera, content, targets.map { it.id }, retry)
                            pending.removeAll(targets.toSet())
                        }
                    }
                }
            } finally {
                // WorkManager can stop a running job when the route disappears.
                withContext(NonCancellable) {
                    current {
                        val stopped = if (disconnected()) WidgetContent.Failed(Failure.Offline) else WidgetContent.Interrupted
                        batch.valid(pending).forEach { show(it.id, stopped) }
                    }
                }
            }
        }
        retry
    }

    private fun Batch.valid(targets: Collection<Target>) =
        targets.filter { choices.epoch == epoch && choices.revision(it.id) == it.revision }

    private fun publish(camera: String, content: WidgetContent, ids: List<Int>, retry: MutableSet<Int>) {
        val owner = requireNotNull(choices.owner)
        when {
            content == WidgetContent.SignedOut -> {
                pictures.clear()
                CameraWidget.ids(context).forEach {
                    choices.invalidate(it)
                    show(it, content)
                }
            }
            content is WidgetContent.Failed && content.chooseAnother -> {
                pictures.remove(owner, camera)
                CameraWidget.ids(context).filter { choices[it]?.camera == camera }.forEach {
                    choices.invalidate(it)
                    show(it, content)
                }
            }
            else -> {
                if (content is WidgetContent.Ready && content.toReview == null) {
                    try {
                        pictures.save(owner, camera, content.picture)
                    } catch (_: IOException) {
                        // The launcher can still show this frame if storage is full.
                    }
                    ids.forEach { choices.markUpdated(it, content.picture.fetchedAt) }
                }
                if (content is WidgetContent.Failed && content.transient) retry.addAll(ids)
                ids.forEach { show(it, content) }
            }
        }
    }

    private data class Target(val id: Int, val choice: WidgetChoice, val revision: Long)
    private data class Batch(val settings: ServerSettings, val epoch: Long, val targets: List<Target>)

    private companion object {
        const val MAX_PRIVACY_RETRY_MS = 30_000L
        const val PRIVACY_RETRY_MS = 1_000L
        val settingsLock = Mutex()
    }
}
