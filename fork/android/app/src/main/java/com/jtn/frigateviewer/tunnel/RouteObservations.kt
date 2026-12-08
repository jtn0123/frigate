package com.jtn.frigateviewer.tunnel

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.jtn.frigateviewer.data.ServerSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The result of a route decision. Await `remote.routeDecision.first { it.isSettled }` before
 * using the selected route. A pending decision has a null [status] and retains the previous
 * [settledGeneration]. Each completed check advances that generation, including direct-only
 * operation, background deferral, and failure. [routeReady] requires a successful Frigate response.
 */
data class RouteDecision(val settledGeneration: Long, val status: TunnelStatus?, val routeReady: Boolean) {
    val isSettled get() = status != null
    internal val unconfirmedOrigin
        get() = settledGeneration.takeIf { !routeReady && (status.directPath != null || status.unconfirmedTunnel) }
}

internal val TunnelStatus?.unconfirmedTunnel get() = this == TunnelStatus.FrigateUnreachable || (this is TunnelStatus.Failed && noAnswer)

internal val TunnelStatus?.directPath: Path?
    get() = when (this) {
        TunnelStatus.Home -> Path.DIRECT
        TunnelStatus.OtherVpn -> Path.OTHER_VPN
        else -> null
    }

internal class RouteObservations(private val log: TunnelLog) {
    private val decision = MutableStateFlow(RouteDecision(0, null, false))
    val decisions = decision.asStateFlow()

    fun checking() {
        decision.value = RouteDecision(decision.value.settledGeneration, null, false)
    }

    private var selectedOrigin: ProbeTarget? = null

    fun settled(status: TunnelStatus, origin: ProbeTarget? = null) {
        selectedOrigin = origin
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
        log.add("Saved sign-in expired", reportDetail = "route $routeGeneration")
    }

    var pictureLoaded by mutableStateOf(false)
        private set

    val routeReady get() = readyGeneration > 0 && readyGeneration == routeGeneration

    fun picture(generation: Int) {
        if (routeReady && generation == routeGeneration && !pictureLoaded) {
            pictureLoaded = true
            log.add("Camera picture loaded", reportDetail = "route $generation")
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
            ready(probe.answer, Path.TUNNEL)
            paths.moveTo(Path.TUNNEL)
            return TunnelStatus.Connected
        }
        if (routeReady) invalidate()
        paths.moveTo(Path.NONE)
        return if (peerAnswered) TunnelStatus.FrigateUnreachable else TunnelStatus.Failed(NO_ANSWER, true)
    }

    /** Confirm only the decision and trust settings under which the authenticated request started. */
    fun matches(generation: Long, settings: ServerSettings): Boolean {
        val origin = ProbeTarget(settings.baseUrl, settings.certificatePin.takeIf { settings.selfSignedCert })
        return decision.value.unconfirmedOrigin == generation && selectedOrigin == origin
    }

    fun authenticated(path: Path, status: TunnelStatus) {
        ready(OriginAnswer.AUTHENTICATED, path)
        decision.value = decision.value.copy(status = status, routeReady = true)
    }

    fun ready(answer: OriginAnswer, path: Path) {
        if (lastPath != path || !routeReady) {
            beginChange()
            readyGeneration = routeGeneration
            val detail = if (answer == OriginAnswer.SIGN_IN) "route $routeGeneration, login-protected" else "route $routeGeneration"
            log.add("Frigate answered", reportDetail = detail)
        }
        lastPath = path
        originAnswer = answer
    }
}
