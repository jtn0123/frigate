package com.jtn.frigateviewer.ui

import android.Manifest
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.input.ImeAction
import androidx.core.app.ActivityOptionsCompat
import com.jtn.frigateviewer.QueuedServerRule
import com.jtn.frigateviewer.data.ClipRange
import com.jtn.frigateviewer.data.ClipRequest
import com.jtn.frigateviewer.data.ExportInfo
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.MediaFiles
import com.jtn.frigateviewer.data.ReviewItem
import com.jtn.frigateviewer.data.buildHttpClient
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Saving an item's clip through Frigate's exports, and sharing its snapshot, against a fake server only. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class ClipsTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val serverRule = QueuedServerRule()

    @get:Rule val temp = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @After
    fun tearDown() {
        scope.cancel()
    }

    private val reviews = """[{"id": "r1", "camera": "driveway", "start_time": 1700000000.0, "end_time": 1700000020.0,
        "severity": "alert", "thumb_path": "/t.webp", "data": {"objects": ["person"], "detections": ["ev1"], "zones": [], "audio": []}}]"""

    private val clip = byteArrayOf(0, 0, 0, 24, 102, 116, 121, 112)
    private val jpeg = byteArrayOf(-1, -40, -1, -32)

    /** Paths the app asked for, with the method. */
    private val requests = CopyOnWriteArrayList<String>()

    /** Times the export's job was asked about; it finishes on the second. */
    @Volatile private var polls = 0

    private val media = object : MediaFiles {
        override suspend fun savePicture(
            name: String,
            write: suspend (OutputStream) -> Unit,
        ): String = error("Unexpected picture save")

        val saved = CopyOnWriteArrayList<Pair<String, ByteArray>>()

        override suspend fun saveVideo(name: String, write: suspend (OutputStream) -> Unit): String {
            val out = ByteArrayOutputStream()
            write(out)
            saved += name to out.toByteArray()
            return "content://media/video/1"
        }

        override suspend fun shareable(name: String, bytes: ByteArray): String {
            saved += name to bytes
            return "content://files/shared/$name"
        }
    }

    private fun show(
        exportStatus: Int = 202,
        snapshotStatus: Int = 200,
        content: @Composable (AppViewModel) -> Unit = {
            App(it)
        },
    ): AppViewModel {
        val vm = compose.showApp(serverRule.server, temp.root, scope, media = media, content = content) { request ->
            val path = request.url.encodedPath
            requests += "${request.method} $path"
            when {
                path == "/api/fork/app/config" -> json("""{"cameras": {"driveway": {"friendly_name": "Drive way!"}}}""")
                path == "/api/review" -> json(reviews)
                path == "/api/driveway/recordings/coverage" -> {
                    val start = request.url.queryParameter("after")!!.toLong()
                    json("""{"timelines":{"auto":[{"start_time":$start,"end_time":${start + 10},"duration":10000}]}}""")
                }
                path.startsWith("/api/export/") -> json("""{"export_id": "driveway_abc", "status": "queued"}""", code = exportStatus)
                path == "/api/jobs/export/driveway_abc" -> {
                    polls++
                    json("""{"id": "driveway_abc", "status": "${if (polls < 2) "running" else "success"}"}""")
                }
                path == "/api/exports/driveway_abc" -> json(
                    """{"id": "driveway_abc", "camera": "driveway", "name": "x", "in_progress": false,
                    "video_path": "/media/frigate/exports/driveway_abc.mp4"}""",
                )
                path == "/exports/driveway_abc.mp4" -> MockResponse.Builder().body(Buffer().write(clip)).build()
                path == "/api/events/ev1/snapshot.jpg" -> MockResponse.Builder().code(snapshotStatus).body(Buffer().write(jpeg)).build()
                else -> null
            }
        }
        compose.runOnIdle { vm.openEvent(vm.reviewById("r1")!!) }
        return vm
    }

    @Test
    fun savingAClipExportsItWaitsAndSavesTheFile() {
        val vm = show()

        compose.onNodeWithContentDescription("Save clip").performClick()
        compose.onNodeWithText("Save").performClick()
        compose.awaitMain(timeoutMs = 15_000) { vm.clips.states["r1"] is ClipState.Saved }

        assertTrue(requests.contains("POST /api/export/driveway/start/1699999995/end/1700000025"))
        compose.runOnIdle { assertEquals("Listed in Saved Clips", setOf("driveway_abc"), vm.clips.startedExports) }
        val (name, bytes) = media.saved.single()
        assertTrue("Named for the camera and time: $name", name.startsWith("Drive way 20") && name.endsWith(".mp4"))
        assertArrayEquals(clip, bytes)
        compose.onNodeWithText("Saved to Movies/Frigate").assertExists()

        compose.onNodeWithText("Not now").performClick()
        compose.onNodeWithText("Saved clips").performScrollTo().performClick()
        compose.awaitMain { vm.nav.overlays.last() == Overlay.SavedClips() }
        compose.runOnIdle { vm.nav.back() }
        compose.onNodeWithText("Share").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(null, vm.clips.share) }
    }

    @Test
    fun clipTitlesUseShortDaysAndExplicitDurationsWhileKeepingCustomAndUnnamedClips() {
        val clock = Clock.fixed(Instant.parse("2025-07-08T12:00:00Z"), ZoneId.systemDefault())
        val today = LocalDate.now(clock)
        assertEquals("Today", clipDay(today, clock = clock).english())
        assertEquals("Yesterday", clipDay(today.minusDays(1), clock = clock).english())
        // Always choose a day in this year outside Today and Yesterday.
        val older = if (today.monthValue == 1) today.withMonth(10).withDayOfMonth(1) else today.withDayOfYear(1)
        assertTrue(!clipDay(older, clock = clock).english().contains(today.year.toString()))
        val start = today.atStartOfDay(java.time.ZoneId.systemDefault()).toEpochSecond()
        val clip = ExportInfo("clip1", clipName("Porch", start.toDouble()), date = start.toDouble())
        assertEquals(
            "Porch · Today ${formatTime(start.toDouble())} · 45 s",
            clip.displayTitle("Porch", start + 45.0, clock = clock).english(),
        )
        assertEquals(
            "Porch · Today ${formatTime(start.toDouble())} · 1 min 35 s",
            clip.displayTitle("Porch", start + 95.0, clock = clock).english(),
        )
        assertEquals("Delivery", clip.copy(name = "Delivery").displayTitle("Porch").english())
        assertEquals("Porch · Today ${formatClock(start.toDouble())}", clip.copy(name = "").displayTitle("Porch", clock = clock).english())
        assertEquals("Porch · clip1", clip.copy(name = "", date = null).displayTitle("Porch").english())
    }

    @Test
    fun serverRangeUsesTheRecordingInstantOnThePhoneAndKeepsLookalikeNames() {
        val start = Instant.parse("2026-12-07T00:30:00Z")
        val clock = Clock.fixed(start, ZoneId.of("America/Los_Angeles"))
        val stamps = "2026-12-06 16:30:00 2026-12-06 16:31:35"
        val clip = ExportInfo("id", "street $stamps", "street", start.epochSecond.toDouble())
        val time = start.atZone(clock.zone).format(timePatterns().clock)
        for ((camera, prefix) in listOf(
            "street" to "street",
            "front_yard" to "front yard",
            "front yard" to "front yard",
            "back_yard_east" to "back yard east",
        )) {
            val row = clip.copy(camera = camera, name = "$prefix $stamps")
            assertEquals("Street · Today $time · 1 min 35 s", row.displayTitle("Street", clock = clock).english())
        }
        val custom = clip.copy(camera = "front_yard", name = "front_yard $stamps")
        assertEquals(custom.name, custom.displayTitle("Front yard", clock = clock).english())
        val blankCamera = clip.copy(camera = "", name = " $stamps")
        assertEquals(blankCamera.name, blankCamera.displayTitle("Street", clock = clock).english())
        val utc = clock.withZone(ZoneId.of("UTC"))
        val utcTime = start.atZone(utc.zone).format(timePatterns().clock)
        assertEquals("Street · Today $utcTime · 1 min 35 s", clip.displayTitle("Street", clock = utc).english())
        for (name in listOf(
            "Street delivery",
            "another $stamps",
            "street $stamps copy",
            "street  $stamps",
            "street 2026-02-30 16:30:00 2026-02-30 16:31:35",
            "street 2024-12-06 16:30:00 2024-12-06 16:31:35",
            "street 2026-12-06 16:30:01 2026-12-06 16:31:35",
            "street 2026-12-06 16:30:00 2026-12-06 16:30:00",
            "street 2026-12-06 16:31:35 2026-12-06 16:30:00",
            "street 2026-12-06 16:30:00 2099-12-06 16:31:35",
            "street 2026-12-07 15:30:00 2026-12-07 15:31:35",
            "street 2026-12-07 19:30:00 2026-12-07 19:31:35",
        )) {
            assertEquals(name, clip.copy(name = name).displayTitle("Street", clock = clock).english())
        }
    }

    @Test
    fun serverRangeHandlesClockChangesAndHalfHourZones() {
        val la = ZoneId.of("America/Los_Angeles")
        // Fall back crossing: 01:59:30 PDT -> 01:00:30 PST is unambiguously 1 min.
        val fallCrossStart = Instant.parse("2026-11-01T08:59:30Z")
        val fallCrossClock = Clock.fixed(fallCrossStart, la)
        val fallCross = ExportInfo("f1", "street 2026-11-01 01:59:30 2026-11-01 01:00:30", "street", fallCrossStart.epochSecond.toDouble())
        val fallCrossTime = fallCrossStart.atZone(la).format(timePatterns().clock)
        assertEquals("Street · Today $fallCrossTime · 1 min", fallCross.displayTitle("Street", clock = fallCrossClock).english())

        // Fall back inside the repeated hour: 01:05:00 -> 01:15:00 could be 10 min or 70 min, so omit length.
        val fallOverlapStart = Instant.parse("2026-11-01T08:05:00Z")
        val fallOverlapClock = Clock.fixed(fallOverlapStart, la)
        val fallOverlap =
            ExportInfo("f2", "street 2026-11-01 01:05:00 2026-11-01 01:15:00", "street", fallOverlapStart.epochSecond.toDouble())
        val fallOverlapTime = fallOverlapStart.atZone(la).format(timePatterns().clock)
        assertEquals("Street · Today $fallOverlapTime", fallOverlap.displayTitle("Street", clock = fallOverlapClock).english())

        // Spring forward: 01:59:30 PST -> 03:00:30 PDT could be 1 min or 61 min across -08:00 zones, so omit length.
        val springStart = Instant.parse("2026-03-08T09:59:30Z")
        val springClock = Clock.fixed(springStart, la)
        val spring = ExportInfo("s1", "street 2026-03-08 01:59:30 2026-03-08 03:00:30", "street", springStart.epochSecond.toDouble())
        val springTime = springStart.atZone(la).format(timePatterns().clock)
        assertEquals("Street · Today $springTime", spring.displayTitle("Street", clock = springClock).english())

        // Half-hour zone (India, UTC+05:30): 22:00:00 -> 22:01:35 IST equals 16:30:00 UTC.
        val istStart = Instant.parse("2026-12-06T16:30:00Z")
        val istClock = Clock.fixed(istStart, ZoneId.of("Asia/Kolkata"))
        val ist = ExportInfo("i1", "street 2026-12-06 22:00:00 2026-12-06 22:01:35", "street", istStart.epochSecond.toDouble())
        val istTime = istStart.atZone(istClock.zone).format(timePatterns().clock)
        assertEquals("Street · Today $istTime · 1 min 35 s", ist.displayTitle("Street", clock = istClock).english())
    }

    @Test
    fun aFinishedDownloadShowsOneNoticeWithoutNotificationPermissionOrOnRestoration() = runTest {
        val jobs = FakeJobs()
        var savedUri: String? = "content://media/video/9"
        val indexedMedia = object : MediaFiles by media {
            override suspend fun savedExport(key: String): String? = savedUri
        }
        val clips = Clips(this, {}, indexedMedia, jobs)
        val restored = ExportInfo("restored")
        clips.refreshPhoneCopy(api, restored)
        assertEquals(ClipState.Saved("content://media/video/9"), clips.states[restored.downloadKey])
        assertNull("Restoring a phone copy on reopen sets no notice", clips.notice)

        savedUri = null
        val row = ExportInfo("id")
        clips.download(api, row, sharing = false)
        jobs.states.emit(ClipState.Saved("content://media/video/1"))
        testScheduler.runCurrent()
        assertEquals("Saved to Movies/Frigate", clips.notice?.english())
        clips.noticeShown()
        clips.download(api, row, sharing = true)
        assertEquals("content://media/video/1", clips.share?.uri)
        assertNull(clips.notice)
        assertEquals(1, jobs.requests.size)
    }

    @Test
    fun savedClipDownloadNeverPromptsForNotificationPermission() {
        var prompts = 0
        val registry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(
                requestCode: Int,
                contract: ActivityResultContract<I, O>,
                input: I,
                options: ActivityOptionsCompat?,
            ) {
                prompts++
                dispatchResult(requestCode, false)
            }
        }
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = registry
        }
        val export =
            """{"id":"clip1","name":"Door opens","camera":"driveway","date":1700000000,""" +
                """"video_path":"/media/frigate/exports/clip1.mp4"}"""
        val vm = compose.showApp(
            serverRule.server,
            temp.root,
            scope,
            media = media,
            waitForReviews = false,
            content = { model -> CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) { App(model) } },
        ) { request ->
            when (request.url.encodedPath) {
                "/api/exports" -> json("[$export]")
                "/api/exports/clip1" -> json(export)
                "/exports/clip1.mp4" -> MockResponse.Builder().body(Buffer().write(clip)).build()
                else -> null
            }
        }
        compose.runOnIdle { vm.nav.push(Overlay.SavedClips()) }
        compose.awaitText("Door opens")
        compose.onNodeWithContentDescription("Download to phone, Door opens").performClick()
        compose.awaitText("Saved to Movies/Frigate")
        compose.onNodeWithText("Saved to Movies/Frigate").assertExists()
        compose.onNodeWithContentDescription("Dismiss").assertExists()
        compose.onNodeWithText("Show clip notifications?").assertDoesNotExist()
        assertEquals(0, prompts)
    }

    @Test
    fun eventPresetsAndFineAdjustmentSubmitTheChosenSeconds() {
        val vm = show()
        compose.onNodeWithContentDescription("Save clip").performClick()
        compose.onNodeWithText("Start").assert(SemanticsMatcher.expectValue(SemanticsProperties.ImeAction, ImeAction.Next))
        compose.onNodeWithText("End").assert(SemanticsMatcher.expectValue(SemanticsProperties.ImeAction, ImeAction.Done))
        compose.onNodeWithContentDescription("Start 1 minute earlier").performScrollTo().performClick()
        compose.onNodeWithContentDescription("End 5 minutes later").performScrollTo().performClick()
        compose.onNodeWithText("End").performTextReplacement("302")
        compose.onNodeWithText("Clip length 6 min 22 s").assertExists()
        compose.onNodeWithText("Save").performClick()
        compose.awaitMain(timeoutMs = 15_000) { vm.clips.states["r1"] is ClipState.Saved }
        assertTrue(requests.contains("POST /api/export/driveway/start/1699999940/end/1700000322"))
    }

    @Test
    fun anOverlongRangeAnnouncesTheErrorAndBlocksSave() {
        show()
        compose.onNodeWithContentDescription("Save clip").performClick()
        val end = compose.onNodeWithText("End")
        end.performTextReplacement("3600")
        end.assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Error))
        compose.onNodeWithText("Choose a clip of 1 hour or less.")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        compose.onNodeWithText("Save").assertIsNotEnabled()
        assertTrue(requests.none { it.startsWith("POST /api/export/") })
        end.performTextReplacement("30")
        compose.onNodeWithText("Save").assertIsEnabled()
    }

    @Test
    fun anOngoingEventDefaultsToRecordedFootage() {
        var cut: ClipRange? = null
        compose.setContent { ClipRangeDialog(500, 600, 600, ongoing = true, onDismiss = {}) { cut = it } }
        compose.onNodeWithText("30 seconds ago", substring = true).assertExists()
        compose.onNodeWithText("Save").performClick()
        assertEquals(ClipRange(495, 570), cut)
    }

    @Test
    fun aPhoneBehindTheServerKeepsTheWholeCompletedEventAndItsPadding() {
        var cut: ClipRange? = null
        val ticks = mutableListOf<HapticFeedbackType>()
        val haptics = object : HapticFeedback {
            override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {
                ticks += hapticFeedbackType
            }
        }
        compose.setContent {
            CompositionLocalProvider(LocalHapticFeedback provides haptics) {
                ClipRangeForm(500, 600, 490, onDismiss = {}) { cut = it }
            }
        }
        compose.onNodeWithText("Save").performClick()
        assertEquals(ClipRange(495, 605), cut)
        assertEquals(listOf(HapticFeedbackType.SegmentTick), ticks)
    }

    @Test
    fun timelineSavesAroundItsCurrentPosition() {
        val vm = show { model -> CompositionLocalProvider(LocalClock provides { FIXED_TEST_NOW_MS }) { App(model) } }
        val at = FIXED_TEST_NOW_SEC - 900
        compose.runOnIdle { vm.nav.push(Overlay.Timeline("driveway", at)) }
        compose.awaitMain { compose.onAllNodes(hasContentDescription("Save clip") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Save clip").performClick()
        compose.onNodeWithContentDescription("Start 30 seconds earlier").performScrollTo().performClick()
        compose.onNodeWithContentDescription("End 1 minute later").performScrollTo().performClick()
        compose.onNodeWithText("Save").performClick()
        assertEquals("timeline/driveway", timelineClipKey("driveway"))
        compose.awaitMain(timeoutMs = 15_000) { vm.clips.states[timelineClipKey("driveway")] is ClipState.Saved }
        assertEquals(
            listOf("POST /api/export/driveway/start/${at - 30}/end/${at + 60}"),
            requests.filter {
                it.startsWith("POST /api/export/")
            },
        )
    }

    @Test
    fun firstClipSaveAsksOnceAndDenialStillShowsEachSavedFile() {
        var prompts = 0
        val registry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(
                requestCode: Int,
                contract: ActivityResultContract<I, O>,
                input: I,
                options: ActivityOptionsCompat?,
            ) {
                assertEquals(Manifest.permission.POST_NOTIFICATIONS, input)
                prompts++
                dispatchResult(requestCode, false)
            }
        }
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = registry
        }
        val vm = show { model -> CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) { App(model) } }
        assertEquals(0, prompts)
        repeat(2) { index ->
            compose.onNodeWithContentDescription("Save clip").performClick()
            compose.onNodeWithText("Save").performClick()
            compose.awaitMain(timeoutMs = 15_000) { media.saved.size == index + 1 && vm.clips.states["r1"] is ClipState.Saved }
            compose.onNodeWithText("Saved to Movies/Frigate").assertExists()
            if (index == 0) {
                compose.onNodeWithText("Show clip notifications?").assertExists()
                assertEquals(0, prompts)
                compose.onNodeWithText("Continue").performClick()
            }
            assertEquals(1, prompts)
        }
    }

    @Test
    fun aRefusedExportSaysSo() {
        val vm = show(exportStatus = 400)

        compose.onNodeWithContentDescription("Save clip").performClick()
        compose.onNodeWithText("Save").performClick()
        compose.awaitMain { vm.clips.states["r1"] is ClipState.Failed }

        compose.onNodeWithText("Could not save the clip. No recordings for this time range.").assertExists()
        assertTrue("Nothing saved", media.saved.isEmpty())
    }

    @Test
    fun sharingASnapshotUsesTheTrackedObjectsSnapshot() {
        show()

        compose.onNodeWithContentDescription("Share snapshot").performClick()
        compose.awaitMain { media.saved.isNotEmpty() }

        assertArrayEquals(jpeg, media.saved.single().second)
        assertTrue(media.saved.single().first.endsWith(".jpg"))
    }

    @Test
    fun aFailedShareKeepsItsNoticeUntilTheSnackbarIsDismissed() {
        val vm = show(snapshotStatus = 500)
        compose.onNodeWithContentDescription("Share snapshot").performClick()
        val message = "Could not get the snapshot (The server reported HTTP error 500)"
        compose.awaitText(message)
        compose.mainClock.advanceTimeBy(1_000)
        compose.onNodeWithText(message).assertExists()
        compose.runOnIdle { assertEquals(message, vm.clips.notice?.english()) }

        compose.onNodeWithContentDescription("Dismiss").performClick()
        compose.awaitMain { vm.clips.notice == null }
        compose.onNodeWithText(message).assertDoesNotExist()
    }

    @Test
    fun aDoubleTapSharesTheSnapshotOnce() = runTest {
        serverRule.server.enqueue(MockResponse.Builder().body(Buffer().write(jpeg)).build())
        val api = FrigateApi(buildHttpClient(null, pin = null), serverRule.server.url("/").toString())
        val clips = Clips(this, onSessionLost = {}, media)
        val item = ReviewItem(id = "r1", camera = "driveway", startTime = 1.0, endTime = 2.0, severity = "alert", thumbPath = "/t.webp")

        val first = clips.shareSnapshot(api, item, "Driveway")
        assertNull("The second tap waits for the first", clips.shareSnapshot(api, item, "Driveway"))
        assertEquals(setOf("r1"), clips.sharingSnapshots)
        first!!.join()

        assertEquals(1, serverRule.server.requestCount)
        assertEquals(1, media.saved.size)
        assertTrue(clips.sharingSnapshots.isEmpty())
        assertEquals("image/jpeg", clips.share?.mime)
    }

    @Test
    fun resetCancelsTheActiveDownloadBeforeItCanSaveOrShare() = runTest {
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val jobs = object : ClipJobs {
            override fun save(
                api: FrigateApi,
                request: ClipRequest,
                onExport: (String) -> Unit,
            ) = flow<ClipState?> {
                assertEquals("old_session", request.existingExportId)
                assertTrue(request.sharing)
                started.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    cancelled.complete(Unit)
                }
            }

            override fun cancelAll() = Unit
        }
        val clips = Clips(this, {}, media, jobs)
        val export = ExportInfo("old_session")
        clips.download(api, export, sharing = true)
        testScheduler.runCurrent()
        assertTrue(started.isCompleted)
        clips.reset()
        testScheduler.runCurrent()
        assertTrue(cancelled.isCompleted)
        assertTrue(clips.states.isEmpty())
        assertNull(clips.share)
    }

    /** Background jobs advanced by the test. */
    private class FakeJobs : ClipJobs {
        var states = MutableSharedFlow<ClipState?>(replay = 8)
        val requests = CopyOnWriteArrayList<ClipRequest>()
        var cancelled = 0

        /** The export each save reports once it starts, if any. */
        var export: String? = null

        override fun save(api: FrigateApi, request: ClipRequest, onExport: (String) -> Unit): Flow<ClipState?> {
            requests += request
            return states.transformWhile {
                export?.let(onExport)
                emit(it)
                it == ClipState.Preparing || it == ClipState.Downloading
            }
        }

        override fun cancelAll() {
            cancelled++
        }
    }

    private val item =
        ReviewItem(id = "r1", camera = "driveway", startTime = 100.0, endTime = 120.0, severity = "alert", thumbPath = "/t.webp")
    private val api get() = FrigateApi(buildHttpClient(null, pin = null), serverRule.server.url("/").toString())

    @Test
    fun aClipSavedInTheBackgroundIsFollowedWithoutInterruptingTheSave() = runTest {
        val jobs = FakeJobs()
        val clips = Clips(backgroundScope, onSessionLost = {}, media, jobs)

        clips.save(api, item, "Driveway")
        testScheduler.runCurrent()
        assertEquals(ClipRequest("r1", "driveway", 95, 125, clipName("Driveway", 100.0), cameraLabel = "Driveway"), jobs.requests.single())
        assertNull("A second tap waits for the first", clips.save(api, item, "Driveway"))

        jobs.states.emit(ClipState.Downloading)
        jobs.states.emit(ClipState.Saved("content://media/video/9"))
        testScheduler.runCurrent()
        assertEquals(ClipState.Saved("content://media/video/9"), clips.states["r1"])

        clips.save(api, item, "Driveway")
        testScheduler.runCurrent()
        assertEquals(2, jobs.requests.size)
    }

    @Test
    fun anOngoingEventCanSaveAnExplicitCutEndingInThePast() = runTest {
        val jobs = FakeJobs()
        val clips = Clips(backgroundScope, onSessionLost = {}, media, jobs)
        val ongoing = item.copy(endTime = null)
        assertNull(clips.save(api, ongoing, "Driveway"))
        clips.save(api, ongoing, "Driveway", ClipRange(70, 115))
        testScheduler.runCurrent()
        val expected = ClipRequest("r1/70/115", "driveway", 70, 115, clipName("Driveway", ClipRange(70, 115)), cameraLabel = "Driveway")
        assertEquals(expected, jobs.requests.single())
        assertNotEquals(jobs.requests.single().name, clipName("Driveway", ClipRange(70, 116)))
    }

    @Test
    fun aJobThatEndsTheSessionSignsOutAndCancelledWorkLeavesNoState() = runTest {
        val lost = CopyOnWriteArrayList<UiText?>()
        val jobs = FakeJobs()
        val clips = Clips(backgroundScope, onSessionLost = { lost += it }, media, jobs)

        clips.save(api, item, "Driveway")
        jobs.states.emit(ClipState.Failed(Failure.SessionExpired))
        testScheduler.runCurrent()
        assertTrue(clips.states["r1"] is ClipState.Failed)
        assertEquals(listOf<UiText?>(null), lost)

        jobs.states = MutableSharedFlow(replay = 8)
        clips.save(api, item, "Driveway")
        jobs.states.emit(null)
        testScheduler.runCurrent()
        assertNull(clips.states["r1"])

        clips.reset()
        assertEquals(1, jobs.cancelled)
    }

    @Test
    fun theExportsClipsAreMadeFromAreKeptForSavedClipsUntilTheSessionEnds() = runTest {
        val jobs = FakeJobs()
        val clips = Clips(backgroundScope, onSessionLost = {}, media, jobs)
        jobs.export = "driveway_older"

        clips.save(api, item, "Driveway")
        jobs.states.emit(ClipState.Preparing)
        jobs.states.emit(ClipState.Downloading)
        testScheduler.runCurrent()
        assertEquals("Reported again, kept once", setOf("driveway_older"), clips.startedExports)

        clips.reset()
        assertTrue(clips.startedExports.isEmpty())
    }

    @Test
    fun namesAreSafeForFiles() {
        assertEquals("Camera", clipName("!!", 0.0).substringBefore(' '))
        assertTrue(clipName("Front/Door", 0.0).startsWith("FrontDoor "))
    }
}
