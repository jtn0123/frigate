package com.jtn.frigateviewer.ui

import androidx.compose.runtime.mutableStateMapOf
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.ReviewItem
import com.jtn.frigateviewer.data.review
import java.net.HttpURLConnection.HTTP_NOT_FOUND
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** An opened event can outlive the daily list. Keep its individual server response for restore and retry. */
internal class HistoricalEvents(private val scope: CoroutineScope, private val onSessionLost: (UiText?) -> Unit) {
    private val items = mutableStateMapOf<String, Remote<ReviewItem>>()
    val loading get() = items.filterValues { it == Remote.Loading }.keys

    fun remember(item: ReviewItem) {
        items[item.id] = Remote.Ready(item)
    }

    fun find(id: String) = (items[id] as? Remote.Ready)?.value

    fun unavailable(id: String) = items[id]?.takeUnless { result ->
        result is Remote.Failed && (result.failure as? Failure.Http)?.code == HTTP_NOT_FOUND
    }

    fun restore(api: FrigateApi, id: String) {
        if (items[id] is Remote.Loading || items[id] is Remote.Ready) return
        items[id] = Remote.Loading
        scope.launch {
            val result = loadRemote(onSessionLost) { api.review(id) }
            if (items[id] == Remote.Loading) items[id] = result
        }
    }

    fun mark(ids: Set<String>, reviewed: Boolean) {
        for (id in ids) find(id)?.let { remember(it.copy(reviewed = reviewed)) }
    }

    fun clear() = items.clear()
}
