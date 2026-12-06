package com.jtn.frigateviewer.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.SearchFilter
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import mockwebserver3.junit4.MockWebServerRule
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SearchTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val serverRule = MockWebServerRule()

    @get:Rule val temp = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val requests = CopyOnWriteArrayList<RecordedRequest>()

    @After
    fun tearDown() {
        scope.cancel()
    }

    // Noon UTC on 2026-10-30.
    private val now = Instant.ofEpochSecond(1_793_361_600)
    private val midnight = 1_793_318_400L

    @Test
    fun rangesCoverWholeDaysInTheLocalZone() {
        fun filter(inputs: SearchInputs): SearchFilter = inputs.filter(now, ZoneOffset.UTC)
        assertEquals(midnight to now.epochSecond, filter(SearchInputs(range = SearchRange.TODAY)).let { it.after to it.before })
        assertEquals(midnight - 86_400 to midnight, filter(SearchInputs(range = SearchRange.YESTERDAY)).let { it.after to it.before })
        assertEquals(now.epochSecond - 7 * 86_400, filter(SearchInputs()).after)
        // Zero would be read as unset, which Frigate's /api/review turns into the last 24 hours.
        assertEquals(now.epochSecond + 1, SearchInputs().filter(now.plusMillis(200), ZoneOffset.UTC).before)
        assertEquals(1L to now.epochSecond, filter(SearchInputs(range = SearchRange.ANY)).let { it.after to it.before })
        val custom = filter(SearchInputs(range = SearchRange.CUSTOM, from = LocalDate.of(2026, 10, 1), to = LocalDate.of(2026, 10, 2)))
        assertEquals(LocalDate.of(2026, 10, 1).atStartOfDay(ZoneOffset.UTC).toEpochSecond(), custom.after)
        assertEquals(LocalDate.of(2026, 10, 3).atStartOfDay(ZoneOffset.UTC).toEpochSecond(), custom.before)
        assertEquals("van", filter(SearchInputs(query = "  van ")).query)
    }

    @Test
    fun theDatePickerOffersEveryDayUpToTodayHereWhateverTheZone() {
        // The picker's days are midnight UTC; today is 2026-10-31 here, whatever the time is in UTC.
        val today = LocalDate.of(2026, 10, 31)
        fun pickerDay(date: LocalDate) = date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()

        assertTrue(isPickableDay(pickerDay(today), today))
        assertTrue(isPickableDay(pickerDay(today.minusDays(30)), today))
        assertFalse(isPickableDay(pickerDay(today.plusDays(1)), today))
    }

    private val oldReview =
        """{"id": "r1", "camera": "front", "start_time": 1790000000, "end_time": 1790000030, "severity": "alert", "thumb_path": "t.webp", "data": {"objects": ["person"]}}"""

    private val foundVan =
        """{"id": "o1", "camera": "yard", "label": "car", "start_time": 1790000000, "sub_label":"Delivery van","data": {"recognized_license_plate":"ABC123","description": "A white van parks"}}"""

    private val ticks = mutableListOf<HapticFeedbackType>()
    private val feedback = object : HapticFeedback {
        override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {
            ticks += hapticFeedbackType
        }
    }

    private val lifecycleOwner = object : LifecycleOwner {
        val registry = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
        override val lifecycle: Lifecycle get() = registry
    }

    private fun show(
        semantic: Boolean = false,
        secondReply: () -> MockResponse = { json(oldReview) },
        third: (() -> Unit)? = null,
        restore: StateRestorationTester? = null,
        lookup: () -> Unit = {},
    ): AppViewModel =
        compose.showApp(serverRule.server, temp.root, scope, restoration = restore, content = { vm ->
            if (restore != null) DisposableEffect(vm) { onDispose(vm.search::reset) }
            CompositionLocalProvider(LocalHapticFeedback provides feedback, LocalLifecycleOwner provides lifecycleOwner) { App(vm) }
        }) { request ->
            requests += request
            when (request.url.encodedPath) {
                "/api/fork/app/config" -> json(
                    """{"cameras": {"front": {"friendly_name": "Front"}, "yard": {}}, "semantic_search": {"enabled": $semantic}}""",
                )
                "/api/labels" -> json("""["person", "license_plate"]""")
                "/api/review" -> if (request.url.queryParameter("after") == null) null else json("[$oldReview]")
                "/api/events/search" -> {
                    val second = foundVan.replace("o1", "o2").replace("A white van parks", "The van leaves")
                        .replace("\"car\"", "\"license_plate\"")
                    val matches =
                        listOfNotNull(
                            foundVan,
                            second,
                            if (third !=
                                null
                            ) {
                                foundVan.replace("o1", "o3").replace("parks", "returns")
                            } else {
                                null
                            },
                        )
                    json(matches.joinToString(",", "[", "]"))
                }
                "/api/review/event/o3" -> {
                    third?.invoke()
                    json(oldReview.replace("r1", "r3"))
                }
                "/api/review/event/o2" -> secondReply()
                "/api/review/event/o1" -> {
                    lookup()
                    json(oldReview)
                }
                else -> null
            }
        }

    private val resultsList = SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)
    private val isChip = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Checkbox)

    private fun chip(label: String) = hasText(label) and isChip

    /** A result row, whose text review rows give as one description; label chips can share it. */
    private fun row(text: String) = (hasText(text) or hasContentDescription(text, substring = true)) and hasClickAction() and !isChip

    private fun awaitRow(text: String) = compose.awaitMain { compose.onAllNodes(row(text)).fetchSemanticsNodes().isNotEmpty() }

    private fun searches(path: String) = requests.filter { it.url.encodedPath == path && it.url.queryParameter("before") != null }

    /** Waits for a search with [param] set to [value]; recomposing runs it. */
    private fun awaitSearch(param: String, value: String) = compose.awaitMain {
        compose.waitForIdle()
        searches("/api/review").any { it.url.queryParameter(param) == value }
    }

    @Test
    fun theReviewTabSearchesOlderItemsByCameraAndLabel() {
        val vm = show()
        compose.runOnIdle { vm.nav.tab = Tab.REVIEW }

        compose.onNodeWithContentDescription("Search older").performClick()
        awaitRow("Person")
        compose.onNode(chip("Last 7 days")).performClick()
        assertTrue(ticks.isEmpty())
        compose.onNode(chip("Front")).performClick()
        awaitSearch("cameras", "front")
        compose.awaitMain { compose.onAllNodes(chip("License plate")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(chip("License plate")).performClick()
        awaitSearch("labels", "license_plate")
        assertEquals(listOf(HapticFeedbackType.SegmentTick, HapticFeedbackType.SegmentTick), ticks)
        awaitRow("Person")

        // Each day of results is a heading, for moving through them with a screen reader.
        compose.onNode(hasText(" · 1", substring = true) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)).assertExists()

        compose.onNode(row("Person")).performClick()
        compose.runOnIdle { assertEquals(Overlay.Event("r1"), vm.nav.overlays.last()) }
    }

    @Test
    fun describingWhatToFindNeedsSemanticSearch() {
        val vm = show(semantic = false)
        compose.runOnIdle { vm.nav.push(Overlay.Search) }
        awaitRow("Person")
        compose.onNode(hasSetTextAction()).assertDoesNotExist()
    }

    @Test
    fun leavingBeforeTheDescriptionLookupReturnsKeepsSearchClosed() {
        val reply = CountDownLatch(1)
        val vm = show(semantic = true) { check(reply.await(10, TimeUnit.SECONDS)) }
        compose.runOnIdle { vm.nav.push(Overlay.Search) }
        awaitRow("Person")
        compose.onNode(hasSetTextAction()).performTextInput("white van")
        compose.onNode(hasSetTextAction()).performImeAction()
        compose.awaitText("A white van parks")
        try {
            compose.onNode(row("A white van parks")).performClick()
            compose.awaitMain { requests.any { it.url.encodedPath == "/api/review/event/o1" } }
            compose.onNodeWithContentDescription("Opening result…", useUnmergedTree = true).assertExists()
            compose.onNodeWithContentDescription("Back").performClick()
        } finally {
            reply.countDown()
        }
        compose.runOnIdle { assertTrue(vm.nav.overlays.isEmpty()) }
    }

    @Test
    fun aDescriptionFindsObjectsThatOpenTheirReview() {
        val vm = show(semantic = true)
        compose.runOnIdle { vm.nav.push(Overlay.Search) }
        awaitRow("Person")

        compose.onNode(hasSetTextAction()).performTextInput("white van")
        compose.onNode(hasSetTextAction()).performImeAction()
        compose.awaitText("A white van parks")
        compose.onNode(hasSetTextAction()).assertIsNotFocused()
        assertTrue(searches("/api/events/search").any { it.url.queryParameter("query") == "white van" })

        compose.onNode(row("A white van parks")).performClick()
        compose.awaitMain { vm.nav.overlays.last() == Overlay.Event("r1") }
        compose.onNodeWithText("Car: Delivery van, ABC123").assertExists()
        compose.onNodeWithText("A white van parks").assertExists()
        compose.onNodeWithText("Previous").assertIsNotEnabled()
        compose.onNodeWithText("Next").performClick()
        compose.awaitText("The van leaves")
        compose.onNodeWithText("License plate: Delivery van, ABC123").assertExists()
        compose.onNodeWithText("Next").assertIsNotEnabled()
        compose.onNodeWithText("Previous").performClick()
        compose.awaitText("A white van parks")
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNode(hasSetTextAction() and hasText("white van")).assertExists()
        compose.onNode(row("The van leaves")).assertExists()
    }

    @Test
    fun aFailedDescriptionStepShowsANoticeOnTheOpenEvent() {
        val vm = show(semantic = true, secondReply = { json("{}", 404) })
        compose.runOnIdle {
            vm.search.inputs = SearchInputs(query = "van")
            vm.nav.push(Overlay.Search)
        }
        compose.awaitText("A white van parks")
        compose.onNode(row("A white van parks")).performClick()
        compose.awaitMain { vm.nav.overlays.last() == Overlay.Event("r1") }
        compose.onNodeWithText("Next").performClick()
        compose.awaitText("Could not open it", substring = true)
        compose.onNodeWithText("Previous").assertIsNotEnabled()
        compose.onNodeWithText("Next").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Dismiss").performClick()
        compose.awaitMain { vm.search.notice == null }
        compose.runOnIdle { assertEquals(null, vm.search.openingId) }
    }

    @Test
    fun reopeningDatesCanSubmitThePreviousRangeWithoutPickingAgain() {
        val vm = show()
        val previous = SearchInputs(range = SearchRange.CUSTOM, from = LocalDate.of(2025, 3, 8), to = LocalDate.of(2025, 3, 10))
        compose.runOnIdle {
            vm.search.inputs = previous
            vm.nav.push(Overlay.Search)
        }
        awaitRow("Person")
        val dateChip = isChip and hasText("Mar", substring = true)
        compose.onNode(hasScrollToIndexAction() and hasAnyDescendant(chip("Today")))
            .performScrollToIndex(SearchRange.CUSTOM.ordinal)
        compose.onNode(dateChip).performClick()
        assertEquals(listOf(HapticFeedbackType.SegmentTick), ticks)
        compose.onNode(hasText("Search") and hasAnyAncestor(isDialog())).performClick()
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.runOnIdle { assertEquals(previous, vm.search.inputs) }
    }

    @Test
    fun pullToRefreshAndReopeningOldResultsRepeatTheCurrentFilters() {
        val vm = show()
        compose.runOnIdle {
            vm.search.inputs = SearchInputs(labels = setOf("person"))
            vm.nav.push(Overlay.Search)
        }
        awaitRow("Person")
        val count = searches("/api/review").size
        compose.onNode(resultsList).performTouchInput { swipeDown() }
        compose.awaitMain { searches("/api/review").size > count }
        awaitRow("Person")
        compose.onNodeWithContentDescription("Back").performClick()
        compose.runOnIdle {
            val old = Instant.now().minusSeconds(120)
            vm.search.run(vm.session!!.api, force = true, now = old)
        }
        compose.awaitMain { vm.search.results is Remote.Ready && !vm.search.refreshing }
        val searchedAt = vm.search.searchedAt!!
        assertFalse(vm.search.staleAt(searchedAt.plusSeconds(59)))
        assertTrue(vm.search.staleAt(searchedAt.plusSeconds(60)))
        val previousCount = searches("/api/review").size
        compose.runOnIdle { vm.nav.push(Overlay.Search) }
        compose.awaitMain { searches("/api/review").size > previousCount }
        awaitRow("Person")
        assertTrue(searches("/api/review").all { it.url.queryParameter("labels") == "person" })
        val before = searches("/api/review").map { it.url.queryParameter("before")!!.toLong() }
        assertTrue(before.last() > before[before.lastIndex - 1])
    }

    @Test
    fun showMoreAppendsToTheReviewListOnScreen() {
        val reply = CountDownLatch(1)
        val vm = pagedResults { check(reply.await(10, TimeUnit.SECONDS)) }
        compose.runOnIdle { vm.nav.push(Overlay.Search) }
        awaitRow("Object 0")
        val results = compose.onNode(resultsList)
        results.performScrollToNode(hasText("Show more"))
        try {
            compose.onNodeWithText("Show more").performClick()
            compose.awaitText("Loading more…")
        } finally {
            reply.countDown()
        }
        compose.awaitMain { (vm.search.results as? Remote.Ready)?.value?.reviews?.size == 201 }
        compose.onNodeWithText("Show more").assertDoesNotExist()
    }

    private fun pagedResults(
        rowCount: Int = 201,
        saved: SavedStateHandle = SavedStateHandle(),
        restore: StateRestorationTester? = null,
        firstPageStatus: () -> Int = { 200 },
        page: () -> Unit = {},
    ): AppViewModel {
        val rows = (0 until rowCount).map { index ->
            oldReview.replace("r1", "r$index").replace("person", "object_$index").replace("1790000000", (1790000000 - index).toString())
        }
        return compose.showApp(serverRule.server, temp.root, scope, saved = saved, settings = {
            it.copy(markReviewedOnOpen = false)
        }, restoration = restore, content = { vm ->
            if (restore != null) DisposableEffect(vm) { onDispose(vm.search::reset) }
            App(vm)
        }) { request ->
            requests += request
            val url = request.url
            when {
                url.encodedPath == "/api/review/r1" -> json(rows[1])
                url.encodedPath == "/api/labels" -> json("[]")
                url.encodedPath != "/api/review" || url.queryParameter("before") == null -> null
                url.queryParameter("severity") == "detection" -> json("[]")
                url.queryParameter("limit") == "200" -> json(rows.take(200).joinToString(",", "[", "]"), firstPageStatus())
                else -> {
                    page()
                    json(rows.drop(199).joinToString(",", "[", "]"))
                }
            }
        }
    }

    @Test
    fun stepsAcrossTheLastLoadedRowAndBackReturnsToTheSamePosition() {
        val vm = pagedResults()
        val inputs = SearchInputs(cameras = setOf("front"), range = SearchRange.MONTH)
        compose.runOnIdle {
            vm.search.inputs = inputs
            vm.nav.push(Overlay.Search)
        }
        awaitRow("Object 0")
        compose.onNode(row("Object 0")).performClick()
        compose.onNodeWithText("Newer").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Back").performClick()
        val list = compose.onNode(resultsList)
        list.performScrollToKey("r199")
        val last = row("Object 199")
        compose.onNode(last).assertIsDisplayed()
        val position = list.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()
        compose.onNode(last).performClick()
        compose.onNodeWithText("Older").performClick()
        compose.awaitMain { vm.nav.overlays.last() == Overlay.Event("r200") }
        compose.onNodeWithText("Older").assertIsNotEnabled()
        compose.onNodeWithText("Newer").performClick()
        compose.awaitMain { vm.nav.overlays.last() == Overlay.Event("r199") }
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNode(last).assertIsDisplayed()
        assertEquals(position, list.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value(), 0f)
        compose.runOnIdle {
            assertEquals(listOf(Overlay.Search), vm.nav.overlays)
            assertEquals(inputs, vm.search.inputs)
        }
    }

    @Test
    fun anEmptyContinuationStopsAtTheEndOfSearch() {
        val vm = pagedResults(rowCount = 200)
        compose.runOnIdle { vm.nav.push(Overlay.Search) }
        awaitRow("Object 0")
        compose.onNode(resultsList).performScrollToKey("r199")
        compose.onNode(row("Object 199")).performClick()
        compose.onNodeWithText("Older").performClick()
        compose.awaitMain { (vm.search.results as? Remote.Ready)?.value?.hasMore == false }
        compose.onNodeWithText("Older").assertIsNotEnabled()
        compose.runOnIdle { assertEquals(Overlay.Event("r199"), vm.nav.overlays.last()) }
    }

    @Test
    fun backingOutWhileTheNextPageLoadsKeepsSearchOpen() {
        val reply = CountDownLatch(1)
        val vm = pagedResults { check(reply.await(10, TimeUnit.SECONDS)) }
        compose.runOnIdle { vm.nav.push(Overlay.Search) }
        awaitRow("Object 0")
        compose.onNode(resultsList).performScrollToKey("r199")
        compose.onNode(row("Object 199")).performClick()
        try {
            compose.onNodeWithText("Older").performClick()
            compose.runOnIdle { assertTrue(vm.search.loadingMore) }
            compose.onNode(progressInside("Older"), useUnmergedTree = true).assertExists()
            compose.onNodeWithContentDescription("Back").performClick()
        } finally {
            reply.countDown()
        }
        compose.awaitMain { (vm.search.results as? Remote.Ready)?.value?.reviews?.size == 201 }
        compose.runOnIdle { assertEquals(listOf(Overlay.Search), vm.nav.overlays) }
    }

    private fun progressInside(label: String) = SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo) and
        hasAnyAncestor(hasClickAction() and hasAnyDescendant(hasText(label)))

    @Test
    fun nextRetriesTheSameMatchAfterServiceUnavailable() {
        assertRankedRetry(json("{}", 503), "The server reported HTTP error 503")
    }

    @Test
    fun nextRetriesTheSameMatchAfterLosingTheConnection() {
        val interrupted = MockResponse.Builder().body(oldReview).onResponseBody(SocketEffect.CloseSocket()).build()
        assertRankedRetry(interrupted, "Could not connect to the server")
    }

    private fun assertRankedRetry(firstReply: MockResponse, reason: String) {
        val replies = java.util.concurrent.atomic.AtomicInteger()
        val vm = show(
            semantic = true,
            secondReply = { if (replies.getAndIncrement() == 0) firstReply else json(oldReview) },
            third = {},
        )
        fun lookups() = requests.map {
            it.url.encodedPath
        }.filter { it.startsWith("/api/review/event/") }.map { it.substringAfterLast('/') }
        compose.runOnIdle {
            vm.search.inputs = SearchInputs(query = "van")
            vm.nav.push(Overlay.Search)
        }
        compose.awaitText("A white van parks")
        compose.onNode(row("A white van parks")).performClick()
        compose.awaitMain { vm.nav.overlays.last() == Overlay.Event("r1") }
        compose.onNodeWithText("Next").performClick()
        compose.awaitText("Could not open it ($reason)")
        compose.awaitMain { vm.search.openingId == null }
        assertEquals(listOf("o1", "o2"), lookups())
        compose.onNodeWithText("Next").assertIsEnabled()
        compose.onNodeWithContentDescription("Dismiss").performClick()
        compose.onNodeWithText("Next").performClick()
        compose.awaitText("The van leaves")
        assertEquals(listOf("o1", "o2", "o2"), lookups())
    }

    @Test
    fun steppingSkipsAPurgedMatchInBothDirections() {
        val gate = CountDownLatch(1)
        val vm = show(semantic = true, secondReply = { json("{}", 404) }, third = { check(gate.await(10, TimeUnit.SECONDS)) })
        compose.runOnIdle {
            vm.search.inputs = SearchInputs(query = "van")
            vm.nav.push(Overlay.Search)
        }
        compose.awaitText("A white van parks")
        compose.onNode(row("A white van parks")).performClick()
        compose.awaitMain { vm.nav.overlays.last() == Overlay.Event("r1") }
        val label = compose.onNodeWithText("Next", useUnmergedTree = true)
        val labelBounds = label.fetchSemanticsNode().boundsInRoot
        try {
            compose.onNodeWithText("Next").performClick()
            compose.awaitMain { requests.any { it.url.encodedPath == "/api/review/event/o3" } }
            compose.onNode(progressInside("Next"), useUnmergedTree = true).assertExists()
            assertEquals(labelBounds, label.fetchSemanticsNode().boundsInRoot)
        } finally {
            gate.countDown()
        }
        compose.awaitMain { vm.nav.overlays.last() == Overlay.Event("r3") }
        compose.onNodeWithContentDescription("Dismiss").performClick()
        compose.onNodeWithText("Previous").performClick()
        compose.awaitMain { vm.nav.overlays.last() == Overlay.Event("r1") }
        assertEquals(1, requests.count { it.url.encodedPath == "/api/review/event/o2" })
        compose.runOnIdle { assertEquals(null, vm.search.notice) }
    }

    @Test
    fun steppingBackToAMarkedHistoricalEventKeepsItsMark() {
        val vm = pagedResults()
        compose.runOnIdle { vm.nav.push(Overlay.Search) }
        awaitRow("Object 0")
        compose.onNode(row("Object 0")).performClick()
        compose.onNodeWithContentDescription("Mark reviewed").performClick()
        compose.awaitText("Undo")
        compose.mainClock.advanceTimeUntil(20_000) { vm.reviewMessage == null }
        compose.onNodeWithText("Older").performClick()
        compose.awaitMain { vm.nav.overlays.last() == Overlay.Event("r1") }
        compose.onNodeWithText("Newer").performClick()
        compose.awaitMain { vm.nav.overlays.last() == Overlay.Event("r0") }
        compose.runOnIdle { assertEquals(true, vm.reviewById("r0")?.reviewed) }
        compose.onNodeWithContentDescription("Mark reviewed").assertDoesNotExist()
    }

    @Test
    fun backToStaleResultsKeepsEveryPageAndTheScrollPosition() {
        val vm = pagedResults()
        compose.runOnIdle { vm.nav.push(Overlay.Search) }
        awaitRow("Object 0")
        compose.runOnIdle { vm.search.run(vm.session!!.api, force = true, now = Instant.now().minusSeconds(120)) }
        compose.awaitMain { !vm.search.refreshing }
        compose.runOnIdle { vm.search.more(vm.session!!.api) }
        compose.awaitMain { (vm.search.results as? Remote.Ready)?.value?.reviews?.size == 201 }
        val list = compose.onNode(resultsList)
        list.performScrollToKey("r200")
        val position = list.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()
        val count = searches("/api/review").size
        compose.onNode(row("Object 200")).performClick()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNode(row("Object 200")).assertIsDisplayed()
        assertEquals(position, list.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value(), 0f)
        compose.runOnIdle {
            assertFalse(vm.search.refreshing)
            assertTrue(vm.search.staleAt(Instant.now()))
            assertEquals(201, (vm.search.results as Remote.Ready).value.reviews.size)
            assertEquals(count, searches("/api/review").size)
        }
    }

    @Test
    fun resumeWithSearchOnTopRefreshesStaleResults() {
        val vm = show()
        compose.runOnIdle { vm.nav.push(Overlay.Search) }
        awaitRow("Person")
        compose.runOnIdle { vm.search.run(vm.session!!.api, force = true, now = Instant.now().minusSeconds(120)) }
        compose.awaitMain { !vm.search.refreshing }
        val count = searches("/api/review").size
        compose.runOnIdle { lifecycleOwner.registry.currentState = Lifecycle.State.CREATED }
        compose.runOnIdle { lifecycleOwner.registry.currentState = Lifecycle.State.RESUMED }
        compose.awaitMain { searches("/api/review").size > count && !vm.search.refreshing }
        compose.runOnIdle { assertFalse(vm.search.staleAt(Instant.now())) }
    }

    @Test
    fun refreshKeepsLoadedPagesWhileWaitingAndAfterAServerFailure() {
        val gate = CountDownLatch(1)
        val refresh = java.util.concurrent.atomic.AtomicBoolean(false)
        val vm = pagedResults(firstPageStatus = {
            if (refresh.get()) {
                check(gate.await(10, TimeUnit.SECONDS))
                503
            } else {
                200
            }
        })
        compose.runOnIdle { vm.nav.push(Overlay.Search) }
        awaitRow("Object 0")
        compose.runOnIdle { vm.search.more(vm.session!!.api) }
        compose.awaitMain { (vm.search.results as? Remote.Ready)?.value?.reviews?.size == 201 }
        val list = compose.onNode(resultsList)
        refresh.set(true)
        try {
            list.performTouchInput { swipeDown() }
            compose.awaitMain { vm.search.refreshing }
            compose.onNode(row("Object 0")).assertIsDisplayed()
            compose.runOnIdle { assertEquals(201, (vm.search.results as Remote.Ready).value.reviews.size) }
        } finally {
            gate.countDown()
        }
        compose.awaitMain { !vm.search.refreshing && vm.search.notice != null }
        list.performScrollToKey("r200")
        compose.onNode(row("Object 200")).assertIsDisplayed()
        refresh.set(false)
        list.performScrollToIndex(0)
        list.performTouchInput { swipeDown() }
        compose.awaitMain { (vm.search.results as? Remote.Ready)?.value?.reviews?.size == 200 }
    }

    @Test
    fun restoredSearchAndEventStackLoadsStepsBeforeBack() {
        val stack = listOf(Overlay.Search, Overlay.Event("r1"))
        val vm = pagedResults(saved = SavedStateHandle(mapOf("overlays" to encodeOverlays(stack))))
        compose.awaitMain { vm.search.results is Remote.Ready }
        compose.onNodeWithText("Older").performClick()
        compose.awaitMain { vm.nav.overlays.last() == Overlay.Event("r2") }
        compose.onNodeWithText("Newer").performClick()
        compose.awaitMain { vm.nav.overlays.last() == Overlay.Event("r1") }
    }

    @Test
    fun restoredSearchReloadsThePageContainingTheOpenEvent() {
        val restoration = StateRestorationTester(compose)
        val vm = pagedResults(restore = restoration)
        compose.runOnIdle {
            vm.search.inputs = SearchInputs(cameras = setOf("front"), range = SearchRange.MONTH)
            vm.nav.push(Overlay.Search)
        }
        awaitRow("Object 0")
        compose.runOnIdle { vm.search.more(vm.session!!.api) }
        compose.awaitMain { (vm.search.results as? Remote.Ready)?.value?.reviews?.size == 201 }
        compose.onNode(resultsList).performScrollToKey("r200")
        compose.onNode(row("Object 200")).performClick()
        val count = searches("/api/review").size
        restoration.emulateSavedInstanceStateRestore()
        compose.awaitMain { searches("/api/review").size > count && (vm.search.results as? Remote.Ready)?.value?.reviews?.size == 201 }
        compose.onNodeWithText("Newer").performClick()
        compose.awaitMain { vm.nav.overlays.last() == Overlay.Event("r199") }
        assertTrue(searches("/api/review").all { it.url.queryParameter("cameras") == "front" })
    }

    @Test
    fun openingARowDuringRefreshKeepsItsLoadedNeighbors() {
        val refreshing = java.util.concurrent.atomic.AtomicBoolean(false)
        val reply = CountDownLatch(1)
        val vm = pagedResults(firstPageStatus = {
            if (refreshing.get()) check(reply.await(10, TimeUnit.SECONDS))
            200
        })
        compose.runOnIdle { vm.nav.push(Overlay.Search) }
        awaitRow("Object 0")
        compose.runOnIdle { vm.search.more(vm.session!!.api) }
        compose.awaitMain { (vm.search.results as? Remote.Ready)?.value?.reviews?.size == 201 }
        refreshing.set(true)
        try {
            compose.onNode(resultsList).performTouchInput { swipeDown() }
            compose.awaitMain { vm.search.refreshing }
            compose.onNode(resultsList).performScrollToKey("r199")
            compose.onNode(row("Object 199")).performClick()
            compose.runOnIdle { assertFalse(vm.search.refreshing) }
        } finally {
            reply.countDown()
        }
        compose.onNodeWithText("Older").performClick()
        compose.awaitMain { vm.nav.overlays.last() == Overlay.Event("r200") }
    }

    @Test
    fun restoredRankedEventUsesItsSavedInputsAndObjectCursor() {
        val restoration = StateRestorationTester(compose)
        val inputs = SearchInputs(query = "van", labels = setOf("license_plate"), cameras = setOf("yard"))
        val vm = show(semantic = true, restore = restoration)
        compose.runOnIdle {
            vm.search.inputs = inputs
            vm.nav.push(Overlay.Search)
        }
        compose.awaitText("The van leaves")
        compose.onNode(row("The van leaves")).performClick()
        compose.awaitMain { vm.nav.overlays.last() == Overlay.Event("r1") }
        val count = searches("/api/events/search").size
        restoration.emulateSavedInstanceStateRestore()
        compose.awaitMain { searches("/api/events/search").size > count && vm.search.objectFor("r1")?.id == "o2" }
        compose.runOnIdle { assertEquals(inputs, vm.search.inputs) }
        compose.onNodeWithText("Next").assertIsNotEnabled()
        compose.onNodeWithText("Previous").performClick()
        compose.awaitMain { vm.search.objectFor("r1")?.id == "o1" }
    }
}
