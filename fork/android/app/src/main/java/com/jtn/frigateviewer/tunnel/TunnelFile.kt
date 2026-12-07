package com.jtn.frigateviewer.tunnel

import com.jtn.frigateviewer.AppPattern
import com.jtn.frigateviewer.data.StorageFailure
import com.jtn.frigateviewer.data.StorageState
import com.jtn.frigateviewer.data.TunnelSettings
import kotlinx.coroutines.launch

/**
 * Saves the tunnel in [text], from the file [name], turned on. Returns why
 * it cannot be used, or null once it is saved.
 */
suspend fun RemoteAccess.import(name: String, text: String): String? {
    try {
        appOnlyTunnel(text, packageName)
    } catch (e: TunnelConfigException) {
        log.add("Imported file \"$name\" not used: ${e.message}")
        return e.message
    }
    val result = store.saveTunnel(TunnelSettings(text, tunnelName(name), enabled = true))
    if (result != StorageState.READY) throw StorageFailure(result)
    log.add("Imported file \"$name\": server is ${maskedEndpoints(text)}")
    return null
}

/** The file's name without its `.conf`, however the file app cased it, as "Home.CONF". */
internal fun tunnelName(fileName: String): String = fileName.replace(CONF_SUFFIX, "")

private val CONF_SUFFIX = AppPattern.CONF_SUFFIX.regex

fun RemoteAccess.setEnabled(enabled: Boolean) {
    val current = tunnel ?: return
    log.add(if (enabled) "Turned on in Settings" else "Turned off in Settings")
    // Turned on again by the user: a stop outside the app no longer holds it back.
    if (enabled) stoppedOutside = false
    scope.launch { store.saveTunnel(current.copy(enabled = enabled)) }
}

/**
 * Starts the tunnel when the user asks in Settings: after it was turned off
 * outside the app, or over another app's VPN that does not reach the server,
 * which Android then turns off.
 */
fun RemoteAccess.startTunnel(takeOver: Boolean = status == TunnelStatus.OtherVpnInTheWay, force: Boolean = false) {
    if (!foreground) return
    log.add(if (takeOver) "Chose the app's tunnel in Settings, which turns the other VPN off" else "Started in Settings")
    overOtherVpn = takeOver
    manualStart = force
    stoppedOutside = false
    check()
}

fun RemoteAccess.consentResult(granted: Boolean, takeoverRequested: Boolean = false, force: Boolean = false) {
    if (granted && foreground) {
        startTunnel(takeoverRequested, force)
    } else {
        manualStart = false
        overOtherVpn = false
        check()
    }
}

fun RemoteAccess.remove() {
    log.add("Tunnel file removed")
    scope.launch { store.saveTunnel(null) }
}
