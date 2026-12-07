package com.jtn.frigateviewer.widget

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.res.Configuration
import android.graphics.Bitmap
import android.widget.ImageView
import android.widget.RemoteViews
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.jtn.frigateviewer.FrigateApp
import com.jtn.frigateviewer.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowAppWidgetManager
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(shadows = [CaptionWidgetManager::class])
class WidgetConfigurationTest {
    private val app = ApplicationProvider.getApplicationContext<FrigateApp>()
    private val manager = AppWidgetManager.getInstance(app)
    private val launcher = Shadow.extract<CaptionWidgetManager>(manager)
    private val ids = listOf(7, 9)

    private fun bind(id: Int, content: WidgetContent = WidgetContent.Requested) {
        launcher.addBoundWidget(id, AppWidgetProviderInfo().apply { provider = ComponentName(app, CameraWidget::class.java) })
        manager.updateAppWidget(id, views(app, id, WidgetChoice("camera$id", "Camera $id"), content))
    }

    @Test
    fun startupRefitsEachPlacedWidgetOnce() {
        ids.forEach { bind(it) }
        app.onCreate()
        assertEquals(ids, launcher.published.sorted())
    }

    @Test
    fun aRejectedCaptionUpdateLeavesThePictureAndStatusAlone() {
        val id = ids.first()
        val picture = WidgetPicture(Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888), System.currentTimeMillis(), false)
        bind(id, WidgetContent.Ready(picture))
        bind(ids.last())
        fun frame() = launcher.getViewFor(id).findViewById<ImageView>(R.id.widget_frame).drawable
        fun status() = launcher.getViewFor(id).findViewById<TextView>(R.id.widget_status).text.toString()
        val image = frame()
        val caption = status()
        assertNotNull(image)
        launcher.rejectId = id

        refreshWidgetCaptions(app)

        assertSame(image, frame())
        assertEquals(caption, status())
        assertEquals(listOf(ids.last()), launcher.published)
        assertEquals("Widget $id could not be shown: IllegalStateException", ShadowLog.getLogsForTag("FrigateWidget").last().msg)
    }

    @Test
    fun aFontScaleOrDensityChangeRefitsEveryPlacedWidget() {
        ids.forEach { bind(it) }
        fun lines(id: Int) = launcher.getViewFor(id).findViewById<TextView>(R.id.widget_status).maxLines
        val descriptions = ids.map { launcher.getViewFor(it).contentDescription }
        assertEquals(listOf(2, 2), ids.map(::lines))
        RuntimeEnvironment.setFontScale(1.3f)
        app.onConfigurationChanged(app.resources.configuration)
        assertEquals(listOf(1, 1), ids.map(::lines))
        assertEquals(descriptions, ids.map { launcher.getViewFor(it).contentDescription })
        assertEquals(ids, launcher.published.sorted())

        launcher.published.clear()
        val density = Configuration(app.resources.configuration).apply { densityDpi += 40 }
        app.onConfigurationChanged(density)
        assertEquals(ids, launcher.published.sorted())
        launcher.published.clear()
        val rotated = Configuration(density).apply { orientation = Configuration.ORIENTATION_LANDSCAPE }
        app.onConfigurationChanged(rotated)
        assertEquals(ids, launcher.published.sorted())
        launcher.published.clear()
        app.onConfigurationChanged(Configuration(rotated).apply { screenWidthDp += 100 })
        assertEquals(ids, launcher.published.sorted())
        assertEquals(descriptions, ids.map { launcher.getViewFor(it).contentDescription })
    }
}

/** Robolectric's default manager only implements full updates. Apply the partial payload as a launcher would. */
@Implements(AppWidgetManager::class)
class CaptionWidgetManager : ShadowAppWidgetManager() {
    val published = mutableListOf<Int>()
    var rejectId: Int? = null

    @Implementation
    fun partiallyUpdateAppWidget(id: Int, payload: RemoteViews) {
        check(id != rejectId)
        val view = getViewFor(id)
        payload.reapply(view.context, view)
        published.add(id)
    }
}
