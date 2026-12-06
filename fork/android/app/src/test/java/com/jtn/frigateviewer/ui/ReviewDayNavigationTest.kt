package com.jtn.frigateviewer.ui

import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.buildHttpClient
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import mockwebserver3.Dispatcher
import mockwebserver3.RecordedRequest
import mockwebserver3.junit4.MockWebServerRule
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ReviewDayNavigationTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val recorder = MockWebServerRule()
    private val scope = MainScope()
    private val elapsed = AtomicLong()
    private val reads = AtomicInteger()
    private val release = CountDownLatch(1)
    private val store = ReviewStore(scope, elapsed = elapsed::get) {}
    private val today = LocalDate.of(2025, 3, 4)
    private val yesterday = today.minusDays(1)
    private val added = today.minusDays(2)
    private val oldest = today.minusDays(3)
    private val key = ReviewDayScope(null, today, ZoneOffset.UTC)

    @After
    fun close() {
        release.countDown()
        scope.cancel()
    }

    private fun stepWhileReloadIsHeld() {
        recorder.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = when {
                request.url.encodedPath != "/api/recordings/summary" -> json("[]")
                request.url.queryParameter("cameras") != null -> json("{}")
                reads.incrementAndGet() == 1 -> json("""{"$yesterday":true,"$oldest":true}""")
                else -> {
                    check(release.await(10, TimeUnit.SECONDS))
                    json("""{"$yesterday":true,"$added":true,"$oldest":true}""")
                }
            }
        }
        val api = FrigateApi(buildHttpClient(null, null), recorder.server.url("/").toString())
        compose.setContent { ReviewDayPicker(store, api, today, ZoneOffset.UTC, "Review day") }
        compose.awaitMain(what = "initial recorded days") { store.recordingDays[key]?.size == 2 }
        elapsed.addAndGet(FULL_EVERY_MS + 1)
        compose.onNodeWithContentDescription("Previous recorded day").performClick()
        compose.awaitMain(what = "cached day selected while the reload is held") {
            reads.get() == 2 && store.calendar.pickedDay == yesterday
        }
    }

    @Test
    fun previousStepsImmediatelyAndTheNextTapUsesTheNewRecordingDay() {
        stepWhileReloadIsHeld()
        release.countDown()
        compose.awaitMain(what = "refreshed dates for all cameras") { added in store.recordingDays[key].orEmpty() }
        assertEquals(yesterday, store.calendar.pickedDay)
        compose.onNodeWithContentDescription("Previous recorded day").performClick()
        assertEquals(added, compose.runOnIdle { store.calendar.pickedDay })
        assertEquals(2, reads.get())
    }

    @Test
    fun changingCameraWhileReloadingNeverPicksADateForTheNewCamera() {
        stepWhileReloadIsHeld()
        compose.runOnIdle {
            store.cameraFilter = "yard"
            store.calendar.reset()
        }
        compose.onNodeWithContentDescription("Next recorded day").assertIsNotEnabled()
        release.countDown()
        compose.awaitMain(what = "recorded days for the new camera") { store.recordingDays[key.copy(camera = "yard")] != null }
        compose.awaitMain(what = "refreshed dates for all cameras") { added in store.recordingDays[key].orEmpty() }
        assertEquals(null, store.calendar.pickedDay)
        assertEquals(2, reads.get())
    }
}
