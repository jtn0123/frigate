package com.jtn.frigateviewer.tunnel

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

internal class RouteObservations(private val log: TunnelLog) {
    private var lastPath: Path? = null
    var routeGeneration by mutableIntStateOf(0)
        private set
    var readyGeneration by mutableIntStateOf(0)
        private set
    var originAnswer by mutableStateOf(OriginAnswer.UNREACHED)
        private set
    var signInRequired by mutableStateOf(false)
        private set

    fun sessionRefused() {
        signInRequired = true
        log.add("Frigate requires sign-in for the current session, route $routeGeneration")
    }

    var pictureLoaded by mutableStateOf(false)
        private set

    val routeReady get() = readyGeneration > 0 && readyGeneration == routeGeneration

    fun picture(generation: Int) {
        if (routeReady && generation == routeGeneration && !pictureLoaded) {
            pictureLoaded = true
            log.add("Picture loaded, route $generation")
        }
    }

    /** Start a new generation unless one already awaits validation. */
    fun beginChange() {
        if (readyGeneration == routeGeneration) invalidate()
    }

    fun invalidate() {
        routeGeneration++
        originAnswer = OriginAnswer.UNREACHED
        pictureLoaded = false
        signInRequired = false
    }

    fun publishTunnel(probe: Probe, paths: PathChanges, peerAnswered: Boolean): TunnelStatus {
        if (peerAnswered && probe.reach == Reach.DIRECT) {
            ready(probe, Path.TUNNEL)
            paths.moveTo(Path.TUNNEL)
            return TunnelStatus.Connected
        }
        if (routeReady) invalidate()
        paths.moveTo(Path.NONE)
        return if (peerAnswered) TunnelStatus.FrigateUnreachable else TunnelStatus.Failed(NO_ANSWER, true)
    }

    fun ready(probe: Probe, path: Path) {
        if (lastPath != path || !routeReady) {
            beginChange()
            readyGeneration = routeGeneration
            log.add("Frigate reached, route $routeGeneration")
        }
        lastPath = path
        originAnswer = probe.answer
        if (probe.answer == OriginAnswer.SIGN_IN) log.add("Frigate requires sign-in for the anonymous probe")
    }
}
