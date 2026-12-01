package com.jtn.frigateviewer.widget

import android.content.Context
import android.os.SystemClock
import androidx.core.content.edit
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.Profile
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.Session
import com.jtn.frigateviewer.data.freshProfile
import com.jtn.frigateviewer.data.remote
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Concurrent refusals and repeated launcher taps share one fresh, non-redirecting profile check per credential. */
internal object WidgetSessionCheck {
    private const val INTERVAL_MS = 30_000L
    private val lock = Mutex()
    private var lastKey: String? = null
    private var checkedAt = 0L
    private var result: Remote<Profile> = Remote.Loading

    suspend fun verify(session: Session, token: String): Remote<Profile> = lock.withLock {
        val key = widgetKey(requireNotNull(session.settings.widgetOwner), token)
        if (lastKey == key && SystemClock.elapsedRealtime() - checkedAt in 0 until INTERVAL_MS) return@withLock result
        // A cancelled worker still consumed a probe. Repeated taps must also back off on a slow network.
        lastKey = key
        checkedAt = SystemClock.elapsedRealtime()
        result = Remote.Failed(Failure.Timeout)
        val probe = Session(session.settings.copy(token = token))
        val reply = remote { probe.freshProfile() }
        result = if (reply is Remote.Ready && !reply.value.matches(session.settings.username)) {
            Remote.Failed(Failure.BadResponse)
        } else {
            reply
        }
        if (result is Remote.Ready) session.acceptRenewal(token, probe.token)
        result
    }
}

private fun Profile.matches(expected: String): Boolean = !username.isNullOrBlank() && (expected.isEmpty() || username == expected)

/** A confirmed refusal gates only widget reads. A renewed credential or a matching fresh profile can reopen them. */
internal class WidgetAccess(context: Context) {
    private val prefs = context.getSharedPreferences("widgets", Context.MODE_PRIVATE)

    fun blocked(settings: ServerSettings): Boolean {
        val refused = prefs.getString("refused_session", null) ?: return false
        return settings.canResume && refused == credential(settings)
    }

    fun refuse(settings: ServerSettings) = prefs.edit { putString("refused_session", credential(settings)) }

    fun restore() = prefs.edit { remove("refused_session") }

    private fun credential(settings: ServerSettings) = widgetKey(requireNotNull(settings.widgetOwner), settings.token)
}
