package com.jtn.frigateviewer.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.jtn.frigateviewer.data.ExportInfo
import com.jtn.frigateviewer.data.ExportPages
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.exportPage
import com.jtn.frigateviewer.data.exportsNow
import com.jtn.frigateviewer.data.startedExports

/**
 * Saved Clips' list, a page at a time, kept by the view model so a clip opened
 * from it and closed again finds the pages read so far still there. Each
 * change is made to the list as it is once its request returns, so reading the
 * next page and following the clips in progress never undo one another.
 */
internal class SavedClipList(private val onSessionLost: (UiText?) -> Unit) {
    /** The session's API the list was read from; another one starts it afresh. */
    private var source: FrigateApi? = null

    var pages by mutableStateOf<Remote<ExportPages>>(Remote.Loading)
        private set

    /** The next page: null while none is being read, [Remote.Loading] while one is, and [Remote.Failed] until [retryOlder]. */
    var older by mutableStateOf<Remote<Unit>?>(null)
        private set

    val rows: List<ExportInfo> get() = ready?.rows.orEmpty()

    /** Exports this app started that the server has queued but does not list yet; they are read again until it does. */
    private var queued by mutableStateOf<Set<String>>(emptySet())

    /** Clips deleted here, kept out of any read that began before the delete. */
    private val deleted = HashSet<String>()

    /** There may be an older page, and nothing stops reading it. */
    val wantsOlder: Boolean get() = ready?.more == true && older == null

    /** Some clip in the list read is still being made, or still to begin, so the screen follows it. */
    val pending: Boolean get() = ready != null && (queued.isNotEmpty() || rows.any { it.inProgress })

    private val ready get() = (pages as? Remote.Ready)?.value

    /**
     * Reads the newest page from [api]: in place of the list when [replace] or
     * when there is none yet, and otherwise into it, keeping the older pages.
     * A list already shown stays when the newest page cannot be read.
     */
    suspend fun load(api: FrigateApi, replace: Boolean) {
        use(api)
        val result = loadRemote(onSessionLost) { api.exportPage() }
        if (api !== source) return
        val current = ready
        if (result is Remote.Ready) {
            val next = if (replace || current == null) ExportPages().plus(result.value) else current.newest(result.value)
            show(next)
            if ((replace || !next.more) && older is Remote.Failed) older = null
        } else if (replace || current == null) {
            (result as? Remote.Failed)?.let { pages = it }
        }
    }

    /** Reads the page after the last one, unless one is being read, the last one failed, or there is none. */
    suspend fun loadOlder(api: FrigateApi) {
        if (api !== source) return
        val from = ready?.takeIf { it.more && older == null } ?: return
        older = Remote.Loading
        var outcome: Remote<Unit>? = null
        try {
            val result = loadRemote(onSessionLost) { api.exportPage(from.cursor) }
            val current = ready?.takeIf { api === source && it.cursor == from.cursor }
            if (result is Remote.Ready && current != null) show(current.plus(result.value))
            // A page read for a list since replaced says nothing about the list shown now.
            outcome = (result as? Remote.Failed)?.takeIf { current != null }
        } finally {
            // Left unfinished (the screen closed), the page is read again when it is next wanted.
            if (api === source) older = outcome
        }
    }

    /** Lets the next page be read again after it failed. */
    fun retryOlder() {
        if (older is Remote.Failed) older = null
    }

    /**
     * Adds those of [ids], exports this app started, that the pages read so far
     * do not have, and follows those the server has queued until it lists them.
     */
    suspend fun addStarted(api: FrigateApi, ids: Set<String>) {
        if (api !== source || ready == null) return
        val known = rows.mapTo(HashSet()) { it.id } + deleted
        val missing = ids - known
        if (missing.isEmpty()) {
            queued = queued - known
            return
        }
        val found = loadRemote(onSessionLost) { api.startedExports(missing) }
        if (found !is Remote.Ready || api !== source) return
        ready?.let { show(it.merged(found.value.listed)) }
        val resolved = rows.mapTo(HashSet()) { it.id } + deleted
        queued = (queued - missing - resolved) + (found.value.queued - resolved)
    }

    /** Reads the clips still being made again, and only those, and asks again for the ones still to begin. */
    suspend fun poll(api: FrigateApi) {
        if (api !== source) return
        val making = rows.filter { it.inProgress }
        if (making.isNotEmpty()) {
            val read = loadRemote(onSessionLost) { api.exportsNow(making) }
            if (read is Remote.Ready && api === source) ready?.let { show(it.merged(read.value)) }
        }
        if (queued.isNotEmpty()) addStarted(api, queued)
    }

    /** Drops [id], a clip deleted from the server, now and from any read still on its way. */
    fun removed(id: String) {
        deleted += id
        queued = queued - id
        ready?.let { show(it) }
    }

    /** Forgets the list, for a new session. */
    fun reset() {
        source = null
        pages = Remote.Loading
        older = null
        queued = emptySet()
        deleted.clear()
    }

    private fun show(next: ExportPages) {
        pages = Remote.Ready(next.copy(rows = next.rows.filter { it.id !in deleted }))
    }

    private fun use(api: FrigateApi) {
        if (api === source) return
        reset()
        source = api
    }
}

/**
 * Pure paging-trigger check that waits for the list layout to reflect [rowCount] (plus the optional
 * [OLDER_KEY] footer) before asking for another page.
 */
internal fun isNearSavedClipsEnd(
    totalItemsCount: Int,
    lastVisibleIndex: Int?,
    lastVisibleKey: Any?,
    rowCount: Int,
    hasFooter: Boolean = false,
): Boolean {
    val expected = rowCount + if (hasFooter) 1 else 0
    return rowCount > 0 &&
        lastVisibleIndex != null &&
        totalItemsCount >= expected &&
        (hasFooter || lastVisibleKey != OLDER_KEY) &&
        lastVisibleIndex >= totalItemsCount - LOAD_AHEAD_ROWS
}

/** How many rows from the end of the list the next page is read. */
internal const val LOAD_AHEAD_ROWS = 5
internal const val OLDER_KEY = "older"
