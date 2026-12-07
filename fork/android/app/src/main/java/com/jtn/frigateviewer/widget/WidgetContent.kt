package com.jtn.frigateviewer.widget

import com.jtn.frigateviewer.data.AuthException
import com.jtn.frigateviewer.data.AuthResource
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.Severity
import com.jtn.frigateviewer.data.SnapshotLoginRedirect
import com.jtn.frigateviewer.data.failureOf
import com.jtn.frigateviewer.data.reviews
import com.jtn.frigateviewer.data.snapshot
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SSLException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

data class WidgetChoice(val camera: String, val label: String)

internal sealed interface WidgetContent {
    val toReview: Int? get() = null
    val redacted get() = this == SignedOut || this == Locked || this == AwaitingStorage
    data object AwaitingStorage : WidgetContent
    data object Interrupted : WidgetContent
    data object Requested : WidgetContent
    data object Refreshing : WidgetContent
    data class CameraOffline(val preview: WidgetPicture? = null) : WidgetContent
    data object Locked : WidgetContent
    data object SignedOut : WidgetContent
    data object LoginRedirect : WidgetContent
    data class Ready(val picture: WidgetPicture, override val toReview: Int? = null) : WidgetContent
    data class Cached(override val toReview: Int? = null) : WidgetContent
    data class Failed(val reason: Failure) : WidgetContent {
        val unreachable get() = reason == Failure.Offline || reason == Failure.Timeout || reason == Failure.ServerNotFound
        val transient get() = unreachable || (reason is Failure.Http && reason.code in SERVER_ERRORS)
        val refusal get() = reason == Failure.Forbidden || reason == Failure.Refused(AuthResource.SNAPSHOT)
        val chooseAnother get() = removed || reason == Failure.Forbidden
        val removed get() = reason is Failure.Http && reason.code == java.net.HttpURLConnection.HTTP_NOT_FOUND
    }
}

private val SERVER_ERRORS = 500..599
private const val PARALLEL_FRAMES = 4
internal const val UPDATE_TIMEOUT_MS = 8_000L
internal const val MAX_BADGE = 99

/** Publish each camera immediately. Badge completion may enhance a frame but cannot invalidate it. */
internal suspend fun FrigateApi.widgetContents(
    choices: List<WidgetChoice>,
    settings: ServerSettings,
    timeoutMs: Long = UPDATE_TIMEOUT_MS,
    publish: suspend (String, WidgetContent) -> Unit,
) {
    val cameras = choices.map { it.camera }.distinct()
    if (cameras.isEmpty()) return
    if (settings.appLock) {
        cameras.forEach { publish(it, WidgetContent.Locked) }
        return
    }
    val permits = Semaphore(PARALLEL_FRAMES)
    val completed = ConcurrentHashMap.newKeySet<String>()
    withTimeoutOrNull(timeoutMs) {
        coroutineScope {
            val badge = async { if (settings.trackReviews) alertsToReview() else null }
            cameras.forEach { camera ->
                launch {
                    val frame = permits.withPermit { loadFrame(camera) }
                    publish(camera, frame)
                    completed.add(camera)
                    if (frame is WidgetContent.Ready) badge.await()?.let { publish(camera, frame.copy(toReview = it)) }
                }
            }
        }
    }
    cameras.filterNot(completed::contains).forEach { publish(it, WidgetContent.Failed(Failure.Timeout)) }
}

internal suspend fun FrigateApi.loadFrame(camera: String): WidgetContent = try {
    val reply = snapshot(camera, FRAME_HEIGHT, includePlaceholder = false)
    val picture = if (reply.placeholder) {
        null
    } else {
        decodeFrame(reply.bytes)?.let {
            WidgetPicture(it, System.currentTimeMillis(), reply.offline)
        }
    }
    when {
        reply.offline -> WidgetContent.CameraOffline(picture)
        picture != null -> WidgetContent.Ready(picture)
        else -> WidgetContent.Failed(Failure.BadResponse)
    }
} catch (_: SnapshotLoginRedirect) {
    WidgetContent.LoginRedirect
} catch (_: AuthException) {
    WidgetContent.Failed(Failure.Refused(AuthResource.SNAPSHOT))
} catch (e: IOException) {
    val reason = failureOf(e)
    WidgetContent.Failed(
        when {
            reason != Failure.Other -> reason
            e is SSLException -> Failure.CertificateRejected
            else -> Failure.BadResponse
        },
    )
} catch (_: IllegalArgumentException) {
    WidgetContent.Failed(Failure.BadResponse)
}

private suspend fun FrigateApi.alertsToReview(): Int? = try {
    reviews(Severity.ALERT, limit = MAX_BADGE + 1, reviewed = false).count { !it.reviewed }
} catch (_: IOException) {
    null
} catch (_: IllegalArgumentException) {
    null
}
