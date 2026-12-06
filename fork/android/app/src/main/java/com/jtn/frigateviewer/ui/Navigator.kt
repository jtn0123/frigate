package com.jtn.frigateviewer.ui

import android.os.Bundle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.SavedStateHandle
import com.jtn.frigateviewer.data.Session
import com.jtn.frigateviewer.data.Severity
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.flow.MutableSharedFlow

enum class Tab { CAMERAS, REVIEW, SETTINGS }

/**
 * The selected tab and the screens pushed over it. Both are saved, so the user
 * returns to the same screen after Android stops the app in the background.
 */
class Navigator(private val saved: SavedStateHandle, private val onPop: (Overlay) -> Unit = {}) {
    internal var revision by mutableLongStateOf(0L)
        private set

    private var tabState by mutableStateOf(
        saved.get<String>(TAB_KEY)?.let { name -> Tab.entries.firstOrNull { it.name == name } } ?: Tab.CAMERAS,
    )
    var tab: Tab
        get() = tabState
        set(value) {
            if (tabState != value) revision++
            tabState = value
            saved[TAB_KEY] = value.name
        }

    internal val tabReselected = MutableSharedFlow<Tab>(extraBufferCapacity = 1)

    fun selectTab(value: Tab) {
        if (value == tab) tabReselected.tryEmit(value) else tab = value
    }

    /** Android snapshots these filters with the stack when saving this task. */
    internal fun resumeReview(store: ReviewStore, session: Session) {
        val generation = session.settings.generation
        val previous = saved.remove<Bundle>(REVIEW_KEY)
        if (generation < 0) {
            forgetReview()
            return
        }
        if (previous != null && previous.getLong("generation") == generation) {
            Severity.entries.firstOrNull { it.name == previous.getString("severity") }?.let { store.severity = it }
            val zone = ZoneId.systemDefault()
            val today = store.today(System.currentTimeMillis(), zone)
            if (previous.containsKey("selectedOn") && previous.getLong("selectedOn") == today.toEpochDay()) {
                store.cameraFilter = previous.getString("camera")
                if (previous.containsKey("day")) {
                    store.calendar.selectDay(session.api, LocalDate.ofEpochDay(previous.getLong("day")), today, zone)
                }
            }
        }
        saved.setSavedStateProvider(REVIEW_KEY) {
            Bundle().apply {
                putLong("generation", generation)
                putString("severity", store.severity.name)
                putString("camera", store.cameraFilter)
                putLong("selectedOn", (store.calendar.selectedOn ?: store.today(System.currentTimeMillis())).toEpochDay())
                store.calendar.pickedDay?.let { putLong("day", it.toEpochDay()) }
            }
        }
    }

    internal fun forgetReview() {
        saved.clearSavedStateProvider(REVIEW_KEY)
        saved.remove<Bundle>(REVIEW_KEY)
    }

    private val stack = mutableStateListOf<Overlay>().apply { addAll(decodeOverlays(saved[OVERLAYS_KEY])) }
    val overlays: List<Overlay> get() = stack

    /** Opens [overlay] over the rest; already on top, as after a second quick tap, it is left alone. */
    fun push(overlay: Overlay) {
        if (stack.lastOrNull() == overlay) return
        update { add(overlay) }
    }

    /** Replaces the topmost screen of [overlay]'s kind, or pushes it when there is none. */
    fun replace(overlay: Overlay) = update {
        val index = indexOfLast { it::class == overlay::class }
        if (index >= 0) set(index, overlay) else add(overlay)
    }

    /** Closes the top screen; false when only the tabs are left. */
    fun back(): Boolean {
        if (stack.isEmpty()) return false
        update { onPop(removeAt(lastIndex)) }
        return true
    }

    /** Closes every pushed screen, keeping the tab. */
    fun clear() = update {
        asReversed().forEach(onPop)
        clear()
    }

    fun openCamera(camera: String) = push(Overlay.CameraDetail(camera))

    fun openRecording(camera: String, minutes: Int) =
        push(Overlay.Recording(camera, minutes, System.currentTimeMillis() / MILLIS_PER_SECOND))

    private fun update(change: MutableList<Overlay>.() -> Unit) {
        stack.change()
        revision++
        saved[OVERLAYS_KEY] = encodeOverlays(stack)
    }

    private companion object {
        const val REVIEW_KEY = "reviewFilters"
        const val TAB_KEY = "tab"
        const val OVERLAYS_KEY = "overlays"
        const val MILLIS_PER_SECOND = 1000
    }
}
