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
internal class ReviewRecordingDays(private val scope: CoroutineScope, private val onSessionLost: (UiText?) -> Unit) {
    private val dates = mutableStateMapOf<ReviewDayScope, List<LocalDate>>()
    private val jobs = mutableMapOf<ReviewDayScope, Job>()
    private val failed = mutableSetOf<ReviewDayScope>()

    private var date: LocalDate? = null
    private var zone: ZoneId? = null

    operator fun get(key: ReviewDayScope) = dates[key]

    fun load(api: FrigateApi, key: ReviewDayScope, refresh: Boolean = false): Job? {
        if (key.today != date || key.zone != zone) {
            clear()
            date = key.today
            zone = key.zone
        }
        if (jobs[key]?.isActive == true) return null
        if (!refresh && key in dates && key !in failed) return null
        return scope.launch {
            when (val result = loadRemote(onSessionLost) { api.reviewRecordingDays(key.zone, key.camera) }) {
                is Remote.Ready -> {
                    dates[key] = result.value
                    failed.remove(key)
                }
                is Remote.Failed -> {
                    failed.add(key)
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
        failed.clear()
    }
}
