package com.jtn.frigateviewer.widget

import android.content.Context
import android.text.format.DateFormat
import android.view.View
import android.widget.RemoteViews
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.AuthResource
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
    val caption = picture?.let { context.caption(it, now, content) } ?: Caption("")
    removeAllViews(R.id.widget_controls)
    addView(R.id.widget_controls, fittedCaptions(context, id, label, caption))
    val problem = when {
        picture == null -> context.emptyMessage(choice, content, brief = true)
        picture.offline -> caption.text
        else -> context.status(content, brief = true)
    }
    setTextViewText(R.id.widget_problem, problem)
    setViewVisibility(R.id.widget_problem, if (problem.isEmpty()) View.GONE else View.VISIBLE)
    setInt(R.id.widget_problem, "setMaxLines", if (label.isEmpty()) 2 else 1)
    setTextViewText(R.id.widget_message, message)
    setViewVisibility(R.id.widget_message, if (picture == null) View.VISIBLE else View.GONE)
    if (picture == null) setImageViewResource(R.id.widget_frame, 0) else setImageViewBitmap(R.id.widget_frame, picture.bitmap)
    val count = content.toReview.takeIf { picture != null } ?: 0
    val badge = showBadge(context, count)
    val description = listOf(label, if (picture == null) message else caption.spoken, badge).filter(String::isNotEmpty).joinToString(", ")
    setContentDescription(android.R.id.background, description)
    setOnClickPendingIntent(R.id.widget_badge, CameraWidget.reviewIntent(context))
    setOnClickPendingIntent(R.id.widget_refresh, CameraWidget.refreshIntent(context, id))
    setOnClickPendingIntent(android.R.id.background, bodyIntent(context, id, choice, content))
}

private fun fittedCaptions(context: Context, id: Int, label: String, caption: Caption): RemoteViews {
    val fits = WidgetFits(context, id)
    fun fitted(landscape: Boolean) = RemoteViews(context.packageName, R.layout.widget_caption).apply {
        val ids = fits.applyTo(this, landscape)
        setViewVisibility(ids.compactRefreshInset, if (label.isEmpty()) View.INVISIBLE else View.GONE)
        setTextViewText(ids.label, label)
        setViewVisibility(ids.label, if (label.isEmpty()) View.GONE else View.VISIBLE)
        setTextViewText(ids.status, caption.text)
        setTextViewText(ids.briefStatus, caption.brief)
    }
    return RemoteViews(fitted(true), fitted(false))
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

private fun Context.emptyMessage(choice: WidgetChoice?, content: WidgetContent, brief: Boolean = false): String = when {
    choice == null -> getString(R.string.widget_choose_camera)
    content is WidgetContent.CameraOffline || content is WidgetContent.Ready || content is WidgetContent.Cached ->
        getString(R.string.widget_no_picture)
    else -> status(content, brief)
}

private fun bodyIntent(context: Context, id: Int, choice: WidgetChoice?, content: WidgetContent) =
    if (choice == null || (content is WidgetContent.Failed && content.chooseAnother)) {
        CameraWidget.setupIntent(context, id)
    } else {
        CameraWidget.openIntent(context, id, choice.camera.takeUnless { content.redacted })
    }

private data class Caption(val text: String, val spoken: String = text, val brief: String = text)

private fun Context.caption(picture: WidgetPicture, now: Long, content: WidgetContent): Caption {
    // Frigate does not supply the capture time of an offline preview.
    if (picture.offline) {
        return Caption(
            listOfNotNull(status(content).takeIf(String::isNotEmpty), getString(R.string.widget_camera_offline))
                .distinct().joinToString(" · "),
        )
    }
    val fetched = Date(picture.fetchedAt)
    val zone = ZoneId.systemDefault()
    val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    val time = DateFormat.getTimeFormat(this).format(fetched)
    val day = fetched.toInstant().atZone(zone).toLocalDate()
    val stamp = if (day == today) time else getString(R.string.widget_date_time, dayLabel(day, today).resolve(resources), time)
    val stale = content is WidgetContent.Failed || content is WidgetContent.CameraOffline ||
        content == WidgetContent.Interrupted || content == WidgetContent.LoginRedirect
    return if (stale) {
        staleCaption(content, stamp, day == today)
    } else {
        val reason = status(content).takeIf(String::isNotEmpty)
        Caption(listOfNotNull(reason, getString(R.string.widget_updated, stamp)).joinToString(" · "))
    }
}

private fun Context.staleCaption(content: WidgetContent, stamp: String, today: Boolean): Caption {
    val reason = status(content, brief = true)
    val actionFirst = content == WidgetContent.LoginRedirect || content is WidgetContent.CameraOffline
    fun withReason(time: String) = if (actionFirst) "$reason · $time" else "$time · $reason"
    val brief = if (content is WidgetContent.Failed && content.reason == Failure.CertificateRejected) {
        getString(R.string.widget_certificate_at, stamp)
    } else {
        withReason(stamp)
    }
    val omitLabel = content is WidgetContent.Failed && (content.unreachable || content.reason == Failure.Refused(AuthResource.SNAPSHOT))
    val pictureTime = if (today && !omitLabel) getString(R.string.widget_picture_at, stamp) else stamp
    return Caption(
        text = withReason(pictureTime),
        spoken = "${getString(R.string.widget_last_picture, stamp)} · ${status(content)}",
        brief = brief,
    )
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

private fun Context.status(content: WidgetContent, brief: Boolean = false): String = when (content) {
    WidgetContent.SignedOut, WidgetContent.LoginRedirect -> getString(R.string.widget_sign_in)
    WidgetContent.AwaitingStorage -> getString(R.string.widget_awaiting_storage)
    WidgetContent.Locked -> getString(R.string.widget_picture_locked)
    is WidgetContent.CameraOffline -> getString(R.string.widget_camera_offline)
    WidgetContent.Interrupted -> getString(R.string.widget_interrupted)
    WidgetContent.Requested -> getString(R.string.widget_requested)
    WidgetContent.Refreshing -> getString(R.string.widget_refreshing)
    is WidgetContent.Ready, is WidgetContent.Cached -> ""
    is WidgetContent.Failed -> failureStatus(content, brief)
}

private fun Context.failureStatus(content: WidgetContent.Failed, brief: Boolean): String = when {
    content.unreachable -> getString(if (brief) R.string.widget_unreachable_short else R.string.widget_unreachable)
    content.removed -> getString(R.string.widget_removed)
    content.reason == Failure.Forbidden -> getString(R.string.widget_access_denied)
    content.refusal -> getString(R.string.widget_picture_refused)
    else -> content.reason.text.resolve(resources)
}
