package com.jtn.frigateviewer.ui

import androidx.lifecycle.SavedStateHandle
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.Severity
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CameraReviewVisitTest : ViewerSessionFixture() {
    @Test
    fun startingASessionResumesTheVisitAndClearingItsStackRestoresThePreviousReviewDay() {
        runBlocking { store.save(ServerSettings(baseUrl = url(), username = "admin", token = "jwt1")) }
        val previousDay = LocalDate.now().minusDays(2)
        val stack = listOf(
            Overlay.CameraDetail("driveway"),
            Overlay.CameraReviews("driveway", Severity.DETECTION, "garden", Severity.ALL, previousDay.toEpochDay()),
        )
        val saved = SavedStateHandle(mapOf("overlays" to encodeOverlays(stack)))
        val vm = viewModel(saved)
        await("the signed-in session") { vm.session != null }
        runOnMain {
            assertEquals(stack, vm.nav.overlays)
            assertEquals("driveway", vm.cameraFilter)
            assertEquals(Severity.DETECTION, vm.severity)
            assertNull(vm.reviewStore.calendar.pickedDay)
            // A second temporary visit must unwind before the original one.
            vm.nav.openCamera("side")
            vm.visitCameraReviews("side", Severity.ALERT)
            vm.nav.clear()
            assertEquals(emptyList<Overlay>(), Navigator(saved).overlays)
            assertEquals("garden", vm.cameraFilter)
            assertEquals(Severity.ALL, vm.severity)
            assertEquals(previousDay, vm.reviewStore.calendar.pickedDay)
        }
    }
}
