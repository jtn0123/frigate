package com.jtn.frigateviewer.widget

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.Bundle
import android.text.format.DateFormat
import android.util.SizeF
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.RemoteViews
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.jtn.frigateviewer.FrigateApp
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.ui.FIXED_TEST_NOW_MS
import java.util.Date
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
    @Config(sdk = [30, 35])
    fun hostRotatesAFullWidgetAndAMergedResizeWithoutCallingTheProvider() = checkRotation(repeatedSizes = false)

    @Test
    @Config(sdk = [35])
    fun hostRotatesAFullWidgetAndAMergedResizeWithRepeatedSizes() = checkRotation(repeatedSizes = true)

    private fun checkRotation(repeatedSizes: Boolean) {
        val id = ids.first()
        bind(id)
        fun size(landHeight: Float, portHeight: Float) = manager.updateAppWidgetOptions(
            id,
            Bundle().apply {
                putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 180)
                putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, 300)
                putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, landHeight.toInt())
                putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, portHeight.toInt())
                val portrait = SizeF(180f, portHeight)
                val landscape = SizeF(300f, landHeight)
                val sizes = if (repeatedSizes) arrayListOf(portrait, portrait, landscape, landscape) else arrayListOf(portrait, landscape)
                putParcelableArrayList(AppWidgetManager.OPTION_APPWIDGET_SIZES, sizes)
            },
        )
        size(96f, 110f)
        val frame = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        val full = views(app, id, WidgetChoice("yard", "Yard"), WidgetContent.Ready(WidgetPicture(frame, 0, false), 3), now = 0)
        val stamp = DateFormat.getTimeFormat(app).format(Date(0))
        fun checkFits(port: Int, land: Int) {
            for ((orientation, expected) in listOf("port" to port, "land" to land)) {
                RuntimeEnvironment.setQualifiers("+$orientation")
                val root = full.apply(app, FrameLayout(app))
                val captionIds = CaptionIds(orientation == "land")
                assertEquals(expected, root.findViewById<TextView>(captionIds.status).maxLines)
                assertEquals("Yard", root.findViewById<TextView>(captionIds.label).text.toString())
                val brief = root.findViewById<TextView>(captionIds.briefStatus)
                assertEquals(if (expected == 1) View.VISIBLE else View.GONE, brief.visibility)
                if (expected == 1) assertEquals(app.getString(R.string.widget_updated, stamp), brief.text)
                assertEquals("3", root.findViewById<TextView>(R.id.widget_badge).text.toString())
                assertNotNull(root.findViewById<ImageView>(R.id.widget_frame).drawable)
            }
        }
        checkFits(2, 1)
        size(110f, 180f)
        // AppWidgetService merges the partial payload into its stored full view before delivery.
        RemoteViews::class.java.getMethod("mergeRemoteViews", RemoteViews::class.java).invoke(full, resizedCaption(app, id))
        checkFits(3, 2)
    }

    @Test
    fun aRejectedCaptionUpdateLeavesThePictureAndStatusAlone() {
        val id = ids.first()
        val picture = WidgetPicture(Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888), FIXED_TEST_NOW_MS, false)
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
        assertEquals(emptyList<Int>(), launcher.published)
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
