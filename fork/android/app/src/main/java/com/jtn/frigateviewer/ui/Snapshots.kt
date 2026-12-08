package com.jtn.frigateviewer.ui

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.AuthException
import com.jtn.frigateviewer.data.HttpException
import com.jtn.frigateviewer.data.SessionPictures
import com.jtn.frigateviewer.data.decodeBoundedBitmap
import com.jtn.frigateviewer.data.failureOf
import java.io.IOException
import java.net.HttpURLConnection.HTTP_FORBIDDEN
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** JPEG data with the server's explicit last-available-preview flag. */
class PreviewFrame(val bytes: ByteArray, val offline: Boolean, val maxHeight: Int = MAX_SNAPSHOT_HEIGHT)

/** A camera's latest picture, and how old it is. */
@Immutable
data class Snapshot(
    val frame: ImageBitmap? = null,
    /** When the last online frame arrived, in epoch milliseconds. */
    val takenAt: Long = 0,
    /** When the last try ended, good or not. */
    val checkedAt: Long = 0,
    /** The last try failed. */
    val failed: Boolean = false,
    val offlinePreview: Boolean = false,
    /** The last online receipt was already old when polling resumed. */
    val cached: Boolean = false,
    /** How often it is meant to refresh. */
    val intervalMs: Long = 0,
    /** Consecutive unreachable errors (timeout, offline, 502/503/504) since the last good frame. */
    val consecutiveUnreachable: Int = 0,
) {
    /**
     * How long the picture has been out of date, once it is more than twice
     * its refresh interval old: the camera or the connection is down, and the
     * picture showing is not live. Null while it is current.
     */
    val staleMs: Long?
        get() = (checkedAt - takenAt).takeIf { frame != null && failed && it > STALE_INTERVALS * intervalMs }

    val label: UiText?
        get() = label(showStaleAge = true)

    fun label(showStaleAge: Boolean): UiText? = when {
        offlinePreview -> uiText(R.string.preview_camera_offline)
        showStaleAge && failed && staleMs != null -> stalePictureLabel(checkedAt - takenAt)
        cached -> uiText(R.string.preview_last_available)
        failed && frame == null -> uiText(R.string.cam_unavailable)
        else -> null
    }

    fun resuming(now: Long, interval: Long) = copy(
        cached = cached || (frame != null && now - takenAt > STALE_INTERVALS * interval),
        intervalMs = interval,
        consecutiveUnreachable = 0,
    )

    private companion object {
        const val STALE_INTERVALS = 2
    }
}

/**
 * Each camera's latest picture from `latest.jpg`, kept in the view model so
 * turning the phone keeps it up rather than starting from a spinner, and so a
 * camera's tile can tell a screen reader its picture is out of date.
 */
