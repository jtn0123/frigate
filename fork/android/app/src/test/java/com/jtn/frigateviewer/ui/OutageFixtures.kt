package com.jtn.frigateviewer.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.tunnel.FakeBackend
import com.jtn.frigateviewer.tunnel.FakeRoute
import com.jtn.frigateviewer.tunnel.Reach
import com.jtn.frigateviewer.tunnel.RemoteAccess
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.Buffer

private const val FEED_CLOCK_SLACK_MS = 500L

/** Options for [appWithRemote] in outage and route UI tests. */
internal data class RemoteAppOptions(
    val externalVpn: Boolean = true,
    val initialReach: Reach = Reach.DIRECT,
    val snapshots: Snapshots = Snapshots(),
)

/** Creates a WebSocket listener that captures the active socket and mirrors server close frames. */
internal fun openSocket(socketRef: AtomicReference<WebSocket?>): WebSocketListener = object : WebSocketListener() {
    override fun onOpen(webSocket: WebSocket, response: Response) {
        socketRef.set(webSocket)
    }

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        webSocket.close(code, null)
    }
}

/**
 * Closes the live feed socket and advances the Compose clock through [LiveFeed.OUTAGE_FAILURES]
 * reconnect failures using [LiveFeed.RETRY_MIN_MS] backoff until [expectedSignal] is confirmed.
 */
internal fun ComposeContentTestRule.confirmFeedOutage(
    vm: AppViewModel,
    socket: AtomicReference<WebSocket?>,
    wsAttempts: AtomicInteger,
    expectedSignal: Int = 1,
) {
    val beforeDrop = wsAttempts.get()
    socket.get()?.close(1001, "paused")
    awaitMain { !vm.feed.connected }
    repeat(LiveFeed.OUTAGE_FAILURES) { step ->
        val delayMs = (LiveFeed.RETRY_MIN_MS shl step).coerceAtMost(LiveFeed.RETRY_MAX_MS) + FEED_CLOCK_SLACK_MS
        mainClock.advanceTimeBy(delayMs)
        if (step < LiveFeed.OUTAGE_FAILURES - 1) {
            awaitMain { wsAttempts.get() >= beforeDrop + step + 1 }
        } else {
            awaitMain { vm.feed.outageSignal >= expectedSignal }
        }
    }
}

/** Builds a foreground [AppViewModel] backed by a fake [RemoteAccess] and mounts [content]. */
internal fun ComposeContentTestRule.appWithRemote(
    baseUrl: String,
    storeFile: File,
    scope: CoroutineScope,
    options: RemoteAppOptions = RemoteAppOptions(),
    content: @Composable (AppViewModel) -> Unit = { FrigateTheme { App(it) } },
): Triple<AppViewModel, RemoteAccess, FakeRoute> {
    useDefaultNetwork(networkCapabilities(metered = false))
    val store = testSettingsStore(storeFile, scope)
    runBlocking {
        store.save(ServerSettings(baseUrl = baseUrl))
        if (options.externalVpn) store.tunnelPreferences.setExternalVpn(true)
    }
    val route = FakeRoute(options.initialReach)
    val remote = RemoteAccess(scope, store, FakeBackend(), route, "test.viewer")
    remote.foreground()
    val vm = AppViewModel(SavedStateHandle(), store, remoteAccess = remote, snapshots = options.snapshots).also { model ->
        scope.coroutineContext.job.invokeOnCompletion { model.viewModelScope.cancel() }
    }
    setContent { content(vm) }
    return Triple(vm, remote, route)
}

/** Returns a valid JPEG response using the shared driveway fixture image. */
internal fun drivewayResponse(): MockResponse = MockResponse.Builder().body(Buffer().write(ScreenshotTest.driveway)).build()

/** Builds a single review item JSON object for outage tests. */
internal fun reviewJson(
    id: String,
    start: Long,
    camera: String = "driveway",
    severity: String = "alert",
    reviewed: Boolean = false,
    duration: Long = 15L,
): String = """{"id":"$id","camera":"$camera","start_time":$start,"end_time":${start + duration},
    "has_been_reviewed":$reviewed,"severity":"$severity","thumb_path":"/media/frigate/clips/review/$id.webp",
    "data":{"objects":["person"],"zones":[],"audio":[]}}"""

/** Builds a recording coverage JSON response spanning `[now - 7000, now - 5000]`. */
internal fun coverageJson(now: Long): String {
    val from = now - 7_000
    val to = now - 5_000
    return """{"spans":[{"start_time":$from,"end_time":$to,"streams":["main"]}],"codecs_compatible":true,""" +
        """"timelines":{"auto":[{"start_time":$from,"end_time":$to,"duration":2000000}],"main":[],"sub":[]}}"""
}
