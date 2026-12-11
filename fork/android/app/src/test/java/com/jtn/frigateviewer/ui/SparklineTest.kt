package com.jtn.frigateviewer.ui

import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.HealthHistoryRange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SparklineTest {
    @Test
    fun returnsNullForAllNullOrUnderThreePoints() {
        assertNull(buildSparklineSeries(emptyList(), SparklineScale.PERCENT))
        assertNull(buildSparklineSeries(listOf(null, null, null, null), SparklineScale.PERCENT))
        assertNull(buildSparklineSeries(listOf(10.0, null, 20.0, null), SparklineScale.PERCENT))
        assertNull(buildSparklineSeries(listOf(Double.NaN, 5.0, Double.POSITIVE_INFINITY, 8.0), SparklineScale.ZERO_TO_MAX))
    }

    @Test
    fun handlesFlatSeriesAndAllZeroMaxWithoutNaN() {
        val flatPercent = buildSparklineSeries(listOf(50.0, 50.0, 50.0), SparklineScale.PERCENT)
        assertNotNull(flatPercent)
        assertEquals(1, flatPercent!!.segments.size)
        assertEquals(listOf(0.5f, 0.5f, 0.5f), flatPercent.segments.single().map { it.y })
        assertEquals(50.0, flatPercent.stats.min, 0.0)
        assertEquals(50.0, flatPercent.stats.max, 0.0)
        assertEquals(50.0, flatPercent.stats.latest, 0.0)

        val flatZeroPercent = buildSparklineSeries(listOf(0.0, 0.0, 0.0), SparklineScale.PERCENT)!!
        assertEquals(listOf(0f, 0f, 0f), flatZeroPercent.segments.single().map { it.y })

        val flatMaxPercent = buildSparklineSeries(listOf(100.0, 100.0, 100.0), SparklineScale.PERCENT)!!
        assertEquals(listOf(1f, 1f, 1f), flatMaxPercent.segments.single().map { it.y })

        val flatMs = buildSparklineSeries(listOf(10.0, 10.0, 10.0), SparklineScale.ZERO_TO_MAX)!!
        assertEquals(listOf(1f, 1f, 1f), flatMs.segments.single().map { it.y })

        val zeroMs = buildSparklineSeries(listOf(0.0, 0.0, 0.0), SparklineScale.ZERO_TO_MAX)!!
        zeroMs.segments.single().forEach { pt ->
            assertFalse("y must not be NaN", pt.y.isNaN())
            assertEquals(0f, pt.y, 0f)
        }
    }

    @Test
    fun splitsNullGapsAndHandlesTrailingNulls() {
        val series = buildSparklineSeries(
            listOf(10.0, 20.0, null, 40.0, null, 80.0, 100.0),
            SparklineScale.PERCENT,
        )!!
        assertEquals(3, series.segments.size)
        assertEquals(2, series.segments[0].size)
        assertEquals(1, series.segments[1].size)
        assertEquals(2, series.segments[2].size)
        assertEquals(0f, series.segments[0][0].x, 0.001f)
        assertEquals(3f / 6f, series.segments[1][0].x, 0.001f)
        assertEquals(1f, series.segments[2][1].x, 0.001f)
        assertEquals(0, series.stats.trailingNulls)
        assertEquals(10.0, series.stats.min, 0.0)
        assertEquals(100.0, series.stats.max, 0.0)
        assertEquals(100.0, series.stats.latest, 0.0)
        assertEquals(5, series.stats.count)

        // Trailing nulls leave the right edge open and use the last non-null point as latest.
        val trailing = buildSparklineSeries(listOf(10.0, 20.0, 30.0, null, null), SparklineScale.PERCENT)!!
        assertEquals(1, trailing.segments.size)
        assertEquals(3, trailing.segments.single().size)
        assertEquals(0.5f, trailing.segments.single().last().x, 0.001f)
        assertEquals(1f, trailing.segments.single().last().y, 0.001f)
        assertEquals(30.0, trailing.stats.latest, 0.0)
        assertEquals(2, trailing.stats.trailingNulls)
    }

    @Test
    fun autoScalesPercentWithMinimumTenPointSpanAndDetectorsZeroToMax() {
        // Small 4-point variation uses a centered 10-point window (35..45) so changes remain visible.
        val narrow = buildSparklineSeries(listOf(38.0, 40.0, 42.0), SparklineScale.PERCENT)!!
        assertEquals(0.3f, narrow.segments.single()[0].y, 0.001f)
        assertEquals(0.5f, narrow.segments.single()[1].y, 0.001f)
        assertEquals(0.7f, narrow.segments.single()[2].y, 0.001f)

        // Wide variation spans its own min..max within 0..100.
        val wide = buildSparklineSeries(listOf(12.0, 30.0, 48.0), SparklineScale.PERCENT)!!
        assertEquals(0f, wide.segments.single()[0].y, 0.001f)
        assertEquals(0.5f, wide.segments.single()[1].y, 0.001f)
        assertEquals(1f, wide.segments.single()[2].y, 0.001f)

        // Out-of-bounds values clamp cleanly to 0..100.
        val clamped = buildSparklineSeries(listOf(-5.0, 25.0, 120.0), SparklineScale.PERCENT)!!
        assertEquals(listOf(0f, 0.25f, 1f), clamped.segments.single().map { it.y })

        val ms = buildSparklineSeries(listOf(10.0, 20.0, 40.0), SparklineScale.ZERO_TO_MAX)!!
        assertEquals(listOf(0.25f, 0.5f, 1f), ms.segments.single().map { it.y })

        // Dynamic horizontal span works for 1h (30 cells) and 7d (42 cells) without assuming 48.
        val thirtyCells = buildSparklineSeries(List(30) { it.toDouble() }, SparklineScale.PERCENT)!!
        assertEquals(0f, thirtyCells.segments.single().first().x, 0.001f)
        assertEquals(1f, thirtyCells.segments.single().last().x, 0.001f)

        val fortyTwoCells = buildSparklineSeries(List(42) { it.toDouble() }, SparklineScale.ZERO_TO_MAX)!!
        assertEquals(0f, fortyTwoCells.segments.single().first().x, 0.001f)
        assertEquals(1f, fortyTwoCells.segments.single().last().x, 0.001f)
    }

    @Test
    fun buildsTalkBackDescriptionsForLiveAndTrailingNullSeries() {
        val cpuStats = SparklineStats(min = 12.2, max = 47.8, latest = 20.1, count = 48)
        assertEquals(
            "CPU over the last 24 hours, 12 to 48 percent, now 20 percent",
            sparklineDescription(uiText(R.string.set_health_cpu), HealthHistoryRange.TWENTY_FOUR_HOURS, cpuStats, SparklineScale.PERCENT)
                .english(),
        )
        assertEquals(
            "Memory over the last hour, 12 to 48 percent, now 20 percent",
            sparklineDescription(uiText(R.string.set_health_memory), HealthHistoryRange.ONE_HOUR, cpuStats, SparklineScale.PERCENT)
                .english(),
        )
        assertEquals(
            "CPU over the last 7 days, 12 to 48 percent, now 20 percent",
            sparklineDescription(uiText(R.string.set_health_cpu), HealthHistoryRange.SEVEN_DAYS, cpuStats, SparklineScale.PERCENT)
                .english(),
        )

        // Trailing nulls with cellSeconds explain how long ago the latest point was recorded.
        val staleCpu = cpuStats.copy(trailingNulls = 2)
        assertEquals(
            "CPU over the last 24 hours, 12 to 48 percent, latest 20 percent, 1 hour ago",
            sparklineDescription(
                uiText(R.string.set_health_cpu),
                HealthHistoryRange.TWENTY_FOUR_HOURS,
                staleCpu,
                SparklineScale.PERCENT,
                cellSeconds = 1800,
            ).english(),
        )
        assertEquals(
            "CPU over the last 24 hours, 12 to 48 percent, latest 20 percent",
            sparklineDescription(
                uiText(R.string.set_health_cpu),
                HealthHistoryRange.TWENTY_FOUR_HOURS,
                staleCpu,
                SparklineScale.PERCENT,
                cellSeconds = null,
            ).english(),
        )

        val msStats = SparklineStats(min = 8.1, max = 62.4, latest = 12.0, count = 24)
        assertEquals(
            "Coral over the last 24 hours, 8.1 to 62.4 milliseconds, now 12 milliseconds",
            sparklineDescription(UiText.Plain("Coral"), HealthHistoryRange.TWENTY_FOUR_HOURS, msStats, SparklineScale.ZERO_TO_MAX)
                .english(),
        )
        val oneMs = SparklineStats(min = 0.5, max = 1.0, latest = 1.0, count = 3)
        assertEquals(
            "Coral over the last hour, 0.5 to 1 millisecond, now 1 millisecond",
            sparklineDescription(UiText.Plain("Coral"), HealthHistoryRange.ONE_HOUR, oneMs, SparklineScale.ZERO_TO_MAX)
                .english(),
        )
    }
}
