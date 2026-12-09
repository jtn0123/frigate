package com.jtn.frigateviewer.ui

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasAnySibling
import androidx.compose.ui.test.hasScrollToKeyAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import com.jtn.frigateviewer.WAIT_MS
import com.jtn.frigateviewer.data.ClipRequest
import com.jtn.frigateviewer.data.EXPORT_POLL_MS
import com.jtn.frigateviewer.data.ExportInfo
import com.jtn.frigateviewer.data.MediaFiles
import com.jtn.frigateviewer.data.SAVED_CLIP_PAGE
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.map
import mockwebserver3.MockResponse
import mockwebserver3.junit4.MockWebServerRule
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class SavedClipsScreenTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val server = MockWebServerRule()

    @get:Rule val temp = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var info = """{"id":"clip1","name":"Door opens","camera":"porch","date":10,"video_path":"/media/frigate/exports/door.mp4"}"""

    private val making = info.dropLast(1) + ""","in_progress":true}"""

    @Volatile private var pending = false

    /** Whether the server lists [info] and 104 older clips, a page at a time, and whether the second page fails. */
    @Volatile private var paged = false

    @Volatile private var olderFails = false

    /** Total clips served when [paged] is true (105 = 2 pages, 250 = 3 pages). */
    @Volatile private var totalPagedClips = 105

    /** Holds the second page's reply until counted down. */
    @Volatile private var holdOlder: CountDownLatch? = null

    /** Optional lifecycle owner for backgrounding tests. */
    private var lifecycleOwner: LifecycleOwner? = null

    /** Whether [MAKING_OLDER], on the second page, is still being made. */
    @Volatile private var olderMaking = false

    /** Whether the clip this app starts is still being made. */
    @Volatile private var startedMaking = true
    private val pages = CopyOnWriteArrayList<String>()
    private val deletes = CopyOnWriteArrayList<String>()
    private val saved = CopyOnWriteArrayList<String>()
    private val calls = CopyOnWriteArrayList<String>()
    private val phoneCopy = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    private val media = object : MediaFiles {
        override suspend fun savedExport(key: String): String? = phoneCopy.value.takeIf { key.endsWith("/api/exports/clip1") }
        override fun exportChanges() = phoneCopy.map { Unit }

        override suspend fun saveExport(key: String, name: String, write: suspend (OutputStream) -> Unit): String =
            saveVideo(name, write).also { phoneCopy.value = it }

        override suspend fun saveVideo(name: String, write: suspend (OutputStream) -> Unit): String {
            val out = ByteArrayOutputStream()
            write(out)
            saved += "$name: $out"
            return "content://media/video/3"
        }

        override suspend fun savePicture(name: String, write: suspend (OutputStream) -> Unit): String = error("Unexpected frame save")

        override suspend fun shareable(name: String, bytes: ByteArray): String = error("Not sharing a snapshot")
    }

    @After
    fun close() = scope.cancel()

    private fun open(role: String? = "admin", deleteCode: Int = 200, listedName: String = "Door opens"): AppViewModel {
        val vm = compose.showApp(
            server.server,
            temp.root,
            scope,
            media = media,
            waitForReviews = false,
            content = { model ->
                val owner = lifecycleOwner
                if (owner != null) {
                    CompositionLocalProvider(LocalLifecycleOwner provides owner) { App(model) }
                } else {
                    App(model)
                }
            },
        ) { request ->
            val path = request.url.encodedPath
            calls += path
            when (path) {
                "/api/profile" -> if (role != null) json("""{"role":"$role"}""") else json("{}", code = 503)
                "/api/exports" -> {
                    pages += request.target
                    if (paged) {
                        exportsPage(request.url.queryParameter("before"))
                    } else {
                        json(if (pending) "[$making]" else "[$info]")
                    }
                }
                "/api/exports/clip1" -> json(if (pending) making else info)
                "/api/exports/delete" -> {
                    deletes += "${request.method} ${request.body?.utf8()}"
                    json("{}", code = deleteCode)
                }
                "/exports/door.mp4" -> MockResponse.Builder().body("MP4").build()
                else -> olderClip(path) ?: startedClip(path)
            }
        }
        compose.awaitText("Settings")
        compose.onNodeWithText("Settings").performClick()
        compose.awaitText("Saved clips")
        compose.onNodeWithText("Saved clips").performClick()
        compose.awaitText(listedName)
        return vm
    }

    private fun older(index: Int) = """{"id":"old$index","name":"Older $index","camera":"porch","date":${10 - index},""" +
        if (index == MAKING_OLDER && olderMaking) """"in_progress":true}""" else """"video_path":"/media/frigate/exports/o$index.mp4"}"""

    /** An older clip read by its ID, as the player and the poll read it. */
    private fun olderClip(path: String): MockResponse? =
        Regex("/api/exports/old([0-9]+)").matchEntire(path)?.let { json(older(it.groupValues[1].toInt())) }

    private fun exportsPage(before: String?): MockResponse {
        val all = listOf(info) + (1 until totalPagedClips).map(::older)
        if (before == null) return json(all.take(SAVED_CLIP_PAGE).joinToString(prefix = "[", postfix = "]"))
        holdOlder?.await(WAIT_MS, TimeUnit.MILLISECONDS)
        if (olderFails) return json("{}", code = 500)
        val cutoff = before.toDouble()
        val remaining = all.filter { entry ->
            val date = Regex(""""date":(-?[0-9]+)""").find(entry)!!.groupValues[1].toDouble()
            date < cutoff
        }
        return json(remaining.take(SAVED_CLIP_PAGE).joinToString(prefix = "[", postfix = "]"))
    }

    /** The server's side of a clip this app starts, of older footage than the list has. */
    private fun startedClip(path: String): MockResponse? = when (path) {
        "/api/export/porch/start/100/end/120" -> json("""{"success":true,"export_id":"started1"}""")
        "/api/jobs/export/started1" -> json("{}", code = 404)
        "/api/exports/started1" -> json(started(startedMaking))
        "/exports/started.mp4" -> MockResponse.Builder().body("OLD").build()
        else -> null
    }

    private fun started(inProgress: Boolean) = """{"id":"started1","name":"Last week","camera":"porch","date":1,""" +
        if (inProgress) """"in_progress":true}""" else """"in_progress":false,"video_path":"/media/frigate/exports/started.mp4"}"""

    @Test
    fun anUnnamedClipShowsOneCameraAndItsRecordingTimeInTheRowAndDeleteDialog() {
        val start = java.time.LocalDateTime.of(2020, 10, 28, 15, 30, 12).atZone(java.time.ZoneId.systemDefault()).toEpochSecond()
        info = info.replace("Door opens", "").replace("\"date\":10", "\"date\":$start")
        val title = "porch · Oct 28, 2020 ${formatClock(start.toDouble())}"
        open(listedName = title)
        compose.onNodeWithText("porch", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithContentDescription("Delete, $title").performClick()
        compose.onNodeWithText("Delete “$title” from the server? Copies on your phone stay.").assertExists()
    }

    @Test
    fun aGeneratedTitleIsTheSameInTheRowDialogPlayerAndItsActions() = checkGeneratedTitle(withSeconds = false) { start ->
        clipName("Porch", com.jtn.frigateviewer.data.ClipRange(start, start + 300))
    }

    @Test
    fun aServerNamedRangeShowsTheSameTitleInTheRowDialogPlayerAndActions() =
        checkGeneratedTitle(withSeconds = true) { "porch 2020-10-28 15:30:00 2020-10-28 15:35:00" }

    private fun checkGeneratedTitle(withSeconds: Boolean, rawName: (Long) -> String) {
        val start = java.time.LocalDateTime.of(2020, 10, 28, 15, 30).atZone(java.time.ZoneId.systemDefault()).toEpochSecond()
        val raw = rawName(start)
        info = info.replace("Door opens", raw).replace("\"date\":10", "\"date\":$start")
        val time = if (withSeconds) formatClock(start.toDouble()) else formatTime(start.toDouble())
        val title = "porch · Oct 28, 2020 $time · 5 min"
        val vm = open(listedName = title)
        compose.onNodeWithContentDescription("Delete, $title").performClick()
        compose.onNodeWithText("Delete “$title” from the server? Copies on your phone stay.").assertExists()
        compose.onNodeWithText("Cancel").performClick()
        compose.awaitMain(what = "delete confirmation to close") {
            compose.onAllNodesWithText("Delete saved clip?").fetchSemanticsNodes().isEmpty()
        }
        compose.onNodeWithContentDescription("Play, $title").performClick()
        compose.awaitMain { vm.nav.overlays.last() == Overlay.SavedClips("clip1") && "/api/exports/clip1" in calls }
        compose.awaitText(title)
        compose.onNodeWithContentDescription("Download to phone, $title").assertExists()
        compose.onNodeWithContentDescription("Save and share, $title").assertExists()
        compose.onNodeWithText(raw).assertDoesNotExist()
    }

    @Test
    fun listPlaysAnExportDownloadsAndSharesItThenConfirmsDeletion() {
        val vm = open()
        compose.onNodeWithText("Sorted by recording time").assertExists()
        compose.onNodeWithText("Ready").assertExists()
        compose.onNodeWithText("Door opens").performClick()
        compose.awaitMain { vm.nav.overlays.last() == Overlay.SavedClips("clip1") && "/api/exports/clip1" in calls }
        compose.awaitMain { "/exports/door.mp4" in calls }
        compose.onNodeWithContentDescription("Download to phone, Door opens").performClick()
        compose.awaitText("Saved to Movies/Frigate")
        // Appears once (in the snackbar only, not duplicated in a permanent status card).
        compose.onNodeWithText("Saved to Movies/Frigate").assertExists()
        compose.onNodeWithText("On this phone").assertExists()
        compose.onNodeWithContentDescription("Dismiss").performClick()
        compose.awaitMain { vm.clips.notice == null }
        compose.onNodeWithText("Saved to Movies/Frigate").assertDoesNotExist()
        compose.onNodeWithText("Show clip notifications?").assertDoesNotExist()
        compose.onNodeWithContentDescription("Share, Door opens").performClick()
        compose.runOnIdle { vm.nav.back() }
        compose.awaitText("Door opens")
        assertEquals(listOf("Door opens.mp4: MP4"), saved)
        compose.onNodeWithText("On this phone").assertExists()
        compose.onNodeWithText("Saved to Movies/Frigate").assertDoesNotExist()
        compose.onNodeWithContentDescription("Download to phone, Door opens").assertDoesNotExist()
        compose.onNodeWithContentDescription("Play phone copy, Door opens").assertIsEnabled()
        compose.runOnIdle { vm.clips.download(vm.session!!.api, ExportInfo("clip1"), sharing = false) }
        compose.onNodeWithContentDescription("Share, Door opens").performClick()
        compose.runOnIdle { assertEquals(null, vm.clips.share) }
        assertEquals(1, saved.size)
        compose.onNodeWithContentDescription("Delete, Door opens").performClick()
        compose.onNodeWithText("Delete saved clip?").assertExists()
        compose.onNodeWithText("Delete “Door opens” from the server? Copies on your phone stay.").assertExists()
        compose.onNodeWithText("Cancel").performClick()
        assertTrue(deletes.isEmpty())
        compose.onNodeWithContentDescription("Delete, Door opens").performClick()
        compose.onNodeWithText("Delete").performClick()
        compose.awaitText("No saved clips")
        compose.onNodeWithText("Clips you save from an event or the timeline appear here.").assertExists()
        compose.onNodeWithText("Sorted by recording time").assertDoesNotExist()
        assertEquals(listOf("""POST {"ids":["clip1"]}"""), deletes)
    }

    @Test
    fun reopeningFindsAndPlaysThePhoneCopyAndEnablesDownloadAfterGalleryRemoval() {
        val uri = "content://media/external/video/media/7"
        phoneCopy.value = uri
        val vm = open()
        compose.awaitMain { vm.clips.states["export/clip1"] is ClipState.Saved }
        compose.onNodeWithText("On this phone").assertExists()
        compose.onNodeWithText("Saved to Movies/Frigate").assertDoesNotExist()
        compose.onNodeWithContentDescription("Play phone copy, Door opens").performClick()
        val intent = shadowOf(ApplicationProvider.getApplicationContext<Application>()).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(uri, intent.dataString)
        assertEquals("video/mp4", intent.type)
        assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertTrue("/exports/door.mp4" !in calls)
        assertEquals(null, vm.clips.notice)
        phoneCopy.value = null
        compose.awaitMain { vm.clips.states["export/clip1"] == null }
        compose.onNodeWithContentDescription("Download to phone, Door opens").assertIsEnabled()
    }

    @Test
    fun revokedPhoneCopyRefreshesToDownloadAndReportsUnavailableAndMissingPlayerReportsNotice() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        var failure: RuntimeException = SecurityException("Revoked")
        val failingContext = object : ContextWrapper(base) {
            override fun startActivity(intent: Intent?) = throw failure
        }
        val uri = "content://media/external/video/media/7"
        var storedCopy: String? = uri
        val changes = kotlinx.coroutines.flow.MutableStateFlow(0)
        val delayedMedia = object : MediaFiles by media {
            override suspend fun savedExport(key: String): String? = storedCopy.takeIf { key.endsWith("/api/exports/clip1") }
            override fun exportChanges() = changes.map { Unit }
        }
        val vm = compose.showApp(
            server.server,
            temp.root,
            scope,
            media = delayedMedia,
            waitForReviews = false,
            content = { model -> CompositionLocalProvider(LocalContext provides failingContext) { App(model) } },
        ) { request ->
            when (request.url.encodedPath) {
                "/api/exports" -> json("[$info]")
                "/api/exports/clip1" -> json(info)
                else -> null
            }
        }
        compose.runOnIdle { vm.nav.push(Overlay.SavedClips()) }
        compose.awaitText("Door opens")
        compose.awaitMain { vm.clips.states["export/clip1"] is ClipState.Saved }

        // A gallery delete right before the observer fires throws SecurityException on tap.
        storedCopy = null
        compose.onNodeWithContentDescription("Play phone copy, Door opens").performClick()
        compose.awaitText("This phone copy is no longer available.")
        compose.onNodeWithContentDescription("Download to phone, Door opens").assertIsEnabled()
        compose.onNodeWithContentDescription("Dismiss").performClick()
        compose.awaitMain { vm.clips.notice == null }

        // No installed video player shows a notice without dropping the phone copy.
        failure = ActivityNotFoundException("No player")
        storedCopy = uri
        changes.value++
        compose.awaitMain { vm.clips.states["export/clip1"] is ClipState.Saved }
        compose.onNodeWithContentDescription("Play phone copy, Door opens").performClick()
        compose.awaitText("No video player is available.")
        compose.onNodeWithContentDescription("Play phone copy, Door opens").assertIsEnabled()
    }

    @Test
    fun sharingFromAnotherPhoneDownloadsTheExistingFileOnce() {
        val vm = open("viewer")
        compose.onNodeWithContentDescription("Save and share, Door opens").performClick()
        compose.awaitText("On this phone")
        compose.runOnIdle {
            assertEquals(null, vm.clips.share)
            assertEquals(null, vm.clips.notice)
        }
        assertEquals(listOf("Door opens.mp4: MP4"), saved)
        assertTrue(calls.none { it.startsWith("/api/export/") })
    }

    @Test
    fun pullingDownRereadsTheNewestPage() {
        open()
        pending = true
        compose.onNode(hasScrollToKeyAction()).performTouchInput { swipeDown() }
        compose.awaitText("In progress")
        assertEquals(List(2) { "/api/exports?limit=100" }, pages)
    }

    @Test
    fun aPendingClipPollsUntilItCanBePlayed() {
        pending = true
        open()
        compose.onNodeWithText("In progress").assertExists()
        compose.onNodeWithContentDescription("Play, Door opens").assertDoesNotExist()
        pending = false
        compose.mainClock.advanceTimeBy(2_000)
        compose.awaitText("Ready")
        compose.onNodeWithContentDescription("Play, Door opens").assertExists()
        assertTrue("/api/exports/clip1" in calls)
        assertEquals("Only the clip in progress is read again, not the list", listOf("/api/exports?limit=100"), pages)
    }

    @Test
    fun scrollingToTheEndReadsOlderClipsAndOffersRetryWhenThatFails() {
        paged = true
        olderFails = true
        holdOlder = CountDownLatch(1)
        open()
        val list = compose.onNode(hasScrollToKeyAction())
        list.performScrollToKey("old99")
        // The row after the last clip says the next page is on its way.
        compose.awaitMain { pages.size == 2 }
        list.performScrollToKey("older")
        compose.awaitText("Loading older clips")
        holdOlder?.countDown()
        compose.awaitText("Could not load older clips")
        assertEquals("A failed page is not asked for again until Retry", 2, pages.size)

        olderFails = false
        compose.onNode(hasText("Retry") and hasAnySibling(hasText("Could not load older clips"))).performClick()
        compose.awaitMain(what = "older clip in the list layout") {
            list.fetchSemanticsNode().config[SemanticsProperties.IndexForKey]("old104") >=
                0
        }
        list.performScrollToKey("old104")
        compose.awaitText("Older 104")
        compose.onNodeWithText("Could not load older clips").assertDoesNotExist()
        compose.onNodeWithText("Loading older clips").assertDoesNotExist()
        assertEquals(
            "Each page starts after the last row read, and a short page is the last",
            listOf("/api/exports?limit=100") + List(2) { "/api/exports?limit=100&before=-89.0&before_id=old99" },
            pages,
        )
    }

    @Test
    fun aClipInProgressOnAnOlderPageIsFollowedUntilReady() {
        paged = true
        olderMaking = true
        open()
        val list = compose.onNode(hasScrollToKeyAction())
        list.performScrollToKey("old99")
        compose.awaitMain(what = "older clip in the list layout") {
            list.fetchSemanticsNode().config[SemanticsProperties.IndexForKey]("old$MAKING_OLDER") >=
                0
        }
        list.performScrollToKey("old$MAKING_OLDER")
        compose.awaitText("Older $MAKING_OLDER")
        compose.onNodeWithContentDescription("Play, Older $MAKING_OLDER").assertDoesNotExist()

        olderMaking = false
        compose.mainClock.advanceTimeBy(EXPORT_POLL_MS)
        compose.awaitMain { "/api/exports/old$MAKING_OLDER" in calls }
        compose.awaitMain { compose.onAllNodesWithContentDescription("Play, Older $MAKING_OLDER").fetchSemanticsNodes().isNotEmpty() }
        assertEquals("Followed by its ID, not by reading the pages again", 2, pages.size)
    }

    @Test
    fun olderPagesAndTheScrollPositionStayWhileAClipIsOpenedAndClosed() {
        paged = true
        val vm = open()
        val list = compose.onNode(hasScrollToKeyAction())
        list.performScrollToKey("old99")
        compose.awaitMain(what = "older clip in the list layout") {
            list.fetchSemanticsNode().config[SemanticsProperties.IndexForKey]("old104") >=
                0
        }
        list.performScrollToKey("old104")
        compose.awaitText("Older 104")
        compose.onNodeWithContentDescription("Play, Older 104").performClick()
        compose.awaitMain { vm.nav.overlays.last() == Overlay.SavedClips("old104") && "/api/exports/old104" in calls }
        compose.runOnIdle { vm.nav.back() }
        compose.awaitMain { pages.size == 3 }
        compose.awaitText("Older 104")
        assertEquals(
            "Back from the clip, the newest page is read into the list, not in place of it",
            listOf("/api/exports?limit=100", "/api/exports?limit=100&before=-89.0&before_id=old99", "/api/exports?limit=100"),
            pages,
        )
    }

    @Test
    fun aClipStartedHereOfOlderFootageIsListedAndFollowedUntilReady() {
        val vm = open()
        compose.runOnIdle {
            vm.clips.save(vm.session!!.api, "older", ClipRequest("older", "porch", 100, 120, "Last week"))
        }
        compose.awaitText("Last week")
        compose.onNodeWithText("In progress").assertExists()
        compose.onNodeWithContentDescription("Play, Last week").assertDoesNotExist()

        startedMaking = false
        compose.mainClock.advanceTimeBy(EXPORT_POLL_MS)
        compose.awaitMain { compose.onAllNodesWithText("Ready").fetchSemanticsNodes().size == 2 }
        compose.onNodeWithContentDescription("Play, Last week").assertExists()
        compose.awaitMain { "Last week.mp4: OLD" in saved }
        assertEquals("The list was read once; the started clip by its ID", listOf("/api/exports?limit=100"), pages)
    }

    private fun confirmDelete() {
        compose.onNodeWithContentDescription("Delete, Door opens").performClick()
        compose.onNodeWithText("Delete").performClick()
    }

    @Test
    fun anUnavailableProfileLetsTheServerDecideDeletion() {
        val vm = open(role = null)
        compose.runOnIdle { assertEquals(null, vm.controls.adminRole) }
        confirmDelete()
        compose.awaitText("No saved clips")
        assertEquals(1, deletes.size)
    }

    @Test
    fun deletingAMissingClipExplainsAndDropsItsRow() {
        open(deleteCode = 404)
        confirmDelete()
        compose.awaitText("This clip is no longer available.")
        compose.awaitText("No saved clips")
    }

    @Test
    fun deletingAClipInUseExplainsAndKeepsTheRow() {
        open(deleteCode = 400)
        confirmDelete()
        compose.awaitText("This clip is still in use. Try deleting it later.")
        compose.onNodeWithContentDescription("Dismiss").performClick()
        compose.onNodeWithText("This clip is still in use. Try deleting it later.").assertDoesNotExist()
        compose.onNodeWithText("Door opens").assertExists()
    }

    @Test
    fun viewerGetsAPlainExplanationWithoutSendingADelete() {
        open("viewer")
        compose.onNodeWithContentDescription("Delete, Door opens").performClick()
        compose.awaitText("Only an administrator can delete saved clips.")
        assertTrue(deletes.isEmpty())
    }

    @Test
    fun stoppingMidLoadAcrossThreePagesDoesNotFetchTheThirdPageInTheBackground() {
        paged = true
        totalPagedClips = 250
        val hold = CountDownLatch(1).also { holdOlder = it }
        val owner = object : LifecycleOwner {
            val registry = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
            override val lifecycle: Lifecycle get() = registry
        }
        lifecycleOwner = owner
        val vm = open()
        val list = compose.onNode(hasScrollToKeyAction())
        list.performScrollToKey("old99")
        compose.awaitMain(what = "second page request sent") { pages.size == 2 }

        // Stop the screen while page 2 is still in flight, then release the server reply in the background.
        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.CREATED }
        holdOlder = null
        hold.countDown()
        compose.awaitMain(what = "in-flight page 2 cancels cleanly on stop") {
            vm.clips.savedList.older == null
        }
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
        assertEquals("No page may be fetched while stopped in the background", 2, pages.size)

        // Returning to foreground refreshes page 1 and fetches page 2 (still scrolled near row 99),
        // then waits without fetching page 3 against the stale layout.
        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.RESUMED }
        compose.awaitMain(what = "second page loads after returning to foreground") {
            vm.clips.savedList.rows.size == 200 && vm.clips.savedList.older == null
        }
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
        assertTrue("Page 3 must not be fetched before scrolling near row 199: $pages", pages.none { "before=-189.0" in it })

        // Scrolling to the end of page 2 then fetches page 3 normally.
        list.performScrollToKey("old199")
        compose.awaitMain(what = "third page fetched after scrolling near end") {
            vm.clips.savedList.rows.size == 250
        }
        assertTrue("Page 3 starts after row 199: $pages", pages.any { "before=-189.0" in it })
    }

    @Test
    fun serverPermissionChangesLeaveTheClipAndSessionInPlace() {
        open(deleteCode = 403)
        compose.onNodeWithContentDescription("Delete, Door opens").performClick()
        compose.onNodeWithText("Delete").performClick()
        compose.awaitText("Only an administrator can delete saved clips.")
        compose.onNodeWithText("Door opens").assertExists()
        assertEquals(1, deletes.size)
    }
}

/** The clip on the second page that is still being made while [SavedClipsScreenTest.olderMaking]. */
private const val MAKING_OLDER = 102
