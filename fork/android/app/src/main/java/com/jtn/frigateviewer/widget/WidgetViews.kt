package com.jtn.frigateviewer.widget

import android.appwidget.AppWidgetManager
import android.content.Context
import android.text.format.DateFormat
import android.util.TypedValue
import android.view.View
import android.widget.RemoteViews
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.ui.dayLabel
import com.jtn.frigateviewer.ui.text
import java.time.Instant
import java.time.ZoneId
import java.util.Date

/** Always describes the entire view: launchers may reapply it to yesterday's layout. */
internal fun views(
    context: Context,
    id: Int,
    choice: WidgetChoice?,
    content: WidgetContent,
    cached: WidgetPicture? = null,
    now: Long = System.currentTimeMillis(),
): RemoteViews = RemoteViews(context.packageName, R.layout.widget_camera).apply {
    val private = content.redacted
    val picture = choice?.let { content.pictureFor(cached) }
    val message = context.emptyMessage(choice, content)
    val label = choice?.label.orEmpty().takeUnless { private }.orEmpty()
    setTextViewText(R.id.widget_label, label)
    setViewVisibility(R.id.widget_label, if (label.isEmpty()) View.GONE else View.VISIBLE)
    val caption = picture?.let { context.caption(it, now, content) }.orEmpty()
    setTextViewText(R.id.widget_status, caption)
    val problem = when {
        picture == null -> message
        picture.offline -> caption
        else -> context.status(content)
    }
    setTextViewText(R.id.widget_problem, problem)
    setViewVisibility(R.id.widget_problem, if (problem.isEmpty()) View.GONE else View.VISIBLE)
    setInt(R.id.widget_problem, "setMaxLines", if (label.isEmpty()) 2 else 1)
    fitCaption(context, id)
    setTextViewText(R.id.widget_message, message)
    setViewVisibility(R.id.widget_message, if (picture == null) View.VISIBLE else View.GONE)
    if (picture == null) setImageViewResource(R.id.widget_frame, 0) else setImageViewBitmap(R.id.widget_frame, picture.bitmap)
    val count = (content as? WidgetContent.Ready)?.toReview.takeIf { picture != null } ?: 0
    val badge = showBadge(context, count)
    val description = listOf(label, if (picture == null) message else caption, badge).filter(String::isNotEmpty).joinToString(", ")
    setContentDescription(android.R.id.background, description)
    setOnClickPendingIntent(R.id.widget_badge, CameraWidget.reviewIntent(context))
    setOnClickPendingIntent(R.id.widget_refresh, CameraWidget.refreshIntent(context, id))
    setOnClickPendingIntent(android.R.id.background, bodyIntent(context, id, choice, content))
}

private fun WidgetContent.pictureFor(cached: WidgetPicture?): WidgetPicture? = when {
    redacted -> null
    this is WidgetContent.Ready -> picture
    this is WidgetContent.CameraOffline -> newerPreview(cached) ?: cached
    else -> cached
}

/** A live frame takes priority. Offline frames carry only their local receipt time. */
internal fun WidgetContent.CameraOffline.newerPreview(cached: WidgetPicture?): WidgetPicture? =
    preview?.takeIf { cached == null || (cached.offline && it.fetchedAt > cached.fetchedAt) }

private fun Context.emptyMessage(choice: WidgetChoice?, content: WidgetContent): String = when {
    choice == null -> getString(R.string.widget_choose_camera)
    content is WidgetContent.CameraOffline || content is WidgetContent.Ready -> getString(R.string.widget_no_picture)
    else -> status(content)
}

private const val COMPACT_WIDTH_DP = 150
private const val COMPACT_HEIGHT_DP = 95
private const val COMPACT_LABEL_SP = 14f
private const val LABEL_SP = 15f
private const val TWO_STATUS_LINES_HEIGHT_DP = 110
private const val THREE_STATUS_LINES_HEIGHT_DP = 130

internal fun resizedCaption(context: Context, id: Int) = RemoteViews(context.packageName, R.layout.widget_camera).apply {
    fitCaption(context, id)
}

