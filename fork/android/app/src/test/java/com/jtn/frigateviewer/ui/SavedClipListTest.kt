package com.jtn.frigateviewer.ui

import com.jtn.frigateviewer.HttpFailureRule
import com.jtn.frigateviewer.WAIT_MS
import com.jtn.frigateviewer.data.ExportStatus
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.SAVED_CLIP_PAGE
import com.jtn.frigateviewer.data.buildHttpClient
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import mockwebserver3.junit4.MockWebServerRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** Saved Clips read a page at a time from a fake server, with the clips the app started merged in. */
class SavedClipListTest {
    @get:Rule val serverRule = MockWebServerRule()

    @get:Rule val httpFailures = HttpFailureRule()

    private val api by lazy { FrigateApi(httpFailures.observe(buildHttpClient(null, null)), serverRule.server.url("/").toString()) }
    private val list = SavedClipList(onSessionLost = {})

    /** The list's requests, as sent. */
    private val asked = CopyOnWriteArrayList<String>()

    /** The server's exports, newest first: two each second after the first, so the first page ends inside a tie. */
    @Volatile private var exports = (0 until 130).map { row(it) }

    /** Whether the server ignores the cursor, as servers before it did, or also the limit. */
    @Volatile private var ignoresCursor = false

    @Volatile private var ignoresLimit = false

    @Volatile private var pageFails = false

    /** Holds an older page's reply until counted down; [olderAsked] says one arrived. */
    @Volatile private var holdOlder: CountDownLatch? = null
    private val olderAsked = CountDownLatch(1)

    /** Holds a single export lookup by ID until counted down; [holdSingleEntered] signals arrival. */
    @Volatile private var holdSingleId: String? = null

    @Volatile private var holdSingle: CountDownLatch? = null

    @Volatile private var holdSingleEntered: CountDownLatch? = null

    /** Each export read by ID, by its ID; one not here is not on the server. */
    private val single = ConcurrentHashMap<String, String>()
    private val jobs = ConcurrentHashMap<String, String>()

    private fun row(index: Int, date: Long = START - (index + 1) / 2, inProgress: Boolean = false): String {
        // IDs sort down the page like the server's, so ties at a page's end are told apart by ID.
        val id = "clip_" + (999 - index)
        return """{"id": "$id", "name": "Clip $index", "camera": "porch", "date": $date.0, "in_progress": $inProgress,
            "video_path": "${if (inProgress) "" else "/media/frigate/exports/$id.mp4"}"}"""
    }

    private fun idOf(index: Int) = "clip_" + (999 - index)

