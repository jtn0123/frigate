package com.jtn.frigateviewer.ui

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.Context
import android.content.res.Configuration
import android.graphics.BitmapFactory
import android.os.Bundle
import android.widget.FrameLayout
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.test.core.app.ApplicationProvider
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.widget.WidgetChoice
import com.jtn.frigateviewer.widget.WidgetContent
import com.jtn.frigateviewer.widget.WidgetPicture
import com.jtn.frigateviewer.widget.views
import org.robolectric.Shadows.shadowOf

@Composable
internal fun WidgetScreenshotSamples(failed: Boolean, at: Long) {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val driveway = ScreenshotTest.driveway
    val frame = BitmapFactory.decodeByteArray(driveway, 0, driveway.size)
    val ready = WidgetContent.Ready(WidgetPicture(frame, at, false), 3)
    val choice = WidgetChoice("driveway", "Driveway")
    data class Sample(
        val width: Int,
        val height: Int,
        val content: WidgetContent = ready,
        val camera: WidgetChoice = choice,
        val cached: WidgetPicture? = ready.picture,
        val fontScale: Float = 1f,
    )
    val failure = WidgetContent.Failed(Failure.CertificateRejected)
    val samples = if (failed) {
        listOf(
            Sample(180, 110, failure),
            Sample(151, 96, failure),
            Sample(220, 180, failure),
            Sample(203, 222, WidgetContent.Failed(Failure.Offline), fontScale = 2f),
            Sample(151, 80, WidgetContent.Failed(Failure.Offline), fontScale = 2f),
        )
    } else {
        listOf(
            Sample(180, 110),
            Sample(220, 180),
            Sample(110, 80),
            Sample(300, 90),
            Sample(135, 180),
            Sample(110, 80, WidgetContent.CameraOffline(), camera = WidgetChoice("back_garden", "Back garden")),
            Sample(110, 80, WidgetContent.SignedOut),
            Sample(110, 80, WidgetContent.CameraOffline(), WidgetChoice("back_garden", "Back garden north fence")),
            Sample(110, 80, WidgetContent.CameraOffline(), cached = null),
        )
    }
    Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        samples.forEachIndexed { id, sample ->
            AndroidView(
                modifier = Modifier.size(sample.width.dp, sample.height.dp),
                factory = {
                    val sized = if (sample.fontScale == 1f) {
                        context
                    } else {
                        val config = Configuration(context.resources.configuration).apply { fontScale = sample.fontScale }
                        context.createConfigurationContext(config)
                    }
                    val manager = AppWidgetManager.getInstance(sized)
                    shadowOf(manager).addBoundWidget(id + 1, AppWidgetProviderInfo())
                    manager.updateAppWidgetOptions(
                        id + 1,
                        Bundle().apply {
                            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, sample.width)
                            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, sample.height)
                        },
                    )
                    views(sized, id + 1, sample.camera, sample.content, cached = sample.cached, now = at)
                        .apply(sized, FrameLayout(sized))
                },
            )
        }
    }
}
