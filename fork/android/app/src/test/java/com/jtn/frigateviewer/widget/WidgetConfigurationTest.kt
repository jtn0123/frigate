package com.jtn.frigateviewer.widget

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.res.Configuration
import android.widget.RemoteViews
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.jtn.frigateviewer.FrigateApp
import com.jtn.frigateviewer.R
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowAppWidgetManager

@RunWith(RobolectricTestRunner::class)
@Config(shadows = [CaptionWidgetManager::class])
class WidgetConfigurationTest {
    @Test
    fun aFontScaleOrDensityChangeRefitsEveryPlacedWidget() {
        val app = ApplicationProvider.getApplicationContext<FrigateApp>()
        val manager = AppWidgetManager.getInstance(app)
        val launcher = Shadow.extract<CaptionWidgetManager>(manager)
        val ids = listOf(7, 9)
        for (id in ids) {
            shadowOf(manager).addBoundWidget(id, AppWidgetProviderInfo().apply { provider = ComponentName(app, CameraWidget::class.java) })
            manager.updateAppWidget(id, views(app, id, WidgetChoice("camera$id", "Camera $id"), WidgetContent.Requested))
        }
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
        app.onConfigurationChanged(Configuration(density).apply { orientation = Configuration.ORIENTATION_LANDSCAPE })
        assertEquals(emptyList<Int>(), launcher.published)
    }
}

/** Robolectric's default manager only implements full updates. Apply the partial payload as a launcher would. */
@Implements(AppWidgetManager::class)
class CaptionWidgetManager : ShadowAppWidgetManager() {
    val published = mutableListOf<Int>()

    @Implementation
    fun partiallyUpdateAppWidget(id: Int, payload: RemoteViews) {
        val view = getViewFor(id)
        payload.reapply(view.context, view)
        published.add(id)
    }
}
