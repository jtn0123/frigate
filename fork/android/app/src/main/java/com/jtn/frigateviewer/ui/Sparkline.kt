package com.jtn.frigateviewer.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.HealthHistory
import com.jtn.frigateviewer.data.HealthHistoryRange
import com.jtn.frigateviewer.data.IssueSeverity
import kotlin.math.roundToInt

/** How raw values are mapped onto the sparkline's vertical axis. */
enum class SparklineScale {
    /** Fixed 0 to 100 range, for CPU and memory percentages. */
    PERCENT,

    /** Dynamic 0 to max range, for detector inference milliseconds. */
    ZERO_TO_MAX,
}

/** One normalized coordinate in a sparkline segment: x in [0, 1], y in [0, 1] (0 = bottom, 1 = top). */
data class SparklinePoint(val x: Float, val y: Float)

/** Summary statistics across the non-null points of a sparkline, for TalkBack descriptions. */
data class SparklineStats(
    val min: Double,
    val max: Double,
    val latest: Double,
    val count: Int,
)

/** Contiguous non-null segments ready to draw, separated wherever input cells were null. */
data class SparklineSeries(
    val segments: List<List<SparklinePoint>>,
    val stats: SparklineStats,
)

/**
 * Scales [values] into contiguous [SparklineSeries] segments or returns null when fewer
 * than [HealthHistory.MIN_SPARKLINE_POINTS] valid points are present. Null entries create
 * gaps between segments and are never treated as zero.
 */
internal fun buildSparklineSeries(
    values: List<Double?>,
    scale: SparklineScale,
): SparklineSeries? {
    val valid = values.mapNotNull { it?.takeIf(Double::isFinite) }
    if (valid.size < HealthHistory.MIN_SPARKLINE_POINTS) return null

    val minVal = valid.min()
    val maxVal = valid.max()
    val latestVal = valid.last()
    val upperBound = when (scale) {
        SparklineScale.PERCENT -> PERCENT_UPPER_BOUND
        SparklineScale.ZERO_TO_MAX -> maxVal
    }
    val denom = (values.size - 1).coerceAtLeast(1).toFloat()

    val segments = mutableListOf<List<SparklinePoint>>()
    var current = mutableListOf<SparklinePoint>()
    values.forEachIndexed { index, raw ->
        val finite = raw?.takeIf(Double::isFinite)
        if (finite == null) {
            if (current.isNotEmpty()) {
                segments += current
                current = mutableListOf()
            }
        } else {
            val y = if (upperBound > 0.0) {
                (finite.coerceAtLeast(0.0) / upperBound).toFloat().coerceIn(0f, 1f)
            } else {
                0f
            }
            current += SparklinePoint(x = index / denom, y = y)
        }
    }
    if (current.isNotEmpty()) segments += current

    return SparklineSeries(
        segments = segments,
        stats = SparklineStats(min = minVal, max = maxVal, latest = latestVal, count = valid.size),
    )
}

/** TalkBack description such as "CPU over the last 24 hours, 12 to 48 percent, now 20 percent". */
internal fun sparklineDescription(
    metricName: UiText,
    range: HealthHistoryRange,
    stats: SparklineStats,
    scale: SparklineScale,
): UiText {
    val rangeText = when (range) {
        HealthHistoryRange.ONE_HOUR -> uiPlural(R.plurals.health_sparkline_range_hours, 1)
        HealthHistoryRange.TWENTY_FOUR_HOURS -> uiPlural(R.plurals.health_sparkline_range_hours, HOURS_PER_DAY)
        HealthHistoryRange.SEVEN_DAYS -> uiPlural(R.plurals.health_sparkline_range_days, DAYS_PER_WEEK)
    }
    return when (scale) {
        SparklineScale.PERCENT -> uiText(
            R.string.health_sparkline_desc_range,
            metricName,
            rangeText,
            stats.min.roundToInt().toString(),
            uiPlural(R.plurals.health_sparkline_percent, stats.max.roundToInt()),
            uiPlural(R.plurals.health_sparkline_percent, stats.latest.roundToInt()),
        )
        SparklineScale.ZERO_TO_MAX -> {
            val minText = decimal(stats.min)
            val maxText = UiText.Plural(
                R.plurals.health_sparkline_milliseconds,
                pluralQuantityForDecimal(stats.max),
                listOf(decimal(stats.max)),
            )
            val latestText = UiText.Plural(
                R.plurals.health_sparkline_milliseconds,
                pluralQuantityForDecimal(stats.latest),
                listOf(decimal(stats.latest)),
            )
            uiText(R.string.health_sparkline_desc_range, metricName, rangeText, minText, maxText, latestText)
        }
    }
}

