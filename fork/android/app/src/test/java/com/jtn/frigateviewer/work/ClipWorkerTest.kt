package com.jtn.frigateviewer.work

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.workDataOf
import com.jtn.frigateviewer.AppContainer
import com.jtn.frigateviewer.FrigateApp
import com.jtn.frigateviewer.data.AppIssue
import com.jtn.frigateviewer.data.ClipRequest
import com.jtn.frigateviewer.data.ExportIssue
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.MediaFiles
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.buildHttpClient
import com.jtn.frigateviewer.data.neverSent
import com.jtn.frigateviewer.ui.ClipState
import com.jtn.frigateviewer.ui.json
import com.jtn.frigateviewer.ui.testSettingsStore
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import mockwebserver3.junit4.MockWebServerRule
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/** Saving a clip in the background with WorkManager, against a fake Frigate. */
@RunWith(RobolectricTestRunner::class)
class ClipWorkerTest {
    @get:Rule val serverRule = MockWebServerRule()

    @get:Rule val temp = TemporaryFolder()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val clip = byteArrayOf(0, 0, 0, 24, 102, 116, 121, 112)
    private val request = ClipRequest("r1", "driveway", 1_699_999_995, 1_700_000_025, "Driveway 2023-11-14 22.13.20")

    /** Paths asked for, with the method. */
    private val asked = CopyOnWriteArrayList<String>()

    /** What the export's job says. */
    @Volatile private var job = """{"status": "success"}"""

    @Volatile private var startCode = 202

    @Volatile private var queueFull = false

    @Volatile private var otherJob = "{}"

    @Volatile private var cutStartReply = false

    @Volatile private var exportsList = "[]"

    @Volatile private var missingInfo = false

    @Volatile private var cutDownload = false

    @Volatile private var downloadCode = 200

    @Volatile private var expiredId: String? = null

    @Volatile private var expiredCode = 404

    private val saved = CopyOnWriteArrayList<Pair<String, ByteArray>>()
    private val savedKeys = CopyOnWriteArrayList<String>()

    @Volatile private var existingPhoneCopy: String? = null

    private val media = object : MediaFiles {
        override suspend fun savedExport(key: String): String? = existingPhoneCopy

        override suspend fun saveExport(key: String, name: String, write: suspend (OutputStream) -> Unit): String {
            savedKeys += key
            return saveVideo(name, write)
        }

        override suspend fun savePicture(
            name: String,
            write: suspend (OutputStream) -> Unit,
        ): String = error("Unexpected picture save")

        override suspend fun saveVideo(name: String, write: suspend (OutputStream) -> Unit): String {
            val out = ByteArrayOutputStream()
            write(out)
            saved += name to out.toByteArray()
            return "content://media/external/video/media/7"
        }

        override suspend fun shareable(name: String, bytes: ByteArray): String = error("Not shared here")
    }

