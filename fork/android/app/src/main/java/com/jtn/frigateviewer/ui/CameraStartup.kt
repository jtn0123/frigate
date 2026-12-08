package com.jtn.frigateviewer.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.jtn.frigateviewer.data.Camera
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.Profile
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.ServerConfig
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.StartupCache
import com.jtn.frigateviewer.data.StartupGrid
import com.jtn.frigateviewer.data.map
import com.jtn.frigateviewer.data.pictureOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal class CameraStartup(private val cache: StartupCache, initial: Snapshots, private val retry: () -> Unit) {
    var snapshots by mutableStateOf(initial)
        private set
    var confirmed by mutableStateOf<List<Camera>?>(null)
        private set
    val status = RefreshStatus()
    var reading by mutableStateOf(false)
        private set
    var cameras by mutableStateOf<Remote<List<Camera>>>(Remote.Loading)
        private set
    private var scope: CoroutineScope? = null
    private var retryJob: Job? = null
    private var retryDelay = FIRST_RETRY_MS
    private var startedNetworkGeneration: Int? = null
    internal var onEnd: () -> Unit = {}

    fun begin(settings: ServerSettings, cached: StartupGrid?, scope: CoroutineScope) {
        if (this.scope != null) end()
        this.scope = scope
        attachPictures(settings, scope)
        cameras = if (cached == null) {
            Remote.Loading
        } else {
            status.restore(cached.updatedAt)
            snapshots.preload(cached.cameras.filter { it.enabled }.map { it.name }, scope)
            Remote.Ready(cached.cameras)
        }
    }

    fun attachPictures(settings: ServerSettings, scope: CoroutineScope) = snapshots.attach(cache.frames.pictures(settings), scope)

    fun end() {
        confirmed = null
        snapshots.reset()
        snapshots = Snapshots()
        cancelRetry()
        scope = null
        reading = false
        startedNetworkGeneration = null
        status.reset()
        cameras = Remote.Loading
        retryDelay = FIRST_RETRY_MS
        onEnd()
    }

    fun readStarted(silent: Boolean) {
        cancelRetry()
        reading = true
        startedNetworkGeneration = status.networkGeneration()
        if (!silent) status.begin()
        if (cameras !is Remote.Ready) cameras = Remote.Loading
    }

    fun cancelRetry() = retryJob?.cancel()

    /** Either successful reply can remove access. Both must succeed before a new camera appears. */
    private fun restrict(config: Remote<ServerConfig>, profile: Remote<Profile>?): Remote<List<Camera>> {
        val configured = (config as? Remote.Ready)?.value?.cameras?.mapTo(mutableSetOf()) { it.name }
        val allowed = (profile as? Remote.Ready)?.value?.allowedCameras
        return cameras.map { list -> list.filter { configured?.contains(it.name) != false && allowed?.contains(it.name) != false } }
    }

    fun needsProfile(config: Remote<ServerConfig>): Boolean =
        config is Remote.Ready || (config is Remote.Failed && config.failure.canKeepCached && cameras is Remote.Ready)

    suspend fun update(owner: ServerSettings, config: Remote<ServerConfig>, profile: Remote<Profile>?, foreground: Boolean) {
        reading = false
        val previous = cameras
        val result = cameraList(config, profile)
        val retained = if (result is Remote.Failed && result.failure.canKeepCached) restrict(config, profile) else previous
        val networkGen = startedNetworkGeneration ?: status.networkGeneration()
        startedNetworkGeneration = null
        cameras = status.finish(retained, result, networkGen)
        val cachedAt = status.cachedAt
        if (cachedAt == null) {
            retryDelay = FIRST_RETRY_MS
        } else {
            if (foreground) scheduleRetry(configFailed = config is Remote.Failed)
            if (previous == cameras) return
        }
        val list = (cameras as? Remote.Ready)?.value
        // A roster restored from disk stays unconfirmed until both reads succeed on this visit.
        if (cachedAt == null || confirmed != null) confirmed = list
        if (owner.generation >= 0) {
            val grid = list?.let { StartupGrid(owner.pictureOwner, cachedAt ?: System.currentTimeMillis(), it) }
            cache.save(owner, grid)
        }
    }

    private fun cameraList(config: Remote<ServerConfig>, profile: Remote<Profile>?): Remote<List<Camera>> = when {
        profile is Remote.Failed -> profile
        config is Remote.Ready -> requireNotNull(profile).map { access ->
            config.value.cameras.filter { access.allowedCameras?.contains(it.name) != false }
        }
        config is Remote.Failed -> config
        else -> Remote.Loading
    }

    private fun scheduleRetry(configFailed: Boolean) {
        val confirmingColdStart =
            configFailed && confirmed == null && status.lastFailure == Failure.Timeout && status.consecutiveTimeouts == 1
        val wait = if (confirmingColdStart) 0L else retryDelay
        if (!confirmingColdStart) retryDelay = (wait * 2).coerceAtMost(MAX_RETRY_MS)
        retryJob = scope?.launch {
            if (wait > 0L) delay(wait)
            retry()
        }
    }

    private companion object {
        const val FIRST_RETRY_MS = 5_000L
        const val MAX_RETRY_MS = 10_000L
    }
}

internal fun Remote<Profile>.forAccount(username: String): Remote<Profile> =
    if (this is Remote.Ready && username.isNotEmpty() && value.username != username) Remote.Failed(Failure.Forbidden) else this
