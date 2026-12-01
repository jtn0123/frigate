package com.jtn.frigateviewer.tunnel

/** Records successful routes by physical Android network and DNS configuration. Invalidated on changes in trust or profile. */
internal class RouteEvidence(private val clock: () -> Long) {
    private data class Entry(val at: Long, val probe: Probe)
    private val working = mutableMapOf<Any, Entry>()

    fun decided(key: Any?, probe: Probe, reused: Boolean, cacheable: Boolean) {
        if (!cacheable) {
            forget(key)
        } else if (!reused) {
            remember(key, probe)
        }
    }

    fun remember(key: Any?, probe: Probe) {
        working.entries.removeAll { clock() - it.value.at !in 0 until MAX_AGE_MS }
        if (key != null) {
            if (probe.reach == Reach.ORIGIN_ERROR) forget(key) else working[key] = Entry(clock(), probe)
        }
    }

    fun recent(key: Any?): Probe? = working[key]?.takeIf { clock() - it.at in 0 until MAX_AGE_MS }?.probe

    fun forget(key: Any?) {
        working.remove(key)
    }

    fun clear() = working.clear()

    private companion object {
        const val MAX_AGE_MS = 180_000L
    }
}
