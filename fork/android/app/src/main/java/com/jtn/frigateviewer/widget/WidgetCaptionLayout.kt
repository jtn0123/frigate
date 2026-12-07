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
import kotlin.math.roundToInt

private const val COMPACT_WIDTH_DP = 150
private const val COMPACT_HEIGHT_DP = 95
private const val COMPACT_LABEL_SP = 14f
private const val LABEL_SP = 15f
private const val STATUS_SP = 12f
private const val DEFAULT_HEIGHT_DP = 110 // minHeight in camera_widget_info.xml
private const val REFRESH_SPACE_DP = 50
private const val REFRESH_TEXT_INSET_DP = 40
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

internal class CaptionIds(landscape: Boolean) {
    val label = if (landscape) R.id.widget_land_label else R.id.widget_label
    val status = if (landscape) R.id.widget_land_status else R.id.widget_status
    val refreshAnchor = if (landscape) R.id.widget_land_refresh_anchor else R.id.widget_refresh_anchor
    val refreshExtra = if (landscape) R.id.widget_land_refresh_extra else R.id.widget_refresh_extra
    val briefStatus = if (landscape) R.id.widget_land_brief_status else R.id.widget_brief_status
    val statusInset = if (landscape) R.id.widget_land_status_inset else R.id.widget_status_inset
    val message = if (landscape) R.id.widget_land_large_message else R.id.widget_large_message
    val compactRefreshInset = if (landscape) R.id.widget_land_compact_refresh_inset else R.id.widget_compact_refresh_inset
    val compact = if (landscape) R.id.widget_land_compact_caption else R.id.widget_compact_caption
}

internal class WidgetFits(private val context: Context, id: Int) {
    private val options = AppWidgetManager.getInstance(context).getAppWidgetOptions(id)

    fun applyTo(views: RemoteViews, landscape: Boolean): CaptionIds {
        val ids = CaptionIds(landscape)
        views.fitCaption(context, options.widgetSize(context.resources.configuration, landscape), ids)
        return ids
    }
}

// AppWidgetService merges only top-level actions. Keep both fits in the mergeable outer
// layout so a resize survives a later host rotation with the provider process stopped.
internal fun resizedCaption(context: Context, id: Int) = RemoteViews(context.packageName, R.layout.widget_camera).apply {
    val fits = WidgetFits(context, id)
    fits.applyTo(this, landscape = true)
    fits.applyTo(this, landscape = false)
}

private fun RemoteViews.fitCaption(context: Context, size: SizeF, ids: CaptionIds) {
    val height = size.height.toInt()
    val lines = context.statusLines(height)
    val compact = size.width.toInt() in 1..COMPACT_WIDTH_DP || height in 1..COMPACT_HEIGHT_DP || lines == 0
    placeRefresh(context, ids, beside = lines == 0 && context.resources.configuration.fontScale > 1f)
    setInt(ids.status, "setMaxLines", lines)
    setViewVisibility(ids.refreshExtra, if (compact) View.GONE else View.INVISIBLE)
    setViewVisibility(ids.statusInset, if (compact) View.GONE else View.INVISIBLE)
    setViewVisibility(ids.status, if (!compact && lines > 1) View.VISIBLE else View.GONE)
    setViewVisibility(ids.briefStatus, if (!compact && lines == 1) View.VISIBLE else View.GONE)
    setViewVisibility(ids.message, if (compact) View.GONE else View.VISIBLE)
    setTextViewTextSize(ids.label, TypedValue.COMPLEX_UNIT_SP, if (compact) COMPACT_LABEL_SP else LABEL_SP)
    setViewVisibility(ids.compact, if (compact) View.VISIBLE else View.GONE)
}

private fun RemoteViews.placeRefresh(context: Context, ids: CaptionIds, beside: Boolean) {
    val density = context.resources.displayMetrics.density
    val end = if (beside) (REFRESH_TEXT_INSET_DP * density).roundToInt() else 0
    val rtl = context.resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL
    setViewPadding(ids.label, if (rtl) end else 0, 0, if (rtl) 0 else end, 0)
    setViewPadding(ids.compactRefreshInset, end, 0, 0, 0)
    setViewVisibility(ids.refreshAnchor, if (beside) View.GONE else View.INVISIBLE)
}

/** Launchers supply portrait and landscape bounds together, even while only one is displayed. */
private fun Bundle.widgetSize(config: Configuration, landscape: Boolean): SizeF {
    val portrait = !landscape
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        // Pixel Launcher can report each placement twice. Count distinct sizes before
        // deciding whether we need the conservative fit for several fold states.
        val sizes = BundleCompat.getParcelableArrayList(this, AppWidgetManager.OPTION_APPWIDGET_SIZES, SizeF::class.java)
            ?.distinctBy { it.width.roundToInt() to it.height.roundToInt() }
        if (sizes != null && sizes.size > 2) {
            // Options from several fold states have no orientation labels. Fit any placement
            // the current screen can contain, including shorter placements on the cover display.
            val swap = landscape != (config.orientation == Configuration.ORIENTATION_LANDSCAPE)
            val width = if (swap) config.screenHeightDp else config.screenWidthDp
            val height = if (swap) config.screenWidthDp else config.screenHeightDp
            val fitting = sizes.filter { it.width <= width && it.height <= height }.ifEmpty { sizes }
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