/** Compact line chart drawn on a Compose [Canvas] with gaps where data is missing. */
@Composable
internal fun Sparkline(
    series: SparklineSeries,
    color: Color,
    contentDescription: String,
    modifier: Modifier = Modifier,
) {
    Canvas(
        modifier.semantics { this.contentDescription = contentDescription },
    ) {
        val strokePx = 1.75.dp.toPx()
        val inset = strokePx
        val plotWidth = (size.width - inset * 2f).coerceAtLeast(1f)
        val plotHeight = (size.height - inset * 2f).coerceAtLeast(1f)
        val stroke = Stroke(width = strokePx, cap = StrokeCap.Round, join = StrokeJoin.Round)

        series.segments.forEach { segment ->
            if (segment.size == 1) {
                val pt = segment.first()
                drawCircle(
                    color = color,
                    radius = strokePx * 0.75f,
                    center = Offset(
                        x = inset + pt.x * plotWidth,
                        y = inset + (1f - pt.y) * plotHeight,
                    ),
                )
            } else if (segment.size > 1) {
                val path = Path()
                segment.forEachIndexed { idx, pt ->
                    val px = inset + pt.x * plotWidth
                    val py = inset + (1f - pt.y) * plotHeight
                    if (idx == 0) path.moveTo(px, py) else path.lineTo(px, py)
                }
                drawPath(path = path, color = color, style = stroke)
            }
        }
    }
}

/** Segmented 1h / 24h / 7d range switch for Server health sparklines. */
@Composable
internal fun HistoryRangeSwitch(
    selected: HealthHistoryRange,
    onSelect: (HealthHistoryRange) -> Unit,
    modifier: Modifier = Modifier,
) {
    val ranges = HealthHistoryRange.entries
    SingleChoiceSegmentedButtonRow(modifier.fillMaxWidth()) {
        ranges.forEachIndexed { index, range ->
            val isSelected = range == selected
            val labelRes = when (range) {
                HealthHistoryRange.ONE_HOUR -> R.string.health_history_range_1h
                HealthHistoryRange.TWENTY_FOUR_HOURS -> R.string.health_history_range_24h
                HealthHistoryRange.SEVEN_DAYS -> R.string.health_history_range_7d
            }
            val descRes = when (range) {
                HealthHistoryRange.ONE_HOUR -> R.string.health_history_range_1h_desc
                HealthHistoryRange.TWENTY_FOUR_HOURS -> R.string.health_history_range_24h_desc
                HealthHistoryRange.SEVEN_DAYS -> R.string.health_history_range_7d_desc
            }
            val desc = stringResource(descRes)
            SegmentedButton(
                selected = isSelected,
                onClick = { onSelect(range) },
                shape = SegmentedButtonDefaults.itemShape(index, ranges.size),
                colors = SegmentedButtonDefaults.colors(
                    activeContainerColor = MaterialTheme.colorScheme.primaryContainer,
                    activeContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    inactiveContainerColor = Color.Transparent,
                    inactiveContentColor = Palette.TextSecondary,
                ),
                border = SegmentedButtonDefaults.borderStroke(
                    if (isSelected) Palette.AccentText else Palette.Outline,
                ),
                icon = {},
                modifier = Modifier.semantics { contentDescription = desc },
            ) {
                Text(stringResource(labelRes), style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

@Composable
internal fun sparklineSeverityColor(severity: IssueSeverity?): Color = when (severity) {
    IssueSeverity.PROBLEM -> healthProblemColor()
    IssueSeverity.WARNING -> healthWarnColor()
    null -> Palette.AccentText
}

private fun pluralQuantityForDecimal(value: Double): Int = if (decimal(value) == "1") 1 else 2

private const val PERCENT_UPPER_BOUND = 100.0
private const val HOURS_PER_DAY = 24
private const val DAYS_PER_WEEK = 7
