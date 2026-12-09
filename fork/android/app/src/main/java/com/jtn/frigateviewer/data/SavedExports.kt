package com.jtn.frigateviewer.data

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** How many exports Saved Clips reads at a time; Frigate's Exports page lists them all. */
internal const val SAVED_CLIP_PAGE = 100

/**
 * One page of exports, newest first by recording date and then by ID, as the
 * server orders them: the newest, or with [after] (the last row of the page
 * before) the ones just older than it.
 */
internal suspend fun FrigateApi.exportPage(after: ExportInfo? = null, limit: Int = SAVED_CLIP_PAGE): List<ExportInfo> {
    val address = url("api/exports").newBuilder().addQueryParameter("limit", limit.toString())
    after?.date?.let { date -> address.addQueryParameter("before", date.toString()).addQueryParameter("before_id", after.id) }
    return getJson(address.build())
}

/**
 * Saved Clips as read so far: [rows] newest first, the server's pages in order
 * with any export read on its own merged in by date. The next page starts
 * after [cursor], the last row of the last page, and [more] says one may remain.
 */
internal data class ExportPages(val rows: List<ExportInfo> = emptyList(), val cursor: ExportInfo? = null, val more: Boolean = true) {
    /**
     * With [page], the page read after [cursor], added. A page shorter than
     * [limit] is the last. An older server ignores the cursor and the limit and
     * sends rows it sent before, so a page that adds no new export, or has
     * more rows than asked for, is the last one too.
     */
    fun plus(page: List<ExportInfo>, limit: Int = SAVED_CLIP_PAGE): ExportPages {
        val known = rows.mapTo(HashSet()) { it.id }
        val fresh = page.filter { it.id !in known }
        val last = page.lastOrNull()
        return ExportPages(ordered(rows + fresh), last ?: cursor, page.size == limit && fresh.isNotEmpty() && last?.date != null)
    }

    /** With [read] in place of the rows of the same IDs, and added where there are none; a null drops its row. */
    fun merged(read: Map<String, ExportInfo?>): ExportPages =
        copy(rows = ordered(rows.filter { it.id !in read } + read.values.filterNotNull()))

    /**
     * With the newest [page] read again: its rows updated or added, and the
     * older pages kept. A row as new as the page's last that the page does not
     * have was deleted elsewhere and is dropped. A page that is not full, or is
     * fuller than asked for, is the whole list, so it takes the list's place.
     */
    fun newest(page: List<ExportInfo>, limit: Int = SAVED_CLIP_PAGE): ExportPages {
        val last = page.lastOrNull()
        if (page.size != limit || last == null) return ExportPages().plus(page, limit)
        val read = page.mapTo(HashSet()) { it.id }
        val advanced = cursor == null || order.compare(last, cursor) > 0
        return copy(
            rows = ordered(page + rows.filter { it.id !in read && order.compare(it, last) > 0 }),
            cursor = if (advanced) last else cursor,
            more = if (advanced) last.date != null else more,
        )
    }

    private companion object {
        /** The server's order: recording date, newest first, then ID; an export with no date last. */
        val order = compareByDescending<ExportInfo> { it.date }.thenByDescending { it.id }

        fun ordered(rows: List<ExportInfo>) = rows.sortedWith(order)
    }
}

/**
 * Exports [rows] as the server has them now, read one at a time by ID. A failed
 * job loses its export's row, so one that is gone is kept as failed when its job
 * says so, and is null, to drop, otherwise.
 */
internal suspend fun FrigateApi.exportsNow(rows: List<ExportInfo>): Map<String, ExportInfo?> = rows.associate { row ->
    val failed = row.copy(inProgress = false, videoPath = "", failedJob = true)
    row.id to (exportInfo(row.id) ?: failed.takeIf { exportJob(row.id)?.failed == true })
}

/** Exports this app started: [listed], those the server has, and [queued], those it has yet to begin. */
internal data class StartedExports(val listed: Map<String, ExportInfo> = emptyMap(), val queued: Set<String> = emptySet())

/**
 * Exports [ids], ones this app started, read by ID. The server lists an export
 * only once its job begins, so one it does not have yet while its job is
 * queued or running is [StartedExports.queued], to read again. One with
 * neither, or whose job has ended, is left out.
 */
internal suspend fun FrigateApi.startedExports(ids: Collection<String>): StartedExports {
    val listed = HashMap<String, ExportInfo>()
    val queued = HashSet<String>()
    for (id in ids) {
        val info = exportInfo(id)
        if (info != null) {
            listed[id] = info
        } else if (exportJob(id)?.waiting == true) {
            queued += id
        }
    }
    return StartedExports(listed, queued)
}

internal suspend fun FrigateApi.deleteExport(id: String) {
    val body = buildJsonObject { put("ids", JsonArray(listOf(JsonPrimitive(id)))) }.toString().toRequestBody(FrigateApi.JSON)
    call(Request.Builder().url(url("api/exports/delete")).post(body).build()) {}
}

/** Both playback and download use the authenticated server and its configured base path. */
internal fun FrigateApi.exportUrl(info: ExportInfo) = url(info.videoPath.removePrefix("/media/frigate/").trimStart('/'))
