package com.jtn.frigateviewer.widget

import android.appwidget.AppWidgetManager
import android.content.Context
import android.net.ConnectivityManager
import com.jtn.frigateviewer.container
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.SettingsStore
import java.io.IOException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class WidgetUpdates(private val context: Context) {
    private val choices = WidgetChoices(context)
    private val pictures = WidgetPictures(context)
    private val manager = AppWidgetManager.getInstance(context)

    /** The owner check and publication share one order with deletion, reconfiguration and privacy redaction. */
    private suspend fun <T> current(block: (ServerSettings) -> T): T = settingsLock.withLock {
        val settings = context.container.settingsStore.settings.first()
        synchronized(WidgetChoices.lock) {
            if (choices.owner != settings.widgetOwner) {
                choices.changeOwner(settings.widgetOwner)
                CameraWidget.ids(context).forEach { show(it, settings.localContent()) }
            }
            block(settings)
        }
    }

    suspend fun observePrivacy(store: SettingsStore) {
        store.settings.map { it.widgetOwner }.distinctUntilChanged().collect { current {} }
    }

    private fun ServerSettings.localContent() = when {
        !canResume -> WidgetContent.SignedOut
        appLock -> WidgetContent.Locked
        else -> WidgetContent.Refreshing
    }

    /** Full, clickable local views before scheduling network-constrained work. */
    suspend fun local(ids: IntArray): IntArray = current { settings ->
        val local = settings.localContent()
        val disconnected = context.getSystemService(ConnectivityManager::class.java).activeNetwork == null
        val state = if (local == WidgetContent.Refreshing && disconnected) {
            WidgetContent.Failed(Failure.Offline)
        } else {
            local
        }
        ids.filter { id ->
            show(id, state)
            choices[id] != null && local == WidgetContent.Refreshing
        }.toIntArray()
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
        val session = try {
            if (!batch.settings.appLock) context.container.resumeSession(batch.settings, this) else null
        } catch (_: IllegalArgumentException) {
            current {
                if (choices.epoch == batch.epoch) ids.forEach { show(it, WidgetContent.Failed(Failure.InvalidAddress)) }
            }
            null
        }
        val retry = mutableSetOf<Int>()
        session?.api?.widgetContents(batch.targets.map { it.choice }, batch.settings) { camera, content ->
            current {
                val targets = batch.targets.filter { it.choice.camera == camera && it.revision == choices.revision(it.id) }
                if (choices.epoch == batch.epoch && targets.isNotEmpty()) {
                    publish(camera, content, targets.map { it.id }, retry)
                }
            }
        }
        retry
    }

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
        val settingsLock = Mutex()
    }
}
