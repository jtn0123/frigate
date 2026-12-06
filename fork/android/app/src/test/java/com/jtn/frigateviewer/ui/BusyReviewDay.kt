package com.jtn.frigateviewer.ui

import com.jtn.frigateviewer.data.FrigateApi
import mockwebserver3.RecordedRequest

/** Seven full alert pages and one older driveway visitor, behind the first batch. */
internal class BusyReviewDay(private val noon: Long, private val recentVisitors: IntRange = IntRange.EMPTY) {
    fun page(request: RecordedRequest): mockwebserver3.MockResponse {
        val url = request.url
        if (url.queryParameter("severity") == "detection") return json("[]")
        val before = url.queryParameter("before")?.toDouble() ?: Double.POSITIVE_INFINITY
        val limit = url.queryParameter("limit")!!.toInt()
        val last = 7 * FrigateApi.REVIEW_LIMIT + 1
        val rows = (1..last).asSequence().filter { noon - it < before }.take(limit).joinToString(",", "[", "]") { i ->
            val camera = if (i == last || i in recentVisitors) "driveway" else "garden"
            """{"id":"r$i","camera":"$camera","severity":"alert","start_time":${noon - i},"end_time":${noon - i + 1},
                "thumb_path":"/media/frigate/clips/review/r$i.webp","data":{"objects":["person"],"sub_labels":["Alex"]}}"""
        }
        return json(rows)
    }
}
