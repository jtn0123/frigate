package com.jtn.frigateviewer.tunnel

import com.jtn.frigateviewer.WAIT_MS
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
}
