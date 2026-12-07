package com.jtn.frigateviewer.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import com.jtn.frigateviewer.MainActivity
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.WIDGET_REVIEW_ALERTS
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.work.WidgetWorker
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * A home screen widget with one camera's latest picture and the alerts left to
 * review. It updates every half hour, when its refresh button is tapped and
 * when the app returns to the background. Tapping
 * the picture opens the camera.
 */
class CameraWidget : AppWidgetProvider() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == AppWidgetManager.ACTION_APPWIDGET_UPDATE && intent.getBooleanExtra(EXPLICIT_REFRESH, false)) {
            val ids = intent.getIntArrayExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS) ?: return
            update(context, AppWidgetManager.getInstance(context), ids, WidgetUpdateReason.Requested)
        } else {
            super.onReceive(context, intent)
        }
    }

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        update(context, manager, ids, WidgetUpdateReason.Host)
    }

    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, newOptions: Bundle) {
        update(context, manager, intArrayOf(id), WidgetUpdateReason.Resize)
    }

    private fun update(context: Context, manager: AppWidgetManager, ids: IntArray, reason: WidgetUpdateReason) {
        val pending = goAsync()
        scope.launch {
            try {
                prepare(context.applicationContext, ids, reason)
            } catch (error: IllegalArgumentException) {
                Log.w(LOG_TAG, "Invalid widget settings: ${error.javaClass.simpleName}")
                ids.forEach { showError(context, manager, it) }
            } finally {
                pending.finish()
            }
        }
    }

    override fun onDeleted(context: Context, ids: IntArray) {
        WidgetChoices(context).forget(ids)
    }

    companion object {
        /** Extra naming the camera to open, for [MainActivity]. */
        const val EXTRA_CAMERA = "com.jtn.frigateviewer.camera"

        private const val EXPLICIT_REFRESH = "com.jtn.frigateviewer.widget.EXPLICIT_REFRESH"
        private const val LOG_TAG = "FrigateWidget"

        /** Logged, not thrown: an update that fails unexpectedly must not take the app's process down with it. */
        private val crashes = CoroutineExceptionHandler { _, e -> Log.w(LOG_TAG, "Widget update failed: ${e.javaClass.simpleName}") }

        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + crashes)

        /**
         * How long a widget's picture and count count as fresh, so leaving the
         * app again soon after, or several times in a row, does not reload them.
         */
        internal const val FRESH_MS = 2 * 60_000L

        /**
         * Asks every placed widget, or just [ids], to update; [ifStale], only
         * those that did not update in the [FRESH_MS] before [now].
         */
        fun requestUpdate(context: Context, ids: IntArray? = null, ifStale: Boolean = false, now: Long = System.currentTimeMillis()) {
            val choices = WidgetChoices(context)
            val all = (ids ?: AppWidgetManager.getInstance(context).getAppWidgetIds(ComponentName(context, CameraWidget::class.java)))
                .filterNot { ifStale && choices.updatedWithin(it, FRESH_MS, now) }
            if (all.isNotEmpty()) context.sendBroadcast(updateIntent(context, all.toIntArray()))
        }

        private fun updateIntent(context: Context, ids: IntArray) =
            Intent(context, CameraWidget::class.java)
                .setAction(AppWidgetManager.ACTION_APPWIDGET_UPDATE)
                .putExtra(EXPLICIT_REFRESH, true)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, ids)

        /**
         * Runs [show] for widget [id]; if it fails, as with a picture too large
         * for the launcher, the widget says so instead, and the rest still update.
         */
        internal fun guarded(context: Context, manager: AppWidgetManager, id: Int, show: () -> Unit) {
            runCatching(show).onFailure { e ->
                Log.w(LOG_TAG, "Widget $id could not be shown: ${e.javaClass.simpleName}")
                showError(context, manager, id)
            }
        }

        private fun showError(context: Context, manager: AppWidgetManager, id: Int) {
            runCatching {
                val error = views(context, id, null, WidgetContent.Failed(Failure.BadResponse))
                error.setTextViewText(R.id.widget_message, context.getString(R.string.widget_failed))
                error.setContentDescription(android.R.id.background, context.getString(R.string.widget_failed))
                manager.updateAppWidget(id, error)
            }.onFailure { Log.w(LOG_TAG, "Widget $id could not show its error") }
        }

        internal suspend fun prepare(context: Context, ids: IntArray, reason: WidgetUpdateReason = WidgetUpdateReason.Host) {
            val targets = WidgetUpdates(context).local(ids, reason)
            if (targets.isNotEmpty()) WidgetWorker.enqueue(context, targets)
        }

        internal fun ids(context: Context): IntArray =
            AppWidgetManager.getInstance(context).getAppWidgetIds(ComponentName(context, CameraWidget::class.java))

        internal fun refreshIntent(context: Context, id: Int): PendingIntent = PendingIntent.getBroadcast(
            context,
            id,
            updateIntent(context, intArrayOf(id)),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        internal fun openIntent(context: Context, id: Int, camera: String?): PendingIntent = PendingIntent.getActivity(
            context,
            id,
            Intent(context, MainActivity::class.java)
                .putExtra(EXTRA_CAMERA, camera)
                .putExtra(com.jtn.frigateviewer.WidgetLaunch.EXTRA_TOKEN, com.jtn.frigateviewer.WidgetLaunch.token(context))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        internal fun reviewIntent(context: Context): PendingIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).setAction(WIDGET_REVIEW_ALERTS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )

        internal fun setupIntent(context: Context, id: Int): PendingIntent = PendingIntent.getActivity(
            context,
            id,
            Intent(context, WidgetSetupActivity::class.java).putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
