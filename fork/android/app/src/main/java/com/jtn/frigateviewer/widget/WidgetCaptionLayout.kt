package com.jtn.frigateviewer.widget

import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.res.Configuration
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.util.SizeF
import android.util.TypedValue
import android.view.View
import android.widget.RemoteViews
import androidx.core.os.BundleCompat
import com.jtn.frigateviewer.R

private const val COMPACT_WIDTH_DP = 150
private const val COMPACT_HEIGHT_DP = 95
private const val COMPACT_LABEL_SP = 14f
private const val LABEL_SP = 15f
private const val STATUS_SP = 12f
private const val DEFAULT_HEIGHT_DP = 110 // minHeight in camera_widget_info.xml
private const val REFRESH_SPACE_DP = 50
private const val CAPTION_ROW_SP = 20
private const val MAX_STATUS_LINES = 3

/** Update launcher layout without replacing the current picture, status or click actions. */
internal fun refreshWidgetCaptions(context: Context) {
    val manager = AppWidgetManager.getInstance(context)
    for (id in CameraWidget.ids(context)) {
        runCatching {
            manager.partiallyUpdateAppWidget(id, resizedCaption(context, id))
        }.onFailure { error ->
            Log.w("FrigateWidget", "Widget $id could not be shown: ${error.javaClass.simpleName}")
        }
    }
}

internal fun resizedCaption(context: Context, id: Int) = RemoteViews(context.packageName, R.layout.widget_camera).apply {
    fitCaption(context, id)
}

internal fun RemoteViews.fitCaption(context: Context, id: Int) {
    val options = AppWidgetManager.getInstance(context).getAppWidgetOptions(id)
    val size = options.widgetSize(context.resources.configuration)
    val height = size.height.toInt()
    val lines = context.statusLines(height)
    val compact = size.width.toInt() in 1..COMPACT_WIDTH_DP || height in 1..COMPACT_HEIGHT_DP || lines == 0
    setInt(R.id.widget_status, "setMaxLines", lines)
    setViewVisibility(R.id.widget_refresh_extra, if (compact) View.GONE else View.INVISIBLE)
    setViewVisibility(R.id.widget_status_inset, if (compact) View.GONE else View.INVISIBLE)
    setViewVisibility(R.id.widget_status, if (compact) View.GONE else View.VISIBLE)
    setViewVisibility(R.id.widget_large_message, if (compact) View.GONE else View.VISIBLE)
    setTextViewTextSize(R.id.widget_label, TypedValue.COMPLEX_UNIT_SP, if (compact) COMPACT_LABEL_SP else LABEL_SP)
    setViewVisibility(R.id.widget_compact_caption, if (compact) View.VISIBLE else View.GONE)
}

/** Launchers supply portrait and landscape bounds together, even while only one is displayed. */
private fun Bundle.widgetSize(config: Configuration): SizeF {
    val portrait = config.orientation != Configuration.ORIENTATION_LANDSCAPE
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val sizes = BundleCompat.getParcelableArrayList(this, AppWidgetManager.OPTION_APPWIDGET_SIZES, SizeF::class.java)
        if (sizes != null && sizes.size > 2) {
            // Options from several fold states have no orientation labels. Fit any placement
            // the current screen can contain, including shorter placements on the cover display.
            val fitting = sizes.filter { it.width <= config.screenWidthDp && it.height <= config.screenHeightDp }.ifEmpty { sizes }
            return SizeF(fitting.minOf { it.width }, fitting.minOf { it.height })
        }
        // The portrait placement has the taller cell height. Keep its matching width.
        val byHeight = compareBy<SizeF> { it.height }.thenByDescending { it.width }
        val size = if (portrait) sizes?.maxWithOrNull(byHeight) else sizes?.minWithOrNull(byHeight)
        if (size != null) return size
    }
    val minWidth = getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH)
    val minHeight = getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT)
    val maxWidth = getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, minWidth)
    val maxHeight = getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, minHeight)
    return if (portrait) SizeF(minWidth.toFloat(), maxHeight.toFloat()) else SizeF(maxWidth.toFloat(), minHeight.toFloat())
}

private fun Context.statusLines(height: Int): Int {
    val availableDp = (height.takeIf { it > 0 } ?: DEFAULT_HEIGHT_DP) - REFRESH_SPACE_DP
    val scaledHeight = availableDp / resources.configuration.fontScale
    val lines = (scaledHeight / CAPTION_ROW_SP).toInt() - 1
    if (lines > 0) return lines.coerceAtMost(MAX_STATUS_LINES)

    // A tight single line still fits some short widgets with Android's nonlinear font scaling.
    val metrics = resources.displayMetrics
    val paint = Paint()
    fun lineHeight(sp: Float, face: Typeface): Int {
        paint.typeface = face
        paint.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, metrics)
        return paint.getFontMetricsInt(null)
    }
    val required = lineHeight(LABEL_SP, Typeface.DEFAULT_BOLD) + lineHeight(STATUS_SP, Typeface.DEFAULT)
    return if (availableDp * metrics.density >= required) 1 else 0
}