class Snapshots(
    private val clock: () -> Long = System::currentTimeMillis,
    private val decode: suspend (bytes: ByteArray, maxHeight: Int) -> ImageBitmap? = { bytes, maxHeight -> decodeFrame(bytes, maxHeight) },
) {
    private var pictures: SessionPictures? = null
    private var writes: PreviewWrites? = null

    internal fun attach(disk: SessionPictures?, scope: CoroutineScope) {
        writes?.clear()
        pictures = disk
        writes = disk?.let { PreviewWrites(scope, save = it::save) }
    }

    internal fun flush() = writes?.flush()

    private val states = mutableStateMapOf<String, Snapshot>()

    // Detail and the grid can switch polling owners before the previous decode completes.
    private val requests = mutableMapOf<String, Any>()

    private val routeRevision = MutableStateFlow(0L)

    /** Restarts every active picture loop immediately, skipping any failure backoff. */
    fun reloadAll() = routeRevision.update { it + 1 }

    fun routeChanged() = reloadAll()

    operator fun get(camera: String): Snapshot = states[camera] ?: Snapshot()

    /**
     * Fetches [camera]'s picture with [fetch] every [intervalMs] until cancelled.
     * [onSessionLost] runs each time the server refuses the login.
     */
    suspend fun follow(camera: String, intervalMs: Long, onSessionLost: () -> Unit = {}, fetch: suspend () -> PreviewFrame?) {
        if (states[camera]?.frame == null) restore(camera, intervalMs)
        states[camera]?.let { states[camera] = it.resuming(clock(), intervalMs) }
        routeRevision.collectLatest { poll(camera, intervalMs, onSessionLost, fetch) }
    }

    internal fun preload(cameras: List<String>, scope: CoroutineScope) {
        if (pictures == null) return
        cameras.take(MAX_PRELOAD_CAMERAS).forEach { camera ->
            if (states[camera]?.frame == null) scope.launch { restore(camera, intervalMs = 0) }
        }
    }

    private suspend fun restore(camera: String, intervalMs: Long) {
        val disk = pictures ?: return
        val saved = disk.read(camera) ?: return
        val frame = decode(saved.jpeg, MAX_SNAPSHOT_HEIGHT) ?: return
        if (pictures === disk && states[camera]?.frame == null) {
            val previous = states[camera]
            states[camera] = Snapshot(
                frame,
                saved.takenAt,
                clock(),
                failed = previous?.failed == true,
                cached = true,
                offlinePreview = saved.offline,
                intervalMs = previous?.intervalMs?.takeIf { it > 0 } ?: intervalMs,
                consecutiveUnreachable = previous?.consecutiveUnreachable ?: 0,
            )
        }
    }

    private suspend fun poll(camera: String, intervalMs: Long, onSessionLost: () -> Unit, fetch: suspend () -> PreviewFrame?) {
        var retryMs = intervalMs
        while (true) {
            refresh(camera, intervalMs, onSessionLost, fetch)
            val snapshot = get(camera)
            val unavailable = snapshot.failed || snapshot.offlinePreview
            val wait = if (unavailable) retryMs else intervalMs
            retryMs = if (unavailable) (wait * 2).coerceAtMost(maxOf(intervalMs, MAX_RETRY_MS)) else intervalMs
            delay(wait)
        }
    }

    /**
     * One try; the previous picture stays up until the next one decodes. An
     * expired login is not one more missed picture: [onSessionLost] runs, so
     * the app can ask to sign in again.
     */
    suspend fun refresh(camera: String, intervalMs: Long, onSessionLost: () -> Unit = {}, fetch: suspend () -> PreviewFrame?) {
        val request = Any()
        requests[camera] = request
        var unreachableFailure = false
        val reply = try {
            fetch()
        } catch (_: AuthException) {
            onSessionLost()
            null
        } catch (error: IOException) {
            unreachableFailure = failureOf(error).isUnreachable
            if (requests[camera] === request && error is HttpException && error.code == HTTP_FORBIDDEN) {
                writes?.forget(camera)
                states.remove(camera)
                pictures?.forget(camera)
            }
            null
        }
        val bitmap = reply?.let { decode(it.bytes, it.maxHeight) }
        if (requests[camera] !== request) return
        requests.remove(camera)
        val now = clock()
        val old = get(camera)
        val next = if (reply != null && bitmap != null) {
            Snapshot(
                bitmap,
                takenAt = if (reply.offline) old.takenAt else now,
                checkedAt = now,
                offlinePreview = reply.offline,
                intervalMs = intervalMs,
            )
        } else {
            old.copy(
                checkedAt = now,
                failed = true,
                offlinePreview = old.offlinePreview || reply?.offline == true,
                intervalMs = intervalMs,
                consecutiveUnreachable = if (unreachableFailure) old.consecutiveUnreachable + 1 else 0,
            )
        }
        states[camera] = next
        if (bitmap != null) writes?.offer(camera, bitmap.asAndroidBitmap(), next.takenAt, reply.offline)
    }

    /** Forgets every picture, for a new session. */
    fun reset() {
        writes?.clear()
        writes = null
        pictures = null
        requests.clear()
        states.clear()
    }
}

internal const val MAX_SNAPSHOT_HEIGHT = 720

/** Wide enough for dual-lens and panoramic cameras at [maxHeight], matching the widget's 8:3 cap. */
internal fun maxSnapshotWidth(maxHeight: Int): Int = (maxHeight * 8L / 3L).toInt().coerceAtLeast(1)

/**
 * Inspect the header before allocating pixels, and decode RGB_565 (two bytes
 * per pixel) bounded to the requested tile size.
 */
internal suspend fun decodeFrame(
    bytes: ByteArray,
    maxHeight: Int = MAX_SNAPSHOT_HEIGHT,
    maxWidth: Int = maxSnapshotWidth(maxHeight),
): ImageBitmap? = withContext(Dispatchers.Default) {
    decodeBoundedBitmap(bytes, maxWidth, maxHeight)?.asImageBitmap()
}

/** The signed-in session's [Snapshots]; null outside it, where each picture keeps its own. */
val LocalSnapshots = staticCompositionLocalOf<Snapshots?> { null }

/** "Last seen 2m ago": how a picture [staleMs] out of date is marked when a refresh fails. */
internal fun stalePictureLabel(staleMs: Long): UiText {
    val seconds = staleMs / 1_000
    val age = when {
        seconds < 60 -> uiText(R.string.age_seconds, seconds)
        seconds < 3_600 -> uiText(R.string.age_minutes, seconds / 60)
        seconds < 86_400 -> uiText(R.string.age_hours, seconds / 3_600)
        else -> uiText(R.string.age_days, seconds / 86_400)
    }
    return uiText(R.string.picture_last_seen, age)
}

private const val MAX_RETRY_MS = 15_000L
private const val MAX_PRELOAD_CAMERAS = 8
