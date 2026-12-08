package com.jtn.frigateviewer.tunnel

import com.jtn.frigateviewer.WAIT_MS
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TunnelLogTest {
    @Test
    fun theLogCanBeReadWhileTheTunnelWritesToIt() {
        val log = TunnelLog(capacity = 50, repeatMs = 0)
        val writer = Thread { repeat(20_000) { log.add("line $it") } }
        writer.start()
        // Walking the entries while another thread adds and trims them must
        // not fail, as when the report is built while the tunnel is logging.
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MS)
        while (writer.isAlive) {
            check(System.nanoTime() < deadline) { "Tunnel log writer did not finish within $WAIT_MS ms" }
            log.entries.forEach { it.text.length }
        }
        writer.join(WAIT_MS)
        assertFalse("Tunnel log writer still running", writer.isAlive)
        assertEquals("line 19999", log.entries.last().text)
    }

    @Test
    fun dedupeComparesReportDetailSoDistinctRoutesStayInReport() {
        var now = 1_000L
        val log = TunnelLog(clock = { now }, repeatMs = 2_000L)
        log.add("Direct check: not reached", reportDetail = "2500 ms, route 3")
        now += 500L
        // Same screen text and same report detail within repeat window is suppressed.
        log.add("Direct check: not reached", reportDetail = "2500 ms, route 3")
        assertEquals(1, log.entries.size)
        // Same screen text with a different route in reportDetail is preserved.
        now += 500L
        log.add("Direct check: not reached", reportDetail = "2500 ms, route 4")
        assertEquals(2, log.entries.size)
        assertTrue("route 3" in log.entries[0].reportText)
        assertTrue("route 4" in log.entries[1].reportText)
    }

    @Test
    fun probeScreenDetailHidesOriginAndRouteProbeJargonWhileKeepingReportDetail() {
        val origin = Probe(Reach.ORIGIN_ERROR, "origin answered Wi-Fi to https port 443 at a public host (HTTP 503)")
        assertEquals("Frigate answered with an error", origin.screenDetail())
        assertFalse("origin" in origin.screenDetail().lowercase())
        assertTrue("origin answered" in origin.reportNote("42 ms, route 1"))
        assertTrue("HTTP 503" in origin.reportNote("42 ms, route 1"))

        val probeFailure = Probe(
            Reach.NOT_DIRECT,
            "not reached VPN to https port 443 at a hostname ending .private (route probe failed (SecurityException))",
        )
        assertEquals("not reached VPN to https port 443 at a hostname ending .private (check failed)", probeFailure.screenDetail())
        assertFalse("route probe failed" in probeFailure.screenDetail())
        assertTrue("route probe failed (SecurityException)" in probeFailure.reportNote("18 ms, route 2"))
    }
}