    @Before
    fun setUp() {
        serverRule.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                asked += "${request.method} $path"
                return when {
                    path.startsWith("/api/export/") && cutStartReply -> MockResponse.Builder()
                        .onResponseStart(mockwebserver3.SocketEffect.ShutdownConnection).build()
                    path.startsWith("/api/export/") && queueFull -> MockResponse.Builder().code(503)
                        .addHeader("Content-Type", "application/json")
                        .body("""{"success":false,"message":"Export queue is full. Try again once current exports finish."}""").build()
                    path.startsWith("/api/export/") -> json("""{"export_id": "driveway_abc", "status": "queued"}""", code = startCode)
                    path == "/api/jobs/export/same_start" -> json(otherJob)
                    path == "/api/jobs/export/$expiredId" || path == "/api/exports/$expiredId" -> json("{}", code = expiredCode)
                    path == "/api/exports" -> json(exportsList)
                    path.startsWith("/api/exports/") && missingInfo -> json("{}", code = 404)
                    path.startsWith("/api/jobs/export/") -> json(job)
                    path == "/exports/expired.mp4" -> json("{}", code = 404)
                    path.startsWith("/api/exports/") -> json(
                        """{"id": "${path.substringAfterLast('/')}", "in_progress": false,
                        "video_path": "/media/frigate/exports/${path.substringAfterLast('/')}.mp4"}""",
                    )
                    path.startsWith("/exports/") -> MockResponse.Builder().code(downloadCode).body(Buffer().write(clip))
                        .apply { if (cutDownload) onResponseBody(mockwebserver3.SocketEffect.ShutdownConnection) }.build()
                    else -> json("{}", code = 404)
                }
            }
        }
        val store = testSettingsStore(File(temp.root, "server.preferences_pb"), scope)
        runBlocking { store.save(ServerSettings(baseUrl = serverRule.server.url("/").toString())) }
        ApplicationProvider.getApplicationContext<FrigateApp>().container = AppContainer(store, media, { null }, {})
    }

    @After
    fun tearDown() {
        scope.cancel()
        // The test WorkManager's database, for the tests that made one.
        if (::manager.isInitialized) WorkManagerTestInitHelper.closeWorkDatabase()
    }

    private fun allowNotifications() {
        shadowOf(context as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun worker(id: UUID = UUID.randomUUID(), attempt: Int = 0, cut: ClipRequest = request) =
        TestListenableWorkerBuilder<ClipWorker>(context).setRunAttemptCount(attempt).setId(id).setInputData(cut.toData()).build()

    /** The notification posted for the item, as its text. */
    private fun posted(): List<String> = shadowOf(context.getSystemService(NotificationManager::class.java)).allNotifications
        .map { it.extras.getCharSequence("android.text").toString() }

    @Test
    fun untrustedCleartextRouteSkipsClipRequestsWithoutAnExpiryNotice() = runBlocking {
        val store = ApplicationProvider.getApplicationContext<FrigateApp>().container.settingsStore
        store.update { it.copy(token = "saved", trustedNetworks = setOf("home")) }
        store.routes = com.jtn.frigateviewer.data.CleartextRoutes { com.jtn.frigateviewer.data.HttpPath("away") }
        allowNotifications()
        assertEquals(ListenableWorker.Result.retry(), worker().doWork())
        assertTrue(asked.isEmpty())
        assertTrue(posted().isEmpty())
    }

    @Test
    fun aSavedClipIsNotifiedAndItsUriGivenToTheScreens() {
        allowNotifications()

        val result = runBlocking { worker().doWork() }

        val output = workDataOf(ClipWorker.KEY_URI to "content://media/external/video/media/7", ClipWorker.KEY_EXPORT to "driveway_abc")
        assertEquals(ListenableWorker.Result.success(output), result)
        assertEquals("${request.name}.mp4", saved.single().first)
        assertArrayEquals(clip, saved.single().second)
        assertTrue(asked.contains("POST /api/export/driveway/start/1699999995/end/1700000025"))
        assertEquals(listOf("Saved to Movies/Frigate. Tap to play."), posted())
    }

    @Test
    fun aClipThatCouldNotBeMadeIsNotifiedWithTheServersReason() {
        allowNotifications()
        job = """{"status": "failed", "error_message": "No recordings found"}"""

        val result = runBlocking { worker().doWork() }

        assertTrue(result is ListenableWorker.Result.Failure)
        val failure = failureOf((result as ListenableWorker.Result.Failure).outputData)
        assertEquals(Failure.Export(ExportIssue.FAILED, "No recordings found"), failure)
        assertEquals(listOf("Could not save the clip. No recordings found."), posted())
        assertTrue("Nothing saved", saved.isEmpty())
    }

    @Test
    fun notificationsExplainAnEmptyRangeWithoutShowingTheRequestPath() = runBlocking {
        allowNotifications()
        startCode = 400
        assertTrue(worker().doWork() is ListenableWorker.Result.Failure)
        assertEquals(listOf("Could not save the clip. No recordings for this time range."), posted())
    }

    @Test
    fun notificationsHideUrlsInsideJobErrors() = runBlocking {
        allowNotifications()
        job = """{"status":"failed","error_message":"Could not read https://server/path?token=example"}"""
        assertTrue(worker().doWork() is ListenableWorker.Result.Failure)
        assertEquals(listOf("Could not save the clip. The server could not make the clip."), posted())
    }

    @Test
    fun withoutThePermissionTheClipStillSavesQuietly() {
        val result = runBlocking { worker().doWork() }

        assertTrue(result is ListenableWorker.Result.Success)
        assertEquals(1, saved.size)
        assertEquals("Nothing posted without the permission", emptyList<String>(), posted())
    }

    @Test
    fun workStartedAgainWaitsForTheExportItStarted() {
        val id = UUID.randomUUID()
        context.getSharedPreferences(ClipWorker.EXPORTS, Context.MODE_PRIVATE).edit().putString(id.toString(), "driveway_earlier").commit()

        val result = runBlocking { worker(id).doWork() }

        assertEquals("driveway_earlier", (result as ListenableWorker.Result.Success).outputData.getString(ClipWorker.KEY_EXPORT))
        assertTrue("No second export: $asked", asked.none { it.startsWith("POST /api/export/") })
        assertTrue(asked.contains("GET /api/jobs/export/driveway_earlier"))
        assertFalse("Forgotten once done", context.getSharedPreferences(ClipWorker.EXPORTS, Context.MODE_PRIVATE).contains(id.toString()))
    }

    @Test
    fun aRejectedQueueRetriesTheSameCutWithoutLookingForANonexistentExport() = runBlocking {
        val id = UUID.randomUUID()
        queueFull = true
        assertEquals(ListenableWorker.Result.retry(), worker(id).doWork())
        queueFull = false
        assertTrue(worker(id, 1).doWork() is ListenableWorker.Result.Success)
        assertEquals(2, asked.count { it.startsWith("POST ") })
        assertFalse("GET /api/exports" in asked)
        assertArrayEquals(clip, saved.single().second)
    }

    @Test
    fun anUnexplainedServiceUnavailableKeepsTheAmbiguityGuard() = runBlocking {
        val id = UUID.randomUUID()
        startCode = 503
        assertEquals(ListenableWorker.Result.retry(), worker(id).doWork())
        assertTrue(worker(id, 1).doWork() is ListenableWorker.Result.Failure)
        assertEquals(1, asked.count { it.startsWith("POST ") })
    }

    @Test
    fun existingDownloadSurvivesItsScreenAndNeverCreatesAnExport() {
        val jobs = useWorkManager()
        val following = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val existing = request.copy(itemId = "export/old", existingExportId = "old")
        following.launch { jobs.save(api, existing).collect {} }
        val work = enqueued(existing.itemId)
        following.cancel()
        connect(work)
        val done = runBlocking { withTimeout(TIMEOUT_MS) { manager.getWorkInfoByIdFlow(work.id).first { it?.state?.isFinished == true } } }
        assertEquals(WorkInfo.State.SUCCEEDED, done?.state)
        assertEquals(listOf("Saved to Movies/Frigate. Tap to play."), posted())
        assertEquals(listOf("GET /api/exports/old", "GET /exports/old.mp4"), asked.filter { it.contains("export") })
        assertArrayEquals(clip, saved.single().second)
    }

    @Test
    fun existingDownloadReusesAnExistingPhoneCopyWithoutHittingTheServer() = runBlocking {
        val uri = "content://media/external/video/media/42"
        existingPhoneCopy = uri
        val existing = ClipRequest(
            "export/street_rxvyt3",
            "street",
            1_796_603_400L,
            0,
            "street 2026-12-06 16:30:00 2026-12-06 16:31:35",
            existingExportId = "street_rxvyt3",
            cameraLabel = "Street",
        )
        val result = worker(cut = existing).doWork() as ListenableWorker.Result.Success
        assertEquals(uri, result.outputData.getString(ClipWorker.KEY_URI))
        assertTrue("Server is not contacted when the copy is already on the phone: $asked", asked.isEmpty())
        assertTrue("No duplicate file is written", saved.isEmpty())
        assertTrue("Quiet when notification permission is not granted", posted().isEmpty())
    }

    @Test
    fun existingDownloadRecordsItsExportKeyAndFormatsServerNamedNotification() = runBlocking {
        allowNotifications()
        val existing = ClipRequest(
            "export/street_rxvyt3",
            "street",
            1_796_603_400L,
            0,
            "street 2026-12-06 16:30:00 2026-12-06 16:31:35",
            existingExportId = "street_rxvyt3",
            cameraLabel = "Street",
        )
        assertTrue(worker(cut = existing).doWork() is ListenableWorker.Result.Success)
        assertEquals(listOf("${serverRule.server.url("/")}api/exports/street_rxvyt3"), savedKeys)
        val notification = shadowOf(context.getSystemService(NotificationManager::class.java)).allNotifications.single()
        val title = notification.extras.getCharSequence("android.title").toString()
        val patterns = com.jtn.frigateviewer.ui.timePatterns(android.text.format.DateFormat.is24HourFormat(context))
        val at = java.time.Instant.ofEpochSecond(1_796_603_400L).atZone(java.time.ZoneId.systemDefault())
        val day = com.jtn.frigateviewer.ui.clipDay(at.toLocalDate(), patterns, relative = false).resolve(context.resources)
        assertEquals("$day ${at.format(patterns.clock)} · 1 min 35 s · Street", title)
        assertEquals(listOf("Saved to Movies/Frigate. Tap to play."), posted())
    }

    @Test
    fun saveAndShareKeepsProgressWithoutPostingAResult() = runBlocking {
        allowNotifications()
        val share = request.copy(existingExportId = "old", sharing = true)
        val work = worker(cut = share)
        val progress = work.getForegroundInfo().notification
        assertEquals(ClipNotifications.CHANNEL, progress.channelId)
        assertEquals(context.getString(com.jtn.frigateviewer.R.string.clip_saving), progress.extras.getCharSequence("android.text"))
        assertTrue(work.doWork() is ListenableWorker.Result.Success)
        downloadCode = 410
        assertTrue(worker(cut = share).doWork() is ListenableWorker.Result.Failure)
        assertTrue(posted().isEmpty())
    }

    @Test
    fun missingExistingMetadataAndFilesShowUnavailableForBothGoneStatuses() = runBlocking {
        allowNotifications()
        val existing = request.copy(existingExportId = "old")
        for (code in listOf(404, 410)) {
            for (missingMetadata in listOf(true, false)) {
                expiredId = if (missingMetadata) "old" else null
                expiredCode = code
                downloadCode = code
                val result = worker(cut = existing).doWork() as ListenableWorker.Result.Failure
                assertEquals(Failure.Export(ExportIssue.UNAVAILABLE), failureOf(result.outputData))
                assertEquals(listOf("Could not save the clip. This clip is no longer available."), posted())
            }
        }
        assertTrue(asked.none { it.startsWith("POST ") })
    }

    @Test
    fun existingDownloadRetriesTheOriginalIdAndAnExpiredFileIsNeverRecreated() = runBlocking {
        val request = request.copy(existingExportId = "old")
        val id = UUID.randomUUID()
        cutDownload = true
        assertEquals(ListenableWorker.Result.retry(), worker(id, cut = request).doWork())
        cutDownload = false
        expiredId = "old"
        assertTrue(worker(id, 1, request).doWork() is ListenableWorker.Result.Failure)
        assertTrue(asked.none { it.startsWith("POST ") })
        assertTrue(saved.isEmpty())
    }

    @Test
    fun aLostPostReplyRecoversTheMatchingRecorderJobWithoutPostingAgain() = runBlocking {
        val id = UUID.randomUUID()
        cutStartReply = true
        assertEquals(ListenableWorker.Result.retry(), worker(id).doWork())
        exportsList = """[{"id":"driveway_abc","name":"${request.name}","camera":"driveway","date":${request.start}}]"""
        job = """{"status":"success","request_start_time":${request.start},"request_end_time":${request.end}}"""
        assertTrue(worker(id, 1).doWork() is ListenableWorker.Result.Success)
        assertEquals(1, asked.count { it.startsWith("POST ") })
        assertTrue("GET /api/exports" in asked)
        assertArrayEquals(clip, saved.single().second)
    }

    @Test
    fun aLostCustomPostWithAnOlderSameNameAndStartRecoversOnlyItsOwnEnd() = runBlocking {
        val cut = request.copy(itemId = "r1/1000/1270", start = 1000, end = 1270, name = "Earlier cut")
        val id = UUID.randomUUID()
        cutStartReply = true
        assertEquals(ListenableWorker.Result.retry(), worker(id, cut = cut).doWork())
        val fields = """"camera":"driveway","name":"Earlier cut","date":1000"""
        exportsList = """[{"id":"same_start",$fields},{"id":"driveway_abc",$fields}]"""
        otherJob = """{"status":"success","request_start_time":1000,"request_end_time":1200}"""
        job = """{"status":"success","request_start_time":1000,"request_end_time":1270}"""
        assertTrue(worker(id, 1, cut).doWork() is ListenableWorker.Result.Success)
        assertEquals(listOf("POST /api/export/driveway/start/1000/end/1270"), asked.filter { it.startsWith("POST ") })
        assertEquals(listOf("GET /exports/driveway_abc.mp4"), asked.filter { it.startsWith("GET /exports/") })
        assertArrayEquals(clip, saved.single().second)
    }

    @Test
    fun anUnconfirmedOrAmbiguousStartNeverPostsAnotherExport() = runBlocking {
        val candidate = """{"id":"driveway_abc","name":"${request.name}","camera":"driveway","date":${request.start}}"""
        job = """{"status":"success","request_start_time":${request.start},"request_end_time":${request.end + 1}}"""
        for (list in listOf("[]", "[$candidate]", "[$candidate,$candidate]")) {
            exportsList = list
            val id = UUID.randomUUID()
            // An earlier attempt asked for the export and never heard back.
            context.getSharedPreferences(ClipWorker.EXPORTS, Context.MODE_PRIVATE).edit().putBoolean("$id.posting", true).commit()
            assertTrue(worker(id, attempt = 1).doWork() is ListenableWorker.Result.Failure)
        }
        assertTrue(saved.isEmpty())
        assertTrue(asked.none { it.startsWith("POST ") })
    }

    @Test
    fun aRetryWhoseEarlierAttemptNeverAskedForTheExportStartsOne() = runBlocking {
        // The first attempt failed before its request reached the server, such as while the tunnel came up.
        assertTrue(worker(attempt = 1).doWork() is ListenableWorker.Result.Success)
        assertEquals(1, asked.count { it.startsWith("POST /api/export/") })
        assertTrue("GET /api/exports" !in asked)
        assertArrayEquals(clip, saved.single().second)
    }

    @Test
    fun onlyAFailureBeforeSendingCountsAsNeverSent() {
        assertTrue(java.io.IOException("wrapped", java.net.ConnectException("refused")).neverSent())
        assertTrue(java.net.UnknownHostException("nvr").neverSent())
        assertFalse(java.net.SocketTimeoutException("read").neverSent())
        assertFalse(java.io.EOFException("cut").neverSent())
    }

    @Test
    fun aFreshExportThatDisappearsDuringPollingOrDownloadIsNeverReplaced() = runBlocking {
        for (goneDuringPoll in listOf(true, false)) {
            missingInfo = goneDuringPoll
            downloadCode = 404
            asked.clear()
            assertTrue(worker().doWork() is ListenableWorker.Result.Failure)
            assertEquals(1, asked.count { it.startsWith("POST ") })
            assertEquals(!goneDuringPoll, "GET /exports/driveway_abc.mp4" in asked)
        }
        assertTrue(saved.isEmpty())
    }

    @Test
    fun interruptedDownloadRetriesTheSameExportWithoutPostingAFailure() = runBlocking {
        allowNotifications()
        val cut = request.copy(itemId = "r1/1699999900/1700000300", start = 1_699_999_900, end = 1_700_000_300)
        val id = UUID.randomUUID()
        cutDownload = true
        assertEquals(ListenableWorker.Result.retry(), worker(id, cut = cut).doWork())
        assertTrue(posted().isEmpty())
        assertTrue(saved.isEmpty())
        cutDownload = false
        assertTrue(worker(id, 1, cut).doWork() is ListenableWorker.Result.Success)
        assertTrue(asked.contains("POST /api/export/driveway/start/1699999900/end/1700000300"))
        assertEquals(1, asked.count { it.startsWith("POST ") })
        assertEquals(2, asked.count { it == "GET /api/jobs/export/driveway_abc" })
        assertEquals(1, saved.size)
        assertEquals(listOf("Saved to Movies/Frigate. Tap to play."), posted())
    }

    @Test
    fun aCheckpointWhoseDownloadIsGoneGetsOneFreshExport() = runBlocking {
        val id = UUID.randomUUID()
        context.getSharedPreferences(ClipWorker.EXPORTS, Context.MODE_PRIVATE).edit().putString(id.toString(), "expired").commit()
        assertTrue(worker(id, 1).doWork() is ListenableWorker.Result.Success)
        assertTrue("GET /exports/expired.mp4" in asked)
        assertEquals(1, asked.count { it.startsWith("POST ") })
        assertArrayEquals(clip, saved.single().second)
    }

    @Test
    fun anExpiredCheckpointGetsOneReplacementEvenAcrossAttempts() = runBlocking {
        allowNotifications()
        val id = UUID.randomUUID()
        expiredId = "old"
        val prefs = context.getSharedPreferences(ClipWorker.EXPORTS, Context.MODE_PRIVATE)
        prefs.edit().putString(id.toString(), expiredId).commit()
        downloadCode = 503
        assertEquals(ListenableWorker.Result.retry(), worker(id).doWork())
        assertTrue(posted().isEmpty())
        assertEquals("driveway_abc", prefs.getString(id.toString(), null))
        expiredId = "driveway_abc"
        assertTrue(worker(id, 1).doWork() is ListenableWorker.Result.Failure)
        assertEquals(1, asked.count { it.startsWith("POST ") })
        assertTrue(posted().single().contains("Could not save"))
        assertFalse(prefs.contains(id.toString()))
    }

    @Test
    fun aFinalTransientFailureFinishesAndDropsTheCheckpoint() = runBlocking {
        downloadCode = 503
        val id = UUID.randomUUID()
        context.getSharedPreferences(ClipWorker.EXPORTS, Context.MODE_PRIVATE).edit().putString(id.toString(), "driveway_abc").commit()
        val result = worker(id, ClipWorker.MAX_RETRIES).doWork()
        assertTrue(result is ListenableWorker.Result.Failure)
        assertFalse(context.getSharedPreferences(ClipWorker.EXPORTS, Context.MODE_PRIVATE).contains(id.toString()))
    }

    @Test
    fun signedOutTheWorkFailsAsSessionExpired() {
        runBlocking { ApplicationProvider.getApplicationContext<FrigateApp>().container.settingsStore.clearSession() }

        val result = runBlocking { worker().doWork() }

        assertEquals(Failure.SessionExpired, failureOf((result as ListenableWorker.Result.Failure).outputData))
        assertTrue(asked.isEmpty())
    }

    @Test
    fun failuresSurviveTheirTripThroughWorkData() {
        val failures = listOf(Failure.Offline, Failure.SessionExpired, Failure.Http(500, "/api/export"), Failure.Other) + AppIssue.entries
        val legacy = workDataOf("failure" to "Other", "detail" to "https://private.test/?token=sample")
        assertEquals(Failure.Other, failureOf(legacy))
        assertEquals(workDataOf("failure" to "Other"), failureOf(legacy).toData())
        val rejected = Failure.Http(503, "/api/export", "Queue full")
        assertEquals(rejected, failureOf(rejected.toData()))
        failures.forEach { assertEquals(it, failureOf(it.toData())) }
        assertEquals(request, clipRequestOf(request.toData()))
    }

    private lateinit var manager: WorkManager

    /** WorkManager as the app has it, running work on the test's threads once its network is there. */
    private fun useWorkManager(): WorkClipJobs {
        allowNotifications()
        val config = Configuration.Builder().setExecutor(SynchronousExecutor()).setTaskExecutor(SynchronousExecutor()).build()
        WorkManagerTestInitHelper.initializeTestWorkManager(context, config)
        manager = WorkManager.getInstance(context)
        return WorkClipJobs(context)
    }

    private val api get() = FrigateApi(buildHttpClient(null, null), serverRule.server.url("/").toString())

    /** The work saving [itemId]'s clip, once it is enqueued. */
    private fun enqueued(itemId: String): WorkInfo = runBlocking {
        withTimeout(TIMEOUT_MS) { manager.getWorkInfosForUniqueWorkFlow("clip-$itemId").first { it.isNotEmpty() }.single() }
    }

    /** The network [work] waits for comes up. */
    private fun connect(work: WorkInfo) {
        WorkManagerTestInitHelper.getTestDriver(context)!!.setAllConstraintsMet(work.id)
    }

    @Test
    fun theSaveGoesOnAfterTheScreenFollowingItIsGone() {
        val jobs = useWorkManager()

        // The screen follows it, then goes, as when the app is left or its session ends.
        val following = CoroutineScope(Dispatchers.IO + SupervisorJob())
        following.launch { jobs.save(api, request).collect {} }
        val work = enqueued("r1")
        following.cancel()
        assertTrue(ClipWorker.TAG in work.tags)

        connect(work)
        val done = runBlocking { withTimeout(TIMEOUT_MS) { manager.getWorkInfoByIdFlow(work.id).first { it?.state?.isFinished == true } } }

        assertEquals(WorkInfo.State.SUCCEEDED, done?.state)
        assertEquals(1, saved.size)
        assertEquals(listOf("Saved to Movies/Frigate. Tap to play."), posted())
    }

    @Test
    fun theScreenFollowsTheWorkToItsEndAndASecondTapJoinsIt() {
        val jobs = useWorkManager()

        val exports = CopyOnWriteArrayList<String>()
        val first = scope.async { jobs.save(api, request) { exports += it }.toList() }
        val work = enqueued("r1")
        val second = scope.async { jobs.save(api, request).toList() }
        connect(work)
        val states = runBlocking { withTimeout(TIMEOUT_MS) { listOf(first.await(), second.await()) } }

        assertEquals("The export is told to the screen", setOf("driveway_abc"), exports.toSet())
        states.forEach { assertEquals(ClipState.Saved("content://media/external/video/media/7"), it.last()) }
        assertEquals(ClipState.Preparing, states[0].first())
        assertEquals("One export for both taps", 1, asked.count { it.startsWith("POST /api/export/") })
    }

    @Test
    fun cancelledWorkEndsWithNoState() {
        val jobs = useWorkManager()

        val following = scope.async { jobs.save(api, request).toList() }
        enqueued("r1")
        jobs.cancelAll()

        assertEquals(null, runBlocking { withTimeout(TIMEOUT_MS) { following.await() } }.last())
        assertTrue("Nothing asked of the server", asked.isEmpty())
    }

    private companion object {
        val TIMEOUT_MS = TimeUnit.SECONDS.toMillis(10)
    }
}