    @Before
    fun serve() {
        serverRule.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                asked += request.target
                val path = request.url.encodedPath
                return when {
                    path == "/api/exports" -> page(request)
                    path.startsWith("/api/exports/") -> {
                        val id = path.substringAfterLast('/')
                        if (id == holdSingleId) {
                            holdSingleEntered?.countDown()
                            holdSingle?.await(WAIT_MS, TimeUnit.MILLISECONDS)
                        }
                        single[id]?.let { json(it) } ?: json("{}", 404)
                    }
                    path.startsWith("/api/jobs/export/") -> jobs[path.substringAfterLast('/')]?.let { json(it) } ?: json("{}", 404)
                    else -> json("{}", 404)
                }
            }
        }
    }

    private fun page(request: RecordedRequest): MockResponse {
        val before = request.url.queryParameter("before")?.toDouble()
        if (before != null) {
            olderAsked.countDown()
            holdOlder?.await(WAIT_MS, TimeUnit.MILLISECONDS)
        }
        if (before != null && pageFails) return json("{}", 500)
        val beforeId = request.url.queryParameter("before_id")
        val rows = exports.filter { exported ->
            val date = Regex(""""date": ([0-9.]+)""").find(exported)!!.groupValues[1].toDouble()
            val id = Regex(""""id": "([^"]+)"""").find(exported)!!.groupValues[1]
            ignoresCursor || before == null || date < before || (date == before && beforeId != null && id < beforeId)
        }
        val limit = request.url.queryParameter("limit")?.toInt()?.takeUnless { ignoresLimit } ?: rows.size
        return json(rows.take(limit).joinToString(prefix = "[", postfix = "]"))
    }

    private val ids get() = list.rows.map { it.id }

    @Test
    fun scrollingOnReadsTheNextPageFromTheLastRowUntilAShortPage() = runTest {
        list.load(api, replace = true)
        assertEquals((0 until SAVED_CLIP_PAGE).map(::idOf), ids)
        assertTrue(list.wantsOlder)

        list.loadOlder(api)
        assertEquals("All of them, once each, in the server's order", (0 until 130).map(::idOf), ids)
        assertFalse("A short page is the last", list.wantsOlder)
        assertEquals(null, list.older)
        list.loadOlder(api)

        // The 100th row shares its second with the 101st, which the next page starts with.
        val last = START - (99 + 1) / 2
        assertEquals(
            listOf("/api/exports?limit=100", "/api/exports?limit=100&before=${last.toDouble()}&before_id=${idOf(99)}"),
            asked,
        )
    }

    @Test
    fun anOlderServerThatSendsTheFirstPageAgainStopsThePaging() = runTest {
        ignoresCursor = true
        list.load(api, replace = true)
        assertEquals("First page from the recorder: ${list.pages}", (0 until SAVED_CLIP_PAGE).map(::idOf), ids)
        list.loadOlder(api)

        assertEquals("No row twice", (0 until SAVED_CLIP_PAGE).map(::idOf), ids)
        assertFalse(list.wantsOlder)
        list.loadOlder(api)
        assertEquals("Asked once more, then never again", 2, asked.size)
    }

    @Test
    fun aServerThatSendsEveryExportIsReadOnce() = runTest {
        ignoresLimit = true
        ignoresCursor = true
        list.load(api, replace = true)

        assertEquals(130, ids.size)
        assertFalse(list.wantsOlder)
        list.loadOlder(api)
        assertEquals(1, asked.size)
    }

    @Test
    fun aFailedPageOffersRetryAndIsNotAskedAgainUntilThen() = runTest {
        pageFails = true
        list.load(api, replace = true)
        list.loadOlder(api)
        assertTrue(list.older is Remote.Failed)
        assertFalse(list.wantsOlder)
        list.loadOlder(api)
        assertEquals(2, asked.size)

        pageFails = false
        list.retryOlder()
        assertTrue(list.wantsOlder)
        list.loadOlder(api)
        assertEquals(130, ids.size)
        assertEquals(null, list.older)
    }

    @Test
    fun aClipTheAppStartedOfOlderFootageIsListedAndFollowedUntilItIsReady() = runTest {
        list.load(api, replace = true)
        val older = "older_footage"
        val making = """{"id": "$older", "name": "Older", "camera": "porch", "date": ${START - 86_400}.0, "in_progress": true}"""
        single[older] = making
        asked.clear()

        list.addStarted(api, setOf(older, idOf(0)))
        assertEquals("Only the one not listed is read", listOf("/api/exports/$older"), asked)
        assertEquals("Placed by its recording date, after the loaded pages", older, ids.last())
        assertTrue(list.pending)
        list.addStarted(api, setOf(older))
        assertEquals("Not read again once listed", 1, asked.size)

        val made = """"in_progress": false, "video_path": "/media/frigate/exports/o.mp4"}"""
        single[older] = making.replace(""""in_progress": true}""", made)
        list.poll(api)
        assertEquals("Only the clip in progress is read again", listOf("/api/exports/$older", "/api/exports/$older"), asked)
        assertEquals(ExportStatus.READY, list.rows.last().status)
        assertFalse(list.pending)

        // Its own page lists it again later, once.
        exports = exports + single.getValue(older)
        list.loadOlder(api)
        assertEquals(1, ids.count { it == older })
        assertEquals(older, ids.last())
    }

    @Test
    fun aClipThatVanishesIsShownFailedWhenItsJobSaysSoAndDroppedOtherwise() = runTest {
        exports = listOf(row(0, inProgress = true), row(1, inProgress = true), row(2))
        jobs[idOf(0)] = """{"status": "failed"}"""
        list.load(api, replace = true)
        assertTrue(list.pending)
        asked.clear()

        list.poll(api)

        assertEquals(listOf(idOf(0), idOf(2)), ids)
        assertEquals(ExportStatus.FAILED, list.rows.first().status)
        assertTrue(list.rows.first().failedJob)
        assertFalse(list.pending)
        assertEquals(
            listOf("/api/exports/${idOf(0)}", "/api/jobs/export/${idOf(0)}", "/api/exports/${idOf(1)}", "/api/jobs/export/${idOf(1)}"),
            asked,
        )
    }

    @Test
    fun returningReadsTheNewestPageAgainAndKeepsTheOlderPages() = runTest {
        list.load(api, replace = true)
        list.loadOlder(api)
        exports = listOf(row(-2, date = START + 60)) + exports

        list.load(api, replace = false)
        assertEquals(131, ids.size)
        assertEquals(idOf(-2), ids.first())

        exports = exports.drop(1)
        list.removed(idOf(-2))
        assertEquals(130, ids.size)

        list.load(api, replace = true)
        assertEquals("A refresh starts again from the newest page", SAVED_CLIP_PAGE, ids.size)
    }

    @Test
    fun returningDropsClipsDeletedElsewhere() = runTest {
        list.load(api, replace = true)
        list.loadOlder(api)
        // Deleted in Frigate's own Exports page while the list was open.
        exports = exports.filterIndexed { index, _ -> index != 5 }

        list.load(api, replace = false)
        assertFalse(idOf(5) in ids)
        assertEquals("The newest page again, and the rows older than it", 129, ids.size)

        exports = exports.take(3)
        list.load(api, replace = false)
        assertEquals("A page that is not full is the whole list", listOf(idOf(0), idOf(1), idOf(2)), ids)
        assertFalse(list.wantsOlder)
    }

    @Test
    fun aClipDeletedHereStaysOutOfReadsThatBeganBeforeTheDelete() = runTest {
        list.load(api, replace = true)
        // The server still lists it, as it did for a read sent just before the delete.
        list.removed(idOf(0))
        assertFalse(idOf(0) in ids)

        list.load(api, replace = false)
        list.load(api, replace = true)
        asked.clear()
        list.addStarted(api, setOf(idOf(0)))
        assertFalse(idOf(0) in ids)
        assertTrue("Not asked for by ID either", asked.isEmpty())
    }

    @Test
    fun aPageReadForAListSinceReplacedOffersNoRetry() = runTest {
        list.load(api, replace = true)
        pageFails = true
        val hold = CountDownLatch(1).also { holdOlder = it }
        val older = launch { list.loadOlder(api) }
        // Lets the read start and wait on the server.
        yield()
        assertTrue("The older page was asked for", olderAsked.await(WAIT_MS, TimeUnit.MILLISECONDS))
        // A new clip moves the newest page's last row, so the list read now ends elsewhere.
        exports = listOf(row(-2, date = START + 60)) + exports
        list.load(api, replace = true)
        hold.countDown()
        older.join()

        assertEquals("Its failure belongs to the list it was read for", null, list.older)
        assertTrue(list.wantsOlder)
    }

    @Test
    fun aStartedClipTheServerHasOnlyQueuedIsAskedForUntilItIsListed() = runTest {
        list.load(api, replace = true)
        val queued = "queued_footage"
        jobs[queued] = """{"status": "queued"}"""
        asked.clear()

        list.addStarted(api, setOf(queued))
        assertEquals(listOf("/api/exports/$queued", "/api/jobs/export/$queued"), asked)
        assertFalse("Not listed before the server has it", queued in ids)
        assertTrue("Followed while queued", list.pending)

        jobs[queued] = """{"status": "running"}"""
        list.poll(api)
        assertTrue("Still followed while its job runs", list.pending)

        single[queued] = """{"id": "$queued", "name": "Queued", "camera": "porch", "date": ${START - 86_400}.0, "in_progress": true}"""
        list.poll(api)
        assertEquals("Listed once the server has it", queued, ids.last())
        assertTrue("Its row is followed now", list.pending)
        asked.clear()
        list.poll(api)
        assertEquals("Read as a row, no longer as a queued start", listOf("/api/exports/$queued"), asked)
    }

    @Test
    fun aStartedClipWithNoExportAndNoLiveJobIsNotFollowed() = runTest {
        list.load(api, replace = true)
        jobs["ended"] = """{"status": "failed"}"""
        list.addStarted(api, setOf("ended", "unknown"))
        assertFalse(list.pending)
        assertEquals(SAVED_CLIP_PAGE, ids.size)
    }

    @Test
    fun anotherSessionStartsAfreshAndAFailedFirstPageIsShown() = runTest {
        list.load(api, replace = true)
        val other = FrigateApi(httpFailures.observe(buildHttpClient(null, null)), serverRule.server.url("/other/").toString())

        list.load(other, replace = false)
        assertTrue("Another server's list is not shown", list.pages is Remote.Failed)
        list.loadOlder(api)
        list.poll(api)
        assertEquals("The old session's API asks nothing", 2, asked.size)

        list.reset()
        assertEquals(Remote.Loading, list.pages)
        assertTrue(list.rows.isEmpty())
    }

    @Test
    fun returningWithAShortPageClearsAStaleOlderFailure() = runTest {
        pageFails = true
        list.load(api, replace = true)
        list.loadOlder(api)
        assertTrue(list.older is Remote.Failed)

        exports = exports.take(3)
        list.load(api, replace = false)
        assertEquals(listOf(idOf(0), idOf(1), idOf(2)), ids)
        assertFalse(list.wantsOlder)
        assertEquals("A non-replace load that ends paging clears stale older failure", null, list.older)
    }

    @Test
    fun returningAfterManyDeletionsAdvancesCursorSoNextPageStillLoads() = runTest {
        exports = (0 until 250).map { row(it) }
        list.load(api, replace = true)
        assertEquals((0 until SAVED_CLIP_PAGE).map(::idOf), ids)
        assertTrue(list.wantsOlder)

        // Deletions elsewhere push page 1 past the entire old first page (past old cursor at index 99).
        exports = exports.drop(110)
        list.load(api, replace = false)
        assertEquals((110 until 210).map(::idOf), ids)
        assertTrue(list.wantsOlder)

        // Next page starts after the new page-1 cursor (index 209), loading 210..249 instead of stopping early.
        list.loadOlder(api)
        assertEquals((110 until 250).map(::idOf), ids)
        assertFalse(list.wantsOlder)
    }

    @Test
    fun overlappingPollAndAddStartedMergeQueuedWithoutOverwritingNewStarts() = runTest {
        list.load(api, replace = true)
        jobs["q1"] = """{"status": "queued"}"""
        jobs["q2"] = """{"status": "queued"}"""
        list.addStarted(api, setOf("q1"))
        assertTrue(list.pending)

        // Hold poll's lookup of q1 while a new export q2 is started and added concurrently.
        val entered = CountDownLatch(1).also { holdSingleEntered = it }
        val release = CountDownLatch(1).also { holdSingle = it }
        holdSingleId = "q1"
        val polling = launch { list.poll(api) }
        yield()
        assertTrue("Poll started checking q1", entered.await(WAIT_MS, TimeUnit.MILLISECONDS))

        list.addStarted(api, setOf("q2"))
        assertTrue(list.pending)

        // q1 now finishes (no longer queued) and poll completes: q2 must still be queued and followed.
        single["q1"] = """{"id": "q1", "name": "Q1", "camera": "porch", "date": ${START - 86_400}.0, "in_progress": false,
            "video_path": "/media/frigate/exports/q1.mp4"}"""
        jobs.remove("q1")
        holdSingleId = null
        release.countDown()
        polling.join()

        assertTrue("q1 was merged in", "q1" in ids)
        assertTrue("q2 must remain queued after older poll completes", list.pending)

        // Checking an already-listed clip must not clear unrelated queued IDs either.
        list.addStarted(api, setOf(idOf(0)))
        assertTrue("Unrelated addStarted with empty missing must keep q2 queued", list.pending)

        asked.clear()
        list.poll(api)
        assertEquals(listOf("/api/exports/q2", "/api/jobs/export/q2"), asked)
    }

    @Test
    fun isNearSavedClipsEndGuardsStaleLayoutAndOptionalFooter() {
        assertFalse(isNearSavedClipsEnd(totalItemsCount = 0, lastVisibleIndex = null, lastVisibleKey = null, rowCount = 0))
        // Stale layout: second page arrived (200 rows) while LazyColumn still has 101 items (100 rows + loading footer).
        assertFalse(
            isNearSavedClipsEnd(totalItemsCount = 101, lastVisibleIndex = 99, lastVisibleKey = "old99", rowCount = 200, hasFooter = false),
        )
        // Stale layout with 1-row page where totalItemsCount happens to match rowCount because the footer item is still laid out.
        assertFalse(
            isNearSavedClipsEnd(totalItemsCount = 101, lastVisibleIndex = 100, lastVisibleKey = "older", rowCount = 101, hasFooter = false),
        )
        // Optional footer item accounted for when present.
        assertFalse(
            isNearSavedClipsEnd(totalItemsCount = 100, lastVisibleIndex = 99, lastVisibleKey = "old99", rowCount = 100, hasFooter = true),
        )
        assertTrue(
            isNearSavedClipsEnd(totalItemsCount = 101, lastVisibleIndex = 100, lastVisibleKey = "older", rowCount = 100, hasFooter = true),
        )
        // Caught-up layout without footer: near end triggers, earlier rows do not.
        assertFalse(
            isNearSavedClipsEnd(totalItemsCount = 100, lastVisibleIndex = 94, lastVisibleKey = "old94", rowCount = 100, hasFooter = false),
        )
        assertTrue(
            isNearSavedClipsEnd(totalItemsCount = 100, lastVisibleIndex = 95, lastVisibleKey = "old95", rowCount = 100, hasFooter = false),
        )
    }

    private companion object {
        const val START = 1_700_000_000L
    }
}
