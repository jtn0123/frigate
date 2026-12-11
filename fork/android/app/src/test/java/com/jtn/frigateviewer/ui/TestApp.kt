package com.jtn.frigateviewer.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.jtn.frigateviewer.WAIT_MS
import com.jtn.frigateviewer.data.MediaFiles
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.runMainLooper
import com.jtn.frigateviewer.waitUntil
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest

/** Fixed local noon used by test fixtures so review and age assertions never depend on wall-clock time. */
internal val FIXED_TEST_NOW_SEC: Long =
    LocalDate.of(2024, 3, 8).atTime(12, 0).atZone(ZoneId.systemDefault()).toEpochSecond()

internal val FIXED_TEST_NOW_MS: Long = FIXED_TEST_NOW_SEC * 1_000L

/** A JSON reply from the fake server. */
fun json(body: String, code: Int = 200): MockResponse = MockResponse.Builder().code(code).body(body).build()

/**
 * Shows the whole app, with its settings in [folder], signed in to [server], which answers with [routes] and
 * otherwise with an empty config, an empty review list or `{}`. [content] wraps the app, to provide what a test needs.
 * The phone is on unmetered Wi-Fi at home, so pictures refresh at [SnapshotIntervals.DIRECT].
 */
fun ComposeContentTestRule.showApp(
    server: MockWebServer,
    folder: File,
    scope: CoroutineScope,
    saved: SavedStateHandle = SavedStateHandle(),
    settings: (ServerSettings) -> ServerSettings = { it },
    media: MediaFiles? = null,
    snapshots: Snapshots = Snapshots(),
    content: @Composable (AppViewModel) -> Unit = { App(it) },
    restoration: StateRestorationTester? = null,
    waitForReviews: Boolean = true,
    clock: () -> Long = System::currentTimeMillis,
    elapsed: () -> Long = android.os.SystemClock::elapsedRealtime,
    settingsStore: com.jtn.frigateviewer.data.SettingsStore = testSettingsStore(File(folder, "server.preferences_pb"), scope),
    routes: (RecordedRequest) -> MockResponse? = { null },
): AppViewModel {
    server.dispatcher = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse = routes(request) ?: when (request.url.encodedPath) {
            "/api/fork/app/config" -> json("""{"cameras": {}}""")
            "/api/review" -> json("[]")
            "/api/version" -> json("0.17.0")
            else -> json("{}")
        }
    }
    useDefaultNetwork(networkCapabilities(metered = false))
    runBlocking { settingsStore.save(settings(ServerSettings(baseUrl = server.url("/").toString()))) }
    val vm = AppViewModel(saved, settingsStore, media = media, snapshots = snapshots, elapsed = elapsed).also {
        it.reviewStore.clock = clock
    }
    // These manually constructed models have no ViewModelStore to clear them when the test ends.
    scope.coroutineContext.job.invokeOnCompletion { vm.viewModelScope.cancel() }
    if (restoration == null) setContent { content(vm) } else restoration.setContent { content(vm) }
    awaitMain(what = "initial camera configuration") { vm.cameras !is Remote.Loading }
    if (waitForReviews) awaitMain(what = "initial Review list") { vm.reviews !is Remote.Loading }
    return vm
}

/**
 * Waits for [condition], running the main looper, where the view model's work
 * resumes after each request. The looper's clock moves on with real time, so
 * `delay` on the main thread finishes too. Composition effects run on the
 * rule's test dispatcher, which moves on a frame at a time with it.
 */
fun ComposeContentTestRule.awaitMain(timeoutMs: Long = WAIT_MS, what: String = "the condition", condition: () -> Boolean) {
    waitUntil(what, timeoutMs, between = {
        runMainLooper(MAIN_STEP_MS)
        Snapshot.sendApplyNotifications()
        mainClock.advanceTimeByFrame()
    }, condition = condition)
    waitForIdle()
}

/** Waits until a node with [text] shows. */
fun ComposeContentTestRule.awaitText(text: String, substring: Boolean = false) = awaitMain(what = "\"$text\"") {
    onAllNodes(androidx.compose.ui.test.hasText(text, substring = substring)).fetchSemanticsNodes().isNotEmpty()
}

/** [content] in a phone's window, held sideways when [landscape], or upright. */
@Composable
fun Phone(landscape: Boolean, content: @Composable () -> Unit) {
    val (width, height) = if (landscape) PHONE_LONG to PHONE_SHORT else PHONE_SHORT to PHONE_LONG
    Window(DpSize(width, height), content)
}

/** [content] in a window of [size]. */
@Composable
fun Window(size: DpSize, content: @Composable () -> Unit) {
    val density = LocalDensity.current
    val window = object : WindowInfo {
        override val isWindowFocused = true
        override val containerDpSize = size
        override val containerSize = with(density) { IntSize(size.width.roundToPx(), size.height.roundToPx()) }
    }
    CompositionLocalProvider(LocalWindowInfo provides window, content = content)
}

/** How far the main looper's clock moves each time [awaitMain] checks again. */
private const val MAIN_STEP_MS = 10L

private val PHONE_SHORT = 400.dp
private val PHONE_LONG = 860.dp
