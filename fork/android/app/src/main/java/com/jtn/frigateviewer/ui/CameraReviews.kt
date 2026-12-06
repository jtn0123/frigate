package com.jtn.frigateviewer.ui

import com.jtn.frigateviewer.data.Severity
import java.time.LocalDate
import java.time.ZoneId

/** Visit Review for a camera without losing the screen or filters underneath it. */
internal fun AppViewModel.visitCameraReviews(camera: String, severity: Severity) {
    val calendar = reviewStore.calendar
    val selectedOn = calendar.selectedOn ?: reviewStore.today(System.currentTimeMillis())
    nav.push(
        Overlay.CameraReviews(camera, severity, cameraFilter, this.severity, calendar.pickedDay?.toEpochDay(), selectedOn.toEpochDay()),
    )
    reviewStore.calendar.reset()
    cameraFilter = camera
    this.severity = severity
}

internal fun AppViewModel.restoreReviewFilters(visit: Overlay.CameraReviews) {
    val zone = ZoneId.systemDefault()
    val today = reviewStore.today(System.currentTimeMillis(), zone)
    val current = visit.selectedOn == today.toEpochDay()
    cameraFilter = visit.previousCamera.takeIf { current }
    severity = visit.previousSeverity
    reviewStore.calendar.reset()
    val day = visit.previousDay?.takeIf { current } ?: return
    session?.api?.let {
        reviewStore.calendar.selectDay(it, LocalDate.ofEpochDay(day), today, zone)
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
