package com.jtn.frigateviewer.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.ReviewItem
import com.jtn.frigateviewer.data.TrackedObject
import com.jtn.frigateviewer.data.trackedObject

/** Keep completed reads while stepping between events. Leaving the item cancels its pending read. */
@Composable
internal fun eventObjects(api: FrigateApi, item: ReviewItem, searchHit: TrackedObject?): List<TrackedObject> {
    val cache = remember(api) { mutableStateMapOf<String, TrackedObject>() }
    val ids = remember(item.data.detections, searchHit) { (item.data.detections + listOfNotNull(searchHit?.id)).distinct() }
    val sessionLost = LocalSessionLost.current
    LaunchedEffect(api, item.id, ids) {
        for (id in ids) {
            if (id in cache) continue
            val result = loadRemote({ sessionLost() }) { api.trackedObject(id) }
            if (result is Remote.Ready && result.value.id == id && result.value.camera == item.camera) cache[id] = result.value
        }
    }
    return ids.mapNotNull { cache[it] ?: searchHit?.takeIf { hit -> hit.id == it } }
}
