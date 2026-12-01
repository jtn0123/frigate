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
import com.jtn.frigateviewer.data.Profile
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.Session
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

internal class WidgetUpdates(private val context: Context, private val frameBudgetMs: Long = UPDATE_TIMEOUT_MS) {
    private val choices = WidgetChoices(context)
    private val access = WidgetAccess(context)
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

    /** Full, clickable local views before scheduling network-constrained work. */
    suspend fun local(ids: IntArray, onlyMissing: Boolean = false): IntArray = current { settings ->
        val saved = settings.localContent()
        val local = if (access.blocked(settings)) WidgetContent.SignedOut else saved
        val state = if (local == WidgetContent.Requested && context.disconnected()) {
            WidgetContent.Failed(Failure.Offline)
        } else {
            local
        }
        ids.filter { id ->
            val choice = choices[id]
            val cached = if (onlyMissing && choice != null && !local.redacted) {
                choices.owner?.let { pictures.visible(it, choice.camera) }
            } else {
                null
            }
            if (cached != null && choice != null) {
                resize(id, choice, cached)
                false
            } else {
                show(id, state)
                choice != null && (saved == WidgetContent.Requested || saved == WidgetContent.AwaitingStorage)
            }
        }.toIntArray()
    }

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
                choices.owner?.let { pictures.visible(it, choice.camera) }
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
            Batch(settings, choices.epoch, targets, access.blocked(settings))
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
        session?.let { batch.run(it) }.orEmpty()
    }

    private inner class Batch(
        val settings: ServerSettings,
        val epoch: Long,
        val targets: List<Target>,
        private val blocked: Boolean,
    ) {
        private val retry = mutableSetOf<Int>()
        private val challenges = mutableMapOf<String, Challenge>()
        private val pending = targets.toMutableSet()

        private fun valid(targets: Collection<Target>) = targets.filter { choices.epoch == epoch && choices.revision(it.id) == it.revision }

        suspend fun run(session: Session): Set<Int> {
            if (blocked && !reopen(session)) return retry
            val fetch = current {
                valid(targets).groupBy { it.choice.camera }.filter { (camera, copies) ->
                    val refusal = pictures.access.refusal(requireNotNull(choices.owner), camera)
                    if (refusal == null) {
                        copies.forEach { show(it.id, WidgetContent.Refreshing) }
                    } else {
                        challenge(camera, refusal)
                        pending.removeAll(copies.toSet())
                    }
                    refusal == null
                }
            }
            try {
                frames(session, fetch)
                if (challenges.isNotEmpty()) verify(session)
            } finally {
                withContext(NonCancellable) {
                    current {
                        val stopped = if (context.disconnected()) WidgetContent.Failed(Failure.Offline) else WidgetContent.Interrupted
                        valid(pending).forEach { show(it.id, stopped) }
                    }
                }
            }
            return retry
        }

        private suspend fun reopen(session: Session): Boolean {
            val token = session.token
            val profile = WidgetSessionCheck.verify(session, token)
            return current { latest ->
                if (profile is Remote.Failed && profile.failure != Failure.SessionExpired) retry.addAll(valid(targets).map { it.id })
                val currentCredential = latest.token == token || latest.token == session.token
                val allow = profile is Remote.Ready && choices.epoch == epoch && currentCredential
                if (allow) access.restore()
                allow
            }
        }

        private suspend fun frames(session: Session, fetch: Map<String, List<Target>>, verified: Profile? = null) {
            val cameras = fetch.values.map { it.first().choice }
            session.api.widgetContents(cameras, settings, frameBudgetMs) { camera, content ->
                current {
                    val copies = valid(fetch.getValue(camera))
                    pending.removeAll(copies.toSet())
                    if (copies.isNotEmpty()) accept(camera, content, copies, verified)
                }
            }
        }

        private fun accept(camera: String, content: WidgetContent, copies: List<Target>, verified: Profile?) {
            val owner = requireNotNull(choices.owner)
            if (content is WidgetContent.Failed && content.refusal) {
                if (verified != null && content.reason == Failure.Forbidden) deny(camera) else challenge(camera, content)
                return
            }
            val frameAccepted = content is WidgetContent.Ready || content is WidgetContent.CameraOffline
            val authorized = frameAccepted || verified?.allowedCameras?.contains(camera) == true
            if (verified != null && authorized) {
                pictures.access.release(owner, camera)
            }
            if (content is WidgetContent.Failed && content.removed) {
                pictures.remove(owner, camera)
                retire(camera, content)
            } else {
                publish(camera, content, copies.map { it.id }, retry)
            }
        }

        private fun challenge(camera: String, refusal: WidgetContent.Failed) {
            pictures.access.hold(requireNotNull(choices.owner), camera, refusal)
            challenges[camera] = Challenge(refusal, retire(camera, refusal))
        }

        private fun deny(camera: String) {
            pictures.remove(requireNotNull(choices.owner), camera)
            retire(camera, WidgetContent.Failed(Failure.Forbidden))
        }

        private fun authorizedRetries(profile: Profile): Map<String, List<Target>> = buildMap {
            for ((camera, challenge) in challenges) {
                val copies = valid(challenge.copies)
                if (copies.isEmpty()) continue
                when {
                    challenge.refusal.reason == Failure.Forbidden -> deny(camera)
                    profile.allowedCameras?.contains(camera) == false -> copies.forEach {
                        show(it.id, WidgetContent.Failed(Failure.Forbidden))
                    }
                    else -> put(camera, copies)
                }
            }
        }

        /** All challenged cameras share one profile check with its own network deadline. */
        private suspend fun verify(session: Session) {
            val token = session.token
            when (val profile = WidgetSessionCheck.verify(session, token)) {
                is Remote.Ready -> {
                    val replay = current { authorizedRetries(profile.value) }
                    frames(session, replay, profile.value)
                }
                is Remote.Failed -> current { latest ->
                    val currentCredential = latest.token == token && session.token == token
                    if (profile.failure == Failure.SessionExpired && choices.epoch == epoch && currentCredential) {
                        access.refuse(latest)
                        pictures.clear()
                        CameraWidget.ids(context).forEach {
                            choices.invalidate(it)
                            show(it, WidgetContent.SignedOut)
                        }
                    } else {
                        challenges.values.forEach { retry.addAll(valid(it.copies).map { copy -> copy.id }) }
                    }
                }
                Remote.Loading -> Unit
            }
        }
    }

    /** Invalidate late frames from every copy, including widgets outside this batch. */
    private fun retire(camera: String, content: WidgetContent.Failed): List<Target> =
        CameraWidget.ids(context).asList().mapNotNull { id ->
            val choice = choices[id]?.takeIf { it.camera == camera } ?: return@mapNotNull null
            choices.invalidate(id)
            show(id, content)
            Target(id, choice, choices.revision(id))
        }

    private fun publish(camera: String, content: WidgetContent, ids: List<Int>, retry: MutableSet<Int>) {
        val owner = requireNotNull(choices.owner)
        val picture = when (content) {
            is WidgetContent.Ready -> content.picture.takeIf { content.toReview == null }
            is WidgetContent.CameraOffline -> content.preview?.takeIf { pictures.read(owner, camera) == null }
            else -> null
        }
        if (picture != null) {
            try {
                pictures.save(owner, camera, picture)
            } catch (_: IOException) {
                // The launcher can still show this frame if storage is full.
            }
            if (!picture.offline) ids.forEach { choices.markUpdated(it, picture.fetchedAt) }
        }
        if (content is WidgetContent.Failed && content.transient) retry.addAll(ids)
        ids.forEach { show(it, content) }
    }

    private data class Target(val id: Int, val choice: WidgetChoice, val revision: Long)
    private data class Challenge(val refusal: WidgetContent.Failed, val copies: List<Target>)

    private companion object {
        const val MAX_PRIVACY_RETRY_MS = 30_000L
        const val PRIVACY_RETRY_MS = 1_000L
        val settingsLock = Mutex()
    }
}

private fun ServerSettings.localContent() = when {
    storage == StorageState.TEMPORARY -> WidgetContent.AwaitingStorage
    !canResume -> WidgetContent.SignedOut
    appLock -> WidgetContent.Locked
    else -> WidgetContent.Requested
}

private fun Context.disconnected() = getSystemService(ConnectivityManager::class.java).activeNetwork == null
