package com.jtn.frigateviewer.widget

import android.appwidget.AppWidgetManager
import android.content.Context
import android.graphics.Paint
import android.graphics.Typeface
import android.util.Log
import android.util.TypedValue
import android.view.View
import android.widget.RemoteViews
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
    val height = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT)
    val compact = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH) in 1..COMPACT_WIDTH_DP ||
        height in 1..COMPACT_HEIGHT_DP
    setInt(R.id.widget_status, "setMaxLines", context.statusLines(height))
    setViewVisibility(R.id.widget_refresh_extra, if (compact) View.GONE else View.INVISIBLE)
    setViewVisibility(R.id.widget_status_inset, if (compact) View.GONE else View.INVISIBLE)
    setViewVisibility(R.id.widget_status, if (compact) View.GONE else View.VISIBLE)
    setViewVisibility(R.id.widget_large_message, if (compact) View.GONE else View.VISIBLE)
    setTextViewTextSize(R.id.widget_label, TypedValue.COMPLEX_UNIT_SP, if (compact) COMPACT_LABEL_SP else LABEL_SP)
    setViewVisibility(R.id.widget_compact_caption, if (compact) View.VISIBLE else View.GONE)
}

private fun Context.statusLines(height: Int): Int {
    val availableDp = (height.takeIf { it > 0 } ?: DEFAULT_HEIGHT_DP) - REFRESH_SPACE_DP
    val scaledHeight = availableDp / resources.configuration.fontScale
    // Reserve a row for the name, then allow up to three comfortably spaced status lines.
    val lines = (scaledHeight / CAPTION_ROW_SP).toInt() - 1
    if (lines > 0) return lines.coerceAtMost(MAX_STATUS_LINES)

    // At large font sizes, allow a tight single line only if both lines fit without font padding.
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
