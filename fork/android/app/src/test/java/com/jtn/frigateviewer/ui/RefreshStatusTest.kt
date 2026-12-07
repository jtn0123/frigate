package com.jtn.frigateviewer.ui

import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.Remote
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A failed refresh keeps the data on screen only when the failure says nothing about it. */
class RefreshStatusTest {
    @Test
    fun aRefreshCancelledByARouteChangeKeepsTheShownDataAsCached() {
        val status = RefreshStatus(clock = { 1_000L })
        val ready = status.finish(Remote.Loading, Remote.Ready("cameras"))

        val after = status.finish(ready, Remote.Failed(Failure.Cancelled))

        assertEquals(Remote.Ready("cameras"), after)
        assertEquals(1_000L, status.cachedAt)
        assertEquals(Failure.Cancelled, status.lastFailure)

        status.restore(500L)
        assertEquals(500L, status.cachedAt)
        assertNull(status.lastFailure)
    }

    @Test
    fun aRefusedRefreshReplacesTheShownData() {
        val status = RefreshStatus(clock = { 1_000L })
        val ready = status.finish(Remote.Loading, Remote.Ready("cameras"))
        val refused = Remote.Failed(Failure.Http(403, null))

        val after = status.finish(ready, refused)

        assertEquals(refused, after)
        assertNull(status.cachedAt)
        assertNull(status.lastFailure)
    }
}
