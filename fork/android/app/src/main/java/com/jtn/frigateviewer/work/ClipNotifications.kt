package com.jtn.frigateviewer.work

import android.Manifest
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.text.format.DateFormat
import androidx.annotation.StringRes
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.work.ForegroundInfo
import com.jtn.frigateviewer.MainActivity
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.ClipRequest
import com.jtn.frigateviewer.data.ExportInfo
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.ui.clipFailureText
import com.jtn.frigateviewer.ui.clipMessage
import com.jtn.frigateviewer.ui.displayTitle
import java.time.Clock

/**
 * The notifications of a clip saving in the background: one while it saves,
 * and one when it is saved, which opens it, or could not be. Without the
 * permission to post them (Android 13 and later), only the progress shown by
 * the foreground service remains, and the app's screens still say how it went.
 */
internal class ClipNotifications(private val context: Context, private val clock: Clock = Clock.systemDefaultZone()) {
    private val manager = NotificationManagerCompat.from(context)

    /** The ongoing notification of [request] being prepared or [downloading], as a data sync foreground service's. */
    fun progress(request: ClipRequest, downloading: Boolean): ForegroundInfo {
        val notification = builder(request, R.string.clip_public_saving)
            .setContentText(context.getString(if (downloading) R.string.clip_saving else R.string.clip_preparing))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(0, 0, true)
            .setContentIntent(openApp())
            .build()
        return ForegroundInfo(progressId(request), notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }

    /** Says [request]'s clip was saved at [uri]; tapping it plays the clip. */
    fun saved(request: ClipRequest, uri: String) {
        val tap = PendingIntent.getActivity(
            context,
            progressId(request),
            playPhoneCopy(uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val saved = context.getString(R.string.clip_notification_saved)
        post(
            request,
            builder(request, R.string.clip_public_saved)
                .setContentText(saved)
                .setStyle(NotificationCompat.BigTextStyle().bigText(saved))
                .setContentIntent(tap)
                .build(),
        )
    }

    /** Says why [request]'s clip could not be saved; tapping it opens the app. */
    fun failed(request: ClipRequest, failure: Failure) {
        val reason = failure.clipMessage.clipFailureText(context.resources)
        post(
            request,
            builder(request, R.string.clip_public_failed)
                .setContentText(reason)
                .setStyle(NotificationCompat.BigTextStyle().bigText(reason))
                .setContentIntent(openApp())
                .build(),
        )
    }

    private fun builder(request: ClipRequest, @StringRes publicTitle: Int): NotificationCompat.Builder {
        manager.createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL, NotificationManagerCompat.IMPORTANCE_LOW)
                .setName(context.getString(R.string.clip_channel_name))
                .setDescription(context.getString(R.string.clip_channel_description))
                .build(),
        )
        val publicVersion = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification_clip)
            .setContentTitle(context.getString(publicTitle))
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .build()
        val start = request.start.takeIf { it >= 0 }?.toDouble()
        val end = request.end.takeIf { request.existingExportId == null }?.toDouble()
        val clip = ExportInfo(request.existingExportId ?: request.itemId, request.name, request.camera, start)
        val title = clip.displayTitle(request.cameraLabel, end, notificationClock24 = DateFormat.is24HourFormat(context), clock = clock)
        return NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification_clip)
            .setContentTitle(title.resolve(context.resources))
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
            .setAutoCancel(true)
    }

    private fun openApp(): PendingIntent = PendingIntent.getActivity(
        context,
        0,
        Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** Posts [request]'s result, in place of an earlier one for the same item; nothing when notifications are not allowed. */
    private fun post(request: ClipRequest, notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        manager.notify(request.itemId, RESULT_ID, notification)
    }

    /** Each item's progress has its own, so two clips saving at once show both. */
    private fun progressId(request: ClipRequest): Int = PROGRESS_IDS + (request.itemId.hashCode() and ID_MASK)

    companion object {
        const val CHANNEL = "clips"
        const val RESULT_ID = 1
        private const val PROGRESS_IDS = 1_000
        private const val ID_MASK = 0xFFFF
    }
}

internal fun playPhoneCopy(uri: String): Intent = Intent(Intent.ACTION_VIEW)
    .setDataAndType(uri.toUri(), "video/mp4")
    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
