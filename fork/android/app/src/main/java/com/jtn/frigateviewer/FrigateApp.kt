package com.jtn.frigateviewer

import android.app.Application
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.util.Log
import androidx.annotation.VisibleForTesting
import com.jtn.frigateviewer.alerts.AlertWork
import com.jtn.frigateviewer.data.AndroidMediaFiles
import com.jtn.frigateviewer.data.SettingsStore
import com.jtn.frigateviewer.data.requestWarning
import com.jtn.frigateviewer.tunnel.AndroidDirectRoute
import com.jtn.frigateviewer.tunnel.RemoteAccess
import com.jtn.frigateviewer.tunnel.TunnelLog
import com.jtn.frigateviewer.tunnel.WireGuardBackend
import com.jtn.frigateviewer.ui.AUTH_HISTORY_ENTRIES
import com.jtn.frigateviewer.update.AppUpdater
import com.jtn.frigateviewer.widget.WidgetUpdates
import com.jtn.frigateviewer.widget.refreshWidgetCaptions
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch

/** Holds what outlives an activity, in its [container]: the tunnel, which the widget's requests use too while it is up. */
class FrigateApp : Application() {
    private val lastConfiguration = Configuration()

    override fun onCreate() {
        super.onCreate()
        lastConfiguration.setTo(resources.configuration)
        // The launcher can retain our RemoteViews across process death and a change in text size.
        refreshWidgetCaptions(this)
        requestWarning = { Log.w("FrigateRequest", it) }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val changes = lastConfiguration.updateFrom(newConfig)
        val captionChanges = ActivityInfo.CONFIG_FONT_SCALE or ActivityInfo.CONFIG_DENSITY or ActivityInfo.CONFIG_SCREEN_SIZE
        if (changes and captionChanges != 0) refreshWidgetCaptions(this)
    }

    @Volatile private var built: AppContainer? = null

    /**
     * The process's one [AppContainer], built on first use by whichever of the
     * app, the widget or its setup comes first. Tests set their own before that.
     */
    var container: AppContainer
        get() = built ?: synchronized(this) { built ?: create().also { built = it } }

        @VisibleForTesting
        set(value) {
            built = value
        }

    private fun create(): AppContainer {
        val backend = WireGuardBackend(this)
        val store = SettingsStore.create(this) { backend.running }
        val privacyErrors =
            CoroutineExceptionHandler { _, error -> Log.w("FrigateWidget", "Privacy observer failed: ${error.javaClass.simpleName}") }
        MainScope().launch(Dispatchers.IO + privacyErrors) { WidgetUpdates(this@FrigateApp).observePrivacy(store.settings) }
        AlertWork.start(MainScope(), this, store.settings)
        return AppContainer(
            store,
            AndroidMediaFiles(this),
            remoteAccess = {
                RemoteAccess(
                    MainScope(),
                    store,
                    backend,
                    AndroidDirectRoute(this),
                    packageName,
                    log = tunnelLog(),
                ).also { it.start() }
            },
        ).also { container ->
            container.updaterFactory = { AppUpdater.create(this, MainScope(), store) }
        }
    }

    companion object {
        private const val LOG_TAG = "FrigateTunnel"
        private const val AUTH_LOG_TAG = "FrigateAuth"

        /**
         * The tunnel's log. Debug builds also send it to the system log, so
         * `adb logcat -s FrigateTunnel` shows it; release builds keep it in the
         * app, since even redacted it tells anyone with adb the network history.
         */
        internal fun tunnelLog(debug: Boolean = BuildConfig.DEBUG): TunnelLog =
            if (debug) TunnelLog(echo = { Log.i(LOG_TAG, it) }) else TunnelLog()

        /** The sign-in check history Settings shows, which debug builds also send to `adb logcat -s FrigateAuth`. */
        internal fun authHistory(debug: Boolean = BuildConfig.DEBUG): TunnelLog = if (debug) {
            TunnelLog(capacity = AUTH_HISTORY_ENTRIES, echo = { Log.i(AUTH_LOG_TAG, it) })
        } else {
            TunnelLog(capacity = AUTH_HISTORY_ENTRIES)
        }
    }
}

/** The app's [AppContainer], from any of its components. */
val Context.container: AppContainer get() = (applicationContext as FrigateApp).container
