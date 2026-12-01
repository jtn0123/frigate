package com.jtn.frigateviewer.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.jtn.frigateviewer.data.Camera
import com.jtn.frigateviewer.data.Profile
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.StartupCache
import com.jtn.frigateviewer.data.StartupGrid
import com.jtn.frigateviewer.data.pictureOwner
import kotlinx.coroutines.CoroutineScope

internal class CameraStartup(private val cache: StartupCache, initial: Snapshots) {
    var snapshots by mutableStateOf(initial)
        private set
    var confirmed by mutableStateOf<List<Camera>?>(null)
        private set
    private var started = false

    fun begin(settings: ServerSettings, cached: StartupGrid?, status: RefreshStatus, scope: CoroutineScope): Remote<List<Camera>> {
        if (started) end()
        started = true
        attachPictures(settings, scope)
        return if (cached == null) {
            Remote.Loading
        } else {
            status.restore(cached.updatedAt)
            Remote.Ready(cached.cameras)
        }
    }

    fun attachPictures(settings: ServerSettings, scope: CoroutineScope) = snapshots.attach(cache.frames.pictures(settings), scope)

    fun end() {
        confirmed = null
        snapshots.reset()
        snapshots = Snapshots()
        started = false
    }

    suspend fun update(owner: ServerSettings, result: Remote<List<Camera>>, profile: Profile?, retained: Boolean) {
        if (result !is Remote.Ready && retained) return
        val verified = profile != null && (owner.username.isEmpty() || profile.username == owner.username)
        confirmed = (result as? Remote.Ready)?.value?.takeIf { verified }
        if (owner.generation >= 0) {
            val grid = confirmed?.let { StartupGrid(owner.pictureOwner, System.currentTimeMillis(), it) }
            cache.save(owner, grid)
        }
    }
}
