package com.jtn.frigateviewer.ui

import com.jtn.frigateviewer.data.Severity
import java.time.LocalDate
import java.time.ZoneId

/** Visit Review for a camera without losing the screen or filters underneath it. */
internal fun AppViewModel.visitCameraReviews(camera: String, severity: Severity) {
    nav.push(Overlay.CameraReviews(camera, severity, cameraFilter, this.severity, reviewStore.calendar.pickedDay?.toEpochDay()))
    reviewStore.calendar.reset()
    cameraFilter = camera
    this.severity = severity
}

internal fun AppViewModel.restoreReviewFilters(visit: Overlay.CameraReviews) {
    cameraFilter = visit.previousCamera
    severity = visit.previousSeverity
    reviewStore.calendar.reset()
    val day = visit.previousDay ?: return
    session?.api?.let {
        val zone = ZoneId.systemDefault()
        reviewStore.calendar.selectDay(it, LocalDate.ofEpochDay(day), reviewStore.today(System.currentTimeMillis(), zone), zone)
    }
}

internal fun AppViewModel.resumeCameraReviews() {
    nav.overlays.filterIsInstance<Overlay.CameraReviews>().lastOrNull()?.let {
        cameraFilter = it.camera
        severity = it.severity
    }
}

/** Leaves any open screens for the Review tab, filtered to a severity and optionally a camera. */
internal fun AppViewModel.openReviewTab(camera: String?, severity: Severity) {
    nav.clear()
    reviewStore.calendar.reset()
    cameraFilter = camera
    this.severity = severity
    nav.tab = Tab.REVIEW
}
