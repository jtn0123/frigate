package com.jtn.frigateviewer.tunnel

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The result of a route decision. Await `remote.routeDecision.first { it.isSettled }` before
 * using the selected route. A pending decision has a null [status] and retains the previous
 * [settledGeneration]. Each completed check advances that generation, including direct-only
 * operation, background deferral, and failure. [routeReady] requires a successful Frigate probe.
 */
data class RouteDecision(val settledGeneration: Long, val status: TunnelStatus?, val routeReady: Boolean) {
    val isSettled get() = status != null
}

internal class RouteObservations(private val log: TunnelLog) {
    private val decision = MutableStateFlow(RouteDecision(0, null, false))
    val decisions = decision.asStateFlow()

    fun checking() {
        decision.value = RouteDecision(decision.value.settledGeneration, null, false)
    }

    fun settled(status: TunnelStatus) {
        decision.value = RouteDecision(decision.value.settledGeneration + 1, status, routeReady)
    }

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
