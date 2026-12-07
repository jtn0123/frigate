package com.jtn.frigateviewer.alerts

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.jtn.frigateviewer.MainActivity
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.WidgetLaunch
import com.jtn.frigateviewer.data.ServerSettings

internal data class AlertTarget(val generation: Long, val camera: String, val review: String) {
    fun current(settings: ServerSettings): Boolean = settings.canResume && !settings.appLock && generation == settings.generation &&
        camera in settings.cameraAlerts

    companion object {
        fun from(context: Context, intent: Intent): AlertTarget? {
            if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0 || intent.action != ALERT_ACTION ||
                !WidgetLaunch.isFromWidget(context, intent)
            ) {
                return null
            }
            val camera = intent.getStringExtra("camera") ?: return null
            val review = intent.getStringExtra("review")
            return review?.let { AlertTarget(intent.getLongExtra("generation", -1), camera, it) }
        }
    }
}

private const val ALERT_ACTION = "com.jtn.frigateviewer.OPEN_CAMERA_ALERT"
private const val CHANNEL = "camera_alerts"
private const val EXPIRY_ACTION = "com.jtn.frigateviewer.ALERT_SIGN_IN"
internal fun expiryGeneration(context: Context, intent: Intent): Long? =
    if (intent.action == EXPIRY_ACTION && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0 &&
        WidgetLaunch.isFromWidget(context, intent)
    ) {
        intent.getLongExtra("generation", -1)
    } else {
        null
    }

private const val ALERT_ID = 28
private fun tag(generation: Long, camera: String) = "alert/$generation/$camera"

internal fun hasPostPermission(context: Context): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
    ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

internal class AlertNotifications(private val context: Context) {
    private val manager = context.getSystemService(NotificationManager::class.java)

    val permitted: Boolean get() {
        val granted = hasPostPermission(context)
        return granted && manager.areNotificationsEnabled() && manager.getNotificationChannel(CHANNEL)?.importance !=
            NotificationManager.IMPORTANCE_NONE
    }

    fun show(generation: Long, camera: String, label: String, batch: AlertBatch) {
        ensureChannel()
        val key = tag(generation, camera)
        val intent = Intent(context, MainActivity::class.java).setAction(ALERT_ACTION).setIdentifier(key)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra("camera", camera).putExtra("review", batch.next.latestId).putExtra("generation", generation)
            .putExtra(WidgetLaunch.EXTRA_TOKEN, WidgetLaunch.token(context))
        val latest = requireNotNull(batch.latest)
        val labels = latest.labels.filter { it.isNotBlank() }.joinToString { it.replace('_', ' ').replaceFirstChar(Char::uppercase) }
        val whenMs = (latest.startTime * MS_PER_SECOND).toLong() - batch.serverOffsetMs
        post(key, intent, label, summary(batch, labels), whenMs)
    }

    private fun summary(batch: AlertBatch, labels: String): String = when {
        labels.isEmpty() && batch.capped -> context.getString(R.string.alert_open_latest)
        labels.isEmpty() -> context.resources.getQuantityString(R.plurals.alert_summary, batch.count, batch.count)
        batch.capped -> context.getString(R.string.alert_latest_objects, labels)
        else -> context.resources.getQuantityString(R.plurals.alert_summary_objects, batch.count, batch.count, labels)
    }

    fun ensureChannel() {
        if (manager.getNotificationChannel(CHANNEL) != null) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, context.getString(R.string.alert_title), NotificationManager.IMPORTANCE_LOW).apply {
                description = context.getString(R.string.alert_channel_detail)
                setShowBadge(false)
                setSound(null, null)
            },
        )
    }

    fun expired(generation: Long) {
        if (!permitted) return
        ensureChannel()
        val key = "expired/$generation"
        val intent = Intent(context, MainActivity::class.java).setAction(EXPIRY_ACTION).setIdentifier(key)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra("generation", generation).putExtra(WidgetLaunch.EXTRA_TOKEN, WidgetLaunch.token(context))
        post(key, intent, context.getString(R.string.alert_login_expired))
    }

    private fun post(key: String, intent: Intent, title: String, body: String? = null, whenMs: Long? = null) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val tap = PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        manager.notify(
            key,
            ALERT_ID,
            Notification.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_notification_camera)
                .apply { if (whenMs != null) setWhen(whenMs).setShowWhen(true) }
                .setContentTitle(title).setContentText(body).setContentIntent(tap)
                .setVisibility(Notification.VISIBILITY_SECRET).setAutoCancel(true).setOnlyAlertOnce(true).build(),
        )
    }

    fun clearExcept(generation: Long, cameras: Set<String>, loginRequired: Boolean = false) {
        val keep = cameras.map { tag(generation, it) }.toMutableSet()
        if (loginRequired && cameras.isNotEmpty()) keep.add("expired/$generation")
        manager.activeNotifications.filter { it.id == ALERT_ID && it.notification.channelId == CHANNEL && it.tag !in keep }
            .forEach { manager.cancel(it.tag, ALERT_ID) }
    }
}