private fun RemoteViews.fitCaption(context: Context, id: Int) {
    val options = AppWidgetManager.getInstance(context).getAppWidgetOptions(id)
    val height = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT)
    val compact = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH) in 1..COMPACT_WIDTH_DP ||
        height in 1..COMPACT_HEIGHT_DP
    val statusLines = when {
        height >= THREE_STATUS_LINES_HEIGHT_DP -> 3
        height >= TWO_STATUS_LINES_HEIGHT_DP -> 2
        else -> 1
    }
    setInt(R.id.widget_status, "setMaxLines", statusLines)
    setViewVisibility(R.id.widget_refresh_extra, if (compact) View.GONE else View.INVISIBLE)
    setViewVisibility(R.id.widget_status, if (compact) View.GONE else View.VISIBLE)
    setViewVisibility(R.id.widget_large_message, if (compact) View.GONE else View.VISIBLE)
    setTextViewTextSize(R.id.widget_label, TypedValue.COMPLEX_UNIT_SP, if (compact) COMPACT_LABEL_SP else LABEL_SP)
    setViewVisibility(R.id.widget_compact_caption, if (compact) View.VISIBLE else View.GONE)
}

private fun bodyIntent(context: Context, id: Int, choice: WidgetChoice?, content: WidgetContent) =
    if (choice == null || (content is WidgetContent.Failed && content.chooseAnother)) {
        CameraWidget.setupIntent(context, id)
    } else {
        CameraWidget.openIntent(context, id, choice.camera.takeUnless { content.redacted })
    }

private fun Context.caption(picture: WidgetPicture, now: Long, content: WidgetContent): String {
    // Frigate does not supply the capture time of an offline preview.
    if (picture.offline) {
        return listOfNotNull(status(content).takeIf(String::isNotEmpty), getString(R.string.widget_camera_offline))
            .distinct().joinToString(" · ")
    }
    val fetched = Date(picture.fetchedAt)
    val zone = ZoneId.systemDefault()
    val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    val time = DateFormat.getTimeFormat(this).format(fetched)
    val day = fetched.toInstant().atZone(zone).toLocalDate()
    val stamp = if (day == today) time else getString(R.string.widget_date_time, dayLabel(day, today).resolve(resources), time)
    return listOfNotNull(
        status(content).takeIf(String::isNotEmpty),
        getString(if (content is WidgetContent.CameraOffline) R.string.widget_last_picture else R.string.widget_updated, stamp),
    ).joinToString(" · ")
}

private fun RemoteViews.showBadge(context: Context, count: Int): String {
    val number = if (count > MAX_BADGE) context.getString(R.string.widget_badge_more, MAX_BADGE) else count.toString()
    setTextViewText(R.id.widget_badge, number)
    val description = when {
        count > MAX_BADGE -> context.resources.getQuantityString(R.plurals.widget_many_alerts, MAX_BADGE, MAX_BADGE)
        count > 0 -> context.resources.getQuantityString(R.plurals.widget_account_alerts, count, count)
        else -> ""
    }
    setContentDescription(R.id.widget_badge, description)
    setViewVisibility(R.id.widget_badge, if (count > 0) View.VISIBLE else View.GONE)
    return description
}

private fun Context.status(content: WidgetContent): String = when (content) {
    WidgetContent.SignedOut, WidgetContent.LoginRedirect -> getString(R.string.widget_sign_in)
    WidgetContent.AwaitingStorage -> getString(R.string.widget_awaiting_storage)
    WidgetContent.Locked -> getString(R.string.widget_picture_locked)
    is WidgetContent.CameraOffline -> getString(R.string.widget_camera_offline)
    WidgetContent.Interrupted -> getString(R.string.widget_interrupted)
    WidgetContent.Requested -> getString(R.string.widget_requested)
    WidgetContent.Refreshing -> getString(R.string.widget_refreshing)
    is WidgetContent.Ready -> ""
    is WidgetContent.Failed -> failureStatus(content)
}

private fun Context.failureStatus(content: WidgetContent.Failed): String = when {
    content.unreachable -> getString(R.string.widget_away)
    content.removed -> getString(R.string.widget_removed)
    content.reason == Failure.Forbidden -> getString(R.string.widget_access_denied)
    content.refusal -> getString(R.string.widget_picture_refused)
    else -> content.reason.text.resolve(resources)
}
