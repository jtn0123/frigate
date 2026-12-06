package com.jtn.frigateviewer.ui

import androidx.compose.runtime.mutableStateMapOf
import com.jtn.frigateviewer.data.Remote
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Send marks in tap order. Keep the latest optimistic state while an earlier request finishes. */
internal class ReviewMarkWrites(private val scope: CoroutineScope) {
    val pending = mutableStateMapOf<String, Boolean>()
    private val confirmed = mutableMapOf<String, Boolean>()
    private val latest = mutableMapOf<String, Any>()
    private var tail: Job? = null
    private var generation = 0

    fun enqueue(
        ids: Set<String>,
        reviewed: Boolean,
        send: suspend (Set<String>) -> Remote<Unit>,
        finish: (Set<String>, Remote.Failed?) -> Unit,
    ): Job {
        val ticket = Any()
        ids.forEach {
            confirmed.putIfAbsent(it, !reviewed)
            latest[it] = ticket
            pending[it] = reviewed
        }
        val started = generation
        val previous = tail
        return scope.launch {
            previous?.join()
            if (generation != started) return@launch
            val changed = ids.filterTo(mutableSetOf()) { confirmed[it] != reviewed }
            val failure = if (changed.isEmpty()) null else send(changed) as? Remote.Failed
            if (generation != started) return@launch
            if (failure == null) changed.forEach { confirmed[it] = reviewed }
            val settled = ids.filter { latest[it] === ticket }
            settled.forEach {
                pending.remove(it)
                confirmed.remove(it)
                latest.remove(it)
            }
            finish(changed.intersect(settled.toSet()), failure)
        }.also { tail = it }
    }

    fun clear() {
        generation++
        tail = null
        latest.clear()
        confirmed.clear()
        pending.clear()
    }
}
