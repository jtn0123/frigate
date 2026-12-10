package com.jtn.frigateviewer.ui

import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.SettingsStore
import com.jtn.frigateviewer.data.SignOutReason
import com.jtn.frigateviewer.data.StorageState
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/** Re-subscribing after unlock retries both a legacy migration and the Keystore read. */
internal class SavedSessionReader(
    private val scope: CoroutineScope,
    private val store: SettingsStore,
    private val onRead: suspend (ServerSettings) -> Unit,
) {
    private var job: Job? = null

    fun replaceKey(completed: (SignOutReason?) -> Unit) {
        scope.launch {
            job?.cancelAndJoin()
            val reason = try {
                store.replaceSessionKey()
            } catch (_: IOException) {
                completed(null)
                return@launch
            }
            completed(reason)
            start()
        }
    }

    fun start() {
        job?.cancel()
        job = scope.launch {
            val migration = store.encryptLegacyToken()
            if (migration == StorageState.TEMPORARY) {
                onRead(ServerSettings(storage = migration))
                return@launch
            }
            store.settings.distinctUntilChanged().collect { stored ->
                onRead(if (migration == StorageState.UNREADABLE) stored.copy(storage = migration) else stored)
            }
        }
    }
}
