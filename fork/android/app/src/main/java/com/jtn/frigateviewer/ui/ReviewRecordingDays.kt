package com.jtn.frigateviewer.ui

import androidx.compose.runtime.mutableStateMapOf
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.reviewRecordingDays
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal data class ReviewDayScope(val camera: String?, val today: LocalDate, val zone: ZoneId)

/** Keep successful recording summaries across navigation, and retry a failed read on the next visit or step. */
internal class ReviewRecordingDays(
    private val scope: CoroutineScope,
    private val elapsed: () -> Long,
    private val onSessionLost: (UiText?) -> Unit,
) {
    private val dates = mutableStateMapOf<ReviewDayScope, List<LocalDate>>()
    private val jobs = mutableMapOf<ReviewDayScope, Job>()
    private val loadedAt = mutableMapOf<ReviewDayScope, Long>()

    private var date: LocalDate? = null
    private var zone: ZoneId? = null

    operator fun get(key: ReviewDayScope) = dates[key]

    fun load(api: FrigateApi, key: ReviewDayScope, refresh: Boolean = false): Job? {
        if (key.today != date || key.zone != zone) {
            clear()
            date = key.today
            zone = key.zone
        }
        jobs[key]?.takeIf { it.isActive }?.let { return it }
        if (!refresh && loadedAt[key]?.let { elapsed() - it < FULL_EVERY_MS } == true) return null
        return scope.launch {
            when (val result = loadRemote(onSessionLost) { api.reviewRecordingDays(key.zone, key.camera) }) {
                is Remote.Ready -> {
                    dates[key] = result.value
                    loadedAt[key] = elapsed()
                }
                is Remote.Failed -> {
                    loadedAt.remove(key)
                    if (!result.failure.canKeepCached) dates.remove(key)
                }
                Remote.Loading -> Unit
            }
        }.also { jobs[key] = it }
    }

    fun clear() {
        jobs.values.forEach { it.cancel() }
        jobs.clear()
        dates.clear()
        loadedAt.clear()
    }
}
