package com.jtn.frigateviewer.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.jtn.frigateviewer.awaitValue
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.Severity
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

/** Use Android's saved-state registry to recreate the task in a new activity and model. */
@RunWith(RobolectricTestRunner::class)
class ReviewRestoreTest : ViewerSessionFixture() {
    class TaskState(val saved: SavedStateHandle) : ViewModel()

    @Test
    fun sameDayRestoreReloadsDayAndCamera() = restoreTask(sameDay = true)

    @Test
    fun nextMorningRestoreKeepsOnlySeverity() = restoreTask(sameDay = false)

    private fun restoreTask(sameDay: Boolean) {
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val selected = today.minusDays(8)
        val start = selected.atStartOfDay(zone).toEpochSecond()
        val row = """{"id":"old","camera":"yard","severity":"detection","start_time":${start + 50},"thumb_path":"t"}"""
        hooks["/api/review"] = { req ->
            json(if (req.url.queryParameter("after") == start.toString()) "[$row]" else "[]")
        }
        bodies["/api/review/old"] = row
        runBlocking { store.save(ServerSettings(baseUrl = url(), markReviewedOnOpen = false)) }
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val original = viewModel(ViewModelProvider(activity.get())[TaskState::class.java].saved)
        runOnMain {
            original.nav.tab = Tab.REVIEW
            original.chooseReviewSeverity(Severity.DETECTION)
            original.cameraFilter = "yard"
            original.reviewStore.calendar.selectDay(original.session!!.api, selected, if (sameDay) today else today.minusDays(1), zone)
        }
        await("selected day") { original.filteredReviews.singleOrNull()?.id == "old" }
        store.settings.awaitValue("persisted review severity") { it.reviewSeverity == Severity.DETECTION }
        runOnMain { original.openEvent(original.filteredReviews.single()) }
        val state = Bundle()
        activity.pause().saveInstanceState(state).stop().destroy()
        original.viewModelScope.cancel()

        val restoredActivity = Robolectric.buildActivity(
            ComponentActivity::class.java,
        ).create(state).start().restoreInstanceState(state).resume()
        val restored = viewModel(ViewModelProvider(restoredActivity.get())[TaskState::class.java].saved)
        if (sameDay) await("restored day's rows") { restored.filteredReviews.singleOrNull()?.id == "old" }
        runOnMain {
            assertEquals(Overlay.Event("old"), restored.nav.overlays.single())
            restored.nav.back()
            assertEquals(Tab.REVIEW, restored.nav.tab)
            assertEquals(selected.takeIf { sameDay }, restored.reviewStore.calendar.pickedDay)
            assertEquals("yard".takeIf { sameDay }, restored.cameraFilter)
            assertEquals(Severity.DETECTION, restored.severity)
        }
        restoredActivity.pause().stop().destroy()
        val fresh = viewModel()
        runOnMain {
            assertEquals(Severity.DETECTION, fresh.severity)
            assertNull(fresh.reviewStore.calendar.pickedDay)
            assertNull(fresh.cameraFilter)
        }
    }
}
