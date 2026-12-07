package com.jtn.frigateviewer.widget

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.os.Bundle
import android.util.SizeF
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.AuthResource
import com.jtn.frigateviewer.data.Camera
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.buildHttpClient
import com.jtn.frigateviewer.ui.json
import java.io.ByteArrayOutputStream
import java.time.ZonedDateTime
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.roundToInt
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import mockwebserver3.junit4.MockWebServerRule
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WidgetTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val serverRule = MockWebServerRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val choice = WidgetChoice("front", "Front door")
    private val jpeg: ByteArray = ByteArrayOutputStream().also {
        Bitmap.createBitmap(16, 9, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.JPEG, 80, it)
    }.toByteArray()

    /** Added to on the server's threads, one per connection, while the count and the frame load side by side. */
    private val paths = CopyOnWriteArrayList<String>()

    private fun api(code: Int = 200): FrigateApi {
        serverRule.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                paths += request.url.encodedPath + "?" + request.url.encodedQuery
                return when {
                    code != 200 -> json("{}", code)
                    request.url.encodedPath == "/api/front/latest.jpg" ->
                        MockResponse.Builder().body(Buffer().write(jpeg)).build()
                    request.url.encodedPath == "/api/review" -> json(
                        """[${review("a", reviewed = false)}, ${review("b", reviewed = true)}, ${review("c", reviewed = false)}]""",
                    )
                    else -> json("{}")
                }
            }
        }
        return FrigateApi(buildHttpClient(null, null), serverRule.server.url("/").toString())
    }

    private fun review(id: String, reviewed: Boolean) =
        """{"id": "$id", "camera": "front", "start_time": 1, "severity": "alert", "has_been_reviewed": $reviewed, "thumb_path": "t.webp"}"""

    private fun ready(count: Int?) = WidgetContent.Ready(WidgetPicture(requireNotNull(decodeFrame(jpeg)), 0, false), count)

    @Test
    fun loadsTheFrameAndCountsAlertsLeftToReview() {
        val content = runBlocking { api().widgetContents(listOf(choice), ServerSettings()).single() } as WidgetContent.Ready
        assertEquals(16, content.picture.bitmap.width)
        assertEquals(2, content.toReview)
        assertTrue(paths.any { it.startsWith("/api/review?") && "severity=alert" in it })
    }

    @Test
    fun theAppLockKeepsThePictureOffTheHomeScreen() {
        val content = runBlocking { api().widgetContents(listOf(choice), ServerSettings(appLock = true)).single() }
        assertEquals(WidgetContent.Locked, content)
        assertTrue(paths.none { "latest.jpg" in it })
    }

    @Test
    fun noCountWhenReviewsAreNotTracked() {
        val content = runBlocking {
            api().widgetContents(listOf(choice), ServerSettings(trackReviews = false)).single()
        } as WidgetContent.Ready
        assertNull(content.toReview)
        assertTrue(paths.none { it.startsWith("/api/review") })
    }

    @Test
    fun aSnapshotRefusalAndAServerErrorAreTold() {
        val refusal = runBlocking { api(code = 401).widgetContents(listOf(choice), ServerSettings()).single() }
        assertEquals(WidgetContent.Failed(Failure.Refused(AuthResource.SNAPSHOT)), refusal)
        assertTrue(runBlocking { api(code = 500).widgetContents(listOf(choice), ServerSettings()).single() } is WidgetContent.Failed)
    }

    private fun shown(choice: WidgetChoice?, content: WidgetContent): View =
        views(context, 7, choice, content, now = 0).apply(context, FrameLayout(context))

    private fun View.text(id: Int) = findViewById<TextView>(id)

    @Test
    fun showsTheCameraAndItsBadge() {
        val view = shown(choice, ready(3))
        assertEquals(ImageView.ScaleType.CENTER_CROP, view.findViewById<ImageView>(R.id.widget_frame).scaleType)
        assertEquals(android.view.ViewGroup.LayoutParams.WRAP_CONTENT, view.text(R.id.widget_badge).layoutParams.height)
        assertTrue(view.text(R.id.widget_badge).minimumHeight > 0)
        assertEquals("Front door", view.text(R.id.widget_label).text)
        assertEquals("3", view.text(R.id.widget_badge).text)
        assertEquals(View.VISIBLE, view.text(R.id.widget_badge).visibility)
        assertEquals(View.GONE, view.text(R.id.widget_message).visibility)
        assertTrue(view.text(R.id.widget_status).text.startsWith("Updated"))
    }

    @Test
    fun compactNamesUseTheWidthBelowRefreshWithAndWithoutAPicture() {
        setWidgetSize(110, 80)
        val frame = ready(3)
        val states = listOf(
            Triple(frame, frame.picture, ""),
            Triple(WidgetContent.CameraOffline(), frame.picture, "Camera offline"),
            Triple(WidgetContent.CameraOffline(), null, "No picture"),
        )
        val longName = "Back garden north fence"
        for (name in listOf("Driveway", "Back garden", "Front garden", longName)) {
            for ((state, cached, status) in states) {
                val widget = views(context, 7, WidgetChoice("camera", name), state, cached)
                val root = widget.apply(context, FrameLayout(context)) as ViewGroup
                for (direction in listOf(View.LAYOUT_DIRECTION_LTR, View.LAYOUT_DIRECTION_RTL)) {
                    root.layoutDirection = direction
                    assertCompactLayout(root, name == longName, status)
                }
                assertTrue(root.contentDescription.contains(name))
                assertTrue(root.contentDescription.contains(status.ifEmpty { "Updated" }))
            }
        }
    }

    private fun assertCompactLayout(root: ViewGroup, ellipsized: Boolean, status: String) {
        root.layoutAt(110, 80)
        val label = root.text(R.id.widget_label)
        val name = root.bounds(label)
        val refresh = root.refreshAbove(name)
        val available = minOf(dp(48), name.top - dp(1))
        assertEquals(dp(48), refresh.width())
        assertEquals(available, refresh.height())
        assertEquals(1, label.lineCount)
        assertEquals(label.text.toString(), ellipsized, label.layout.getEllipsisCount(0) > 0)
        val problem = root.text(R.id.widget_problem)
        if (status.isEmpty()) {
            assertEquals(View.GONE, problem.visibility)
        } else {
            assertEquals(status, problem.text.toString())
            assertEquals(View.VISIBLE, problem.visibility)
            assertEquals(0, problem.layout.getEllipsisCount(0))
            val line = root.bounds(problem)
            assertTrue("Status $line must fit beneath $name", line.top >= name.bottom && line.bottom <= root.height)
        }
    }

    @Test
    @Config(qualifiers = "200dpi")
    fun cachedFailureKeepsTheFullRefreshTargetAndSpokenStatusAtEveryNonCompactSize() {
        assertFailureLayouts(
            listOf(
                Triple(151, 96, 1),
                Triple(180, 109, 1),
                Triple(180, 110, 2),
                Triple(180, 129, 2),
                Triple(180, 130, 3),
                Triple(220, 180, 3),
            ),
        )
    }

    @Test
    @Config(qualifiers = "420dpi")
    fun refreshIsAtLeast48DpAt420Dpi() = assertRefreshTarget()

    @Test
    @Config(qualifiers = "560dpi")
    fun refreshIsAtLeast48DpAt560Dpi() = assertRefreshTarget()

    private fun assertRefreshTarget() {
        setWidgetSize(151, 96)
        val root = shown(choice, ready(0)) as ViewGroup
        root.layoutAt(151, 96)
        val target = root.bounds(root.findViewById(R.id.widget_refresh))
        assertTrue("Refresh $target needs at least ${dp(48)} px on each side", target.width() >= dp(48) && target.height() >= dp(48))
    }

    @Test
    @Config(qualifiers = "200dpi")
    fun largeTextDropsWholeStatusLinesOnShortWidgets() {
        RuntimeEnvironment.setFontScale(1.3f)
        assertFailureLayouts(listOf(Triple(151, 96, 1), Triple(180, 110, 1)))
    }

    @Test
    fun shortWidgetsAtMaximumFontKeepTheWholeStatusAndFullSizeRefresh() {
        RuntimeEnvironment.setFontScale(2f)
        for (height in listOf(80, 96)) {
            setWidgetSize(151, height)
            val failure = WidgetContent.Failed(Failure.Offline)
            val root = views(context, 7, choice, failure, ready(0).picture).apply(context, FrameLayout(context)) as ViewGroup
            root.layoutAt(151, height)
            assertEquals(View.GONE, root.text(R.id.widget_status).visibility)
            assertEquals(View.VISIBLE, root.findViewById<View>(R.id.widget_compact_caption).visibility)
            val status = root.text(R.id.widget_problem)
            assertEquals("No connection", status.text)
            assertEquals(
                "At height $height: available ${status.width}px, text ${status.paint.measureText(status.text.toString())}px",
                0,
                status.layout.getEllipsisCount(0),
            )
            assertEquals(1, status.lineCount)
            assertTrue(root.contentDescription.endsWith(" · Can't reach Frigate"))
            assertTrue(
                "Compact line needs ${status.layout.getLineBottom(0)} px in ${root.bounds(status)}",
                status.layout.getLineBottom(0) <= status.height - status.totalPaddingBottom,
            )
            val name = root.bounds(root.text(R.id.widget_label))
            assertTrue(root.bounds(status).top >= name.bottom)
            val target = root.bounds(root.findViewById(R.id.widget_refresh))
            assertEquals(dp(48), target.height())
            assertEquals(dp(48), target.width())
            assertTrue("Refresh $target must clear the status ${root.bounds(status)}", !Rect.intersects(root.bounds(status), target))
            name.right -= root.text(R.id.widget_label).paddingRight
            assertTrue("Refresh $target must clear the camera name $name", !Rect.intersects(name, target))
            root.assertRefreshDisc()
        }
    }

    @Test
    fun compactTwoLineMessageLeavesRoomForRefreshOnEitherSide() {
        RuntimeEnvironment.setFontScale(2f)
        setWidgetSize(151, 80)
        for (language in listOf("en", "ar")) {
            RuntimeEnvironment.setQualifiers("+$language")
            val root = shown(choice, WidgetContent.Locked) as ViewGroup
            root.layoutAt(151, 80)
            val status = root.text(R.id.widget_problem)
            val target = root.bounds(root.findViewById(R.id.widget_refresh))
            assertEquals(2, status.lineCount)
            assertTrue("Refresh $target must clear ${root.bounds(status)}", !Rect.intersects(root.bounds(status), target))
        }
    }

    @Test
    @Config(qualifiers = "port-525dpi")
    fun portraitAtMaximumFontScaleUsesTheTallModernSize() {
        RuntimeEnvironment.setFontScale(2f)
        val manager = AppWidgetManager.getInstance(context)
        for ((width, height, lines) in listOf(Triple(203, 222, 3), Triple(177, 177, 2))) {
            setWidgetSize(width, 96)
            manager.updateAppWidgetOptions(
                7,
                Bundle().apply {
                    putParcelableArrayList(
                        AppWidgetManager.OPTION_APPWIDGET_SIZES,
                        arrayListOf(SizeF(260f, 96f), SizeF(width.toFloat(), height.toFloat())),
                    )
                },
            )
            val failure = WidgetContent.Failed(Failure.Offline)
            val at = ZonedDateTime.now().withHour(12).withMinute(30).toInstant().toEpochMilli()
            val picture = ready(0).picture.copy(fetchedAt = at)
            val root = views(
                context,
                7,
                choice,
                failure,
                picture,
                now = picture.fetchedAt,
            ).apply(context, FrameLayout(context)) as ViewGroup
            root.layoutAt(width, height)
            val status = root.text(R.id.widget_status)
            assertEquals(lines, status.maxLines)
            assertTrue(status.text.endsWith(" · No connection"))
            assertTrue(status.lineCount >= 2 && status.layout.getLineBottom(status.lineCount - 1) <= status.height)
            assertEquals(0, status.layout.getEllipsisCount(status.lineCount - 1))
            root.refreshAbove(root.bounds(root.text(R.id.widget_label)))
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "port-525dpi")
    fun pixelLauncherPortraitKeepsTheWholeUpdateTimeAt525Dpi() = assertPixelUpdateTime()

    @Test
    @Config(sdk = [35], qualifiers = "port-450dpi")
    fun pixelLauncherPortraitKeepsTheWholeUpdateTimeAt450Dpi() = assertPixelUpdateTime()

    private fun assertPixelUpdateTime() {
        RuntimeEnvironment.setFontScale(2f)
        val portrait = SizeF(177f, 177f)
        val landscape = SizeF(317f, 106f)
        setWidgetSize(177, 106)
        val pixelSizes = arrayListOf(portrait, portrait, landscape, landscape)
        val fractionalSizes = arrayListOf(portrait, SizeF(177.14f, 177.2f), SizeF(317.2f, 106.1f), landscape)
        // Both portrait placements fit the cover display. Only the smaller one allows two lines.
        val foldSizes = listOf(portrait, SizeF(260f, 220f), SizeF(520f, 70f), SizeF(380f, 350f))
        val repeatedFoldSizes = ArrayList(foldSizes + foldSizes)
        for (sizes in listOf(pixelSizes, fractionalSizes, arrayListOf(portrait), arrayListOf(landscape, portrait), repeatedFoldSizes)) {
            AppWidgetManager.getInstance(context).updateAppWidgetOptions(
                7,
                Bundle().apply { putParcelableArrayList(AppWidgetManager.OPTION_APPWIDGET_SIZES, sizes) },
            )
            val root = shown(choice, ready(0)) as ViewGroup
            root.layoutAt(177, 177)
            val status = root.text(R.id.widget_status)
            assertEquals(sizes.toString(), 2, status.maxLines)
            assertEquals(View.VISIBLE, status.visibility)
            assertEquals("${choice.label}, ${status.text}", root.contentDescription.toString())
            val stamp = android.text.format.DateFormat.getTimeFormat(context).format(java.util.Date(0))
            assertEquals("Updated $stamp", status.text)
            assertEquals(0, status.layout.getEllipsisCount(status.lineCount - 1))
            assertTrue(status.layout.getLineBottom(status.lineCount - 1) <= status.height)
        }
    }

    @Test
    @Config(sdk = [30], qualifiers = "port")
    fun portraitUsesTheMaximumHeightFromALegacyLauncher() {
        RuntimeEnvironment.setFontScale(2f)
        setWidgetSize(203, 96)
        AppWidgetManager.getInstance(context).updateAppWidgetOptions(
            7,
            Bundle().apply { putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 222) },
        )
        assertEquals(3, shown(choice, ready(0)).text(R.id.widget_status).maxLines)
    }

    @Test
    @Config(qualifiers = "land")
    fun landscapeUsesTheShorterModernSizeWithItsMatchingWidth() {
        setWidgetSize(120, 110)
        AppWidgetManager.getInstance(context).updateAppWidgetOptions(
            7,
            Bundle().apply {
                putParcelableArrayList(AppWidgetManager.OPTION_APPWIDGET_SIZES, arrayListOf(SizeF(120f, 200f), SizeF(260f, 110f)))
            },
        )
        val status = shown(choice, ready(0)).text(R.id.widget_land_status)
        assertEquals(View.VISIBLE, status.visibility)
        assertEquals(2, status.maxLines)
    }

    @Test
    @Config(qualifiers = "w320dp-h700dp-port")
    fun foldedCoverFitsTheShortPlacementAndIgnoresTheLargerInnerDisplay() {
        setWidgetSize(180, 96)
        AppWidgetManager.getInstance(context).updateAppWidgetOptions(
            7,
            Bundle().apply {
                putParcelableArrayList(
                    AppWidgetManager.OPTION_APPWIDGET_SIZES,
                    arrayListOf(SizeF(180f, 110f), SizeF(260f, 220f), SizeF(520f, 70f), SizeF(380f, 350f)),
                )
            },
        )
        val status = shown(choice, ready(0)).text(R.id.widget_status)
        assertEquals(View.VISIBLE, status.visibility)
        assertEquals(2, status.maxLines)
    }

    @Test
    fun noSizeOptionsUseTheDefaultWidgetHeight() {
        assertEquals(2, shown(choice, ready(0)).text(R.id.widget_status).maxLines)
    }

    @Test
    fun largeReadyWidgetDimsOnlyTheCaptionAndItsFade() {
        setWidgetSize(220, 180)
        val root = shown(choice, ready(0)) as ViewGroup
        root.layoutAt(220, 180)
        val label = root.bounds(root.text(R.id.widget_label))
        val scrim = root.bounds(root.findViewById<View>(R.id.widget_scrim))
        assertEquals(label.top - dp(24), scrim.top)
        assertEquals(root.height, scrim.bottom)
        assertTrue(scrim.top > root.height / 2)
    }

    @Test
    fun oneLineKeepsTheWholePictureTimeAndCertificateError() {
        setWidgetSize(151, 96)
        val frame = ready(0).picture
        val failure = WidgetContent.Failed(Failure.CertificateRejected)
        val root = views(context, 7, choice, failure, frame, now = frame.fetchedAt).apply(context, FrameLayout(context)) as ViewGroup
        root.layoutAt(151, 96)
        val status = root.text(R.id.widget_brief_status)
        val stamp = android.text.format.DateFormat.getTimeFormat(context).format(java.util.Date(frame.fetchedAt))
        assertEquals(context.getString(R.string.widget_certificate_at, stamp), status.text)
        assertEquals(View.VISIBLE, status.visibility)
        assertEquals(0, status.layout.getEllipsisCount(0))
        assertTrue(root.contentDescription.contains(context.getString(R.string.failure_certificate_rejected)))
    }

    @Test
    fun compactPictureFadesContinuouslyAboveTheName() {
        setWidgetSize(135, 180)
        val white = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        val root = shown(choice, WidgetContent.Ready(WidgetPicture(white, 0, false))) as ViewGroup
        root.layoutAt(135, 180)
        val rendered = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(rendered))
        val top = root.bounds(root.findViewById(R.id.widget_scrim)).top
        val samples = listOf(4, 12, 20).map { Color.red(rendered.getPixel(root.width / 2, top + dp(it))) }
        assertTrue("The 24dp fade should darken throughout: $samples", samples.zipWithNext().all { (above, below) -> above > below })
    }

    private fun assertFailureLayouts(sizes: List<Triple<Int, Int, Int>>) {
        val picture = ready(0).picture
        // Exercise truncation with a message that still fills the largest layout.
        val failure = WidgetContent.Failed(Failure.BadResponse)
        val reason = context.getString(R.string.failure_bad_response)
        for ((width, height, lines) in sizes) {
            setWidgetSize(width, height)
            val widget = views(context, 7, choice, failure, picture, now = picture.fetchedAt)
            val root = widget.apply(context, FrameLayout(context)) as ViewGroup
            for (direction in listOf(View.LAYOUT_DIRECTION_LTR, View.LAYOUT_DIRECTION_RTL)) {
                root.layoutDirection = direction
                root.layoutAt(width, height)
                val label = root.bounds(root.text(R.id.widget_label))
                val refresh = root.refreshAbove(label)
                assertEquals(dp(48), refresh.width())
                assertEquals(dp(48), refresh.height())
                val status = root.text(if (lines == 1) R.id.widget_brief_status else R.id.widget_status)
                assertEquals(View.VISIBLE, status.visibility)
                assertEquals(lines, status.lineCount)
                if (lines < 3) assertTrue("Expected truncation at ${width}x$height", status.layout.getEllipsisCount(lines - 1) > 0)
                val bounds = root.bounds(status)
                assertTrue(bounds.top >= label.bottom && bounds.bottom <= root.height)
                val textHeight = status.layout.getLineBottom(lines - 1)
                assertTrue(
                    "All $lines lines need $textHeight px in ${status.height} px at ${width}x$height",
                    textHeight <= status.height - status.totalPaddingBottom,
                )
                if (context.resources.configuration.fontScale == 1f) assertTrue(root.height - bounds.bottom >= dp(6))
                assertTrue(status.text.endsWith(reason))
                val stamp = android.text.format.DateFormat.getTimeFormat(context).format(java.util.Date(picture.fetchedAt))
                assertEquals("${choice.label}, Last picture $stamp · $reason", root.contentDescription)
            }
        }
    }

    private fun setWidgetSize(width: Int, height: Int) {
        val manager = AppWidgetManager.getInstance(context)
        shadowOf(manager).addBoundWidget(7, AppWidgetProviderInfo())
        manager.updateAppWidgetOptions(
            7,
            android.os.Bundle().apply {
                putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, width)
                putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, height)
            },
        )
    }

    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).roundToInt()

    private fun ViewGroup.layoutAt(width: Int, height: Int) {
        measure(
            View.MeasureSpec.makeMeasureSpec(dp(width), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(dp(height), View.MeasureSpec.EXACTLY),
        )
        layout(0, 0, dp(width), dp(height))
    }

    private fun ViewGroup.bounds(view: View) = Rect(0, 0, view.width, view.height).also { offsetDescendantRectToMyCoords(view, it) }

    private fun ViewGroup.refreshAbove(name: Rect): Rect {
        val button = findViewById<ImageView>(R.id.widget_refresh)
        val target = bounds(button)
        assertTrue("Refresh $target must fit above the name $name", target.bottom < name.top)
        assertRefreshDisc()
        return target
    }

    private fun ViewGroup.assertRefreshDisc() {
        val button = findViewById<ImageView>(R.id.widget_refresh)
        val disc = RectF(button.drawable.bounds)
        button.imageMatrix.mapRect(disc)
        val size = dp(36).toFloat()
        assertEquals(size, disc.width(), 0.01f)
        assertEquals(size, disc.height(), 0.01f)
        assertTrue(
            "Refresh icon $disc must fit in ${bounds(button)}",
            RectF(0f, 0f, button.width.toFloat(), button.height.toFloat()).contains(disc),
        )
    }

    @Test
    fun tappingTheBadgeOpensReviewAndTappingThePictureOpensItsCamera() {
        val app = org.robolectric.Shadows.shadowOf(ApplicationProvider.getApplicationContext<android.app.Application>())
        val view = shown(choice, ready(3))
        assertTrue(view.findViewById<View>(R.id.widget_badge).performClick())
        assertEquals(com.jtn.frigateviewer.WIDGET_REVIEW_ALERTS, app.nextStartedActivity.action)
        assertTrue(view.findViewById<View>(android.R.id.background).performClick())
        assertEquals(choice.camera, app.nextStartedActivity.getStringExtra(CameraWidget.EXTRA_CAMERA))
    }

    @Test
    fun capsTheBadgeAndHidesItAtZero() {
        val badge = shown(choice, ready(150)).text(R.id.widget_badge)
        assertEquals("99+", badge.text)
        assertEquals("More than 99 alerts to review across all cameras", badge.contentDescription)
        assertEquals(View.GONE, shown(choice, ready(0)).text(R.id.widget_badge).visibility)
    }

    @Test
    fun explainsAMissingPicture() {
        val locked = shown(choice, WidgetContent.Locked)
        assertEquals("Picture hidden while Require unlock is on", locked.text(R.id.widget_message).text)
        assertEquals("Choose a camera", shown(null, WidgetContent.Refreshing).text(R.id.widget_message).text)
        assertEquals("Sign in to Frigate", shown(choice, WidgetContent.SignedOut).text(R.id.widget_message).text)
        val offline = shown(choice, WidgetContent.Failed(Failure.ServerNotFound))
        assertEquals(context.getString(R.string.widget_unreachable), offline.text(R.id.widget_message).text)
    }

    @Test
    fun anUnreachableServerUsesTheSameMessageForEachConnectionFailure() {
        for (reason in listOf(Failure.Offline, Failure.Timeout, Failure.ServerNotFound)) {
            val failed = shown(choice, WidgetContent.Failed(reason))
            assertEquals("Can't reach Frigate", failed.text(R.id.widget_message).text)
        }
        for (reason in listOf(Failure.Forbidden, Failure.CertificateChanged, Failure.BadResponse)) {
            assertNotEquals("Can't reach Frigate", shown(choice, WidgetContent.Failed(reason)).text(R.id.widget_message).text)
        }
    }

    @Test
    fun remembersEachWidgetsCameraUntilItIsRemoved() {
        val choices = WidgetChoices(context)
        choices[1] = choice
        choices[2] = WidgetChoice("yard", "Yard")
        assertEquals(choice, WidgetChoices(context)[1])
        choices.forget(intArrayOf(1))
        assertNull(choices[1])
        assertEquals("Yard", choices[2]?.label)
    }

    @Test
    fun fullUpdatesRedactAnExistingLauncherViewWhenReapplied() {
        val view = shown(choice, ready(3))
        val image = view.findViewById<ImageView>(R.id.widget_frame)
        assertNotNull(image.drawable)
        for (state in listOf(WidgetContent.SignedOut, WidgetContent.Locked)) {
            views(context, 7, choice, state).reapply(context, view)
            assertEquals(view.text(R.id.widget_message).text, view.contentDescription)
            assertNull(image.drawable)
            assertEquals(View.GONE, view.text(R.id.widget_badge).visibility)
            assertEquals("", view.text(R.id.widget_label).text)
            assertEquals(View.VISIBLE, view.text(R.id.widget_message).visibility)
        }
    }

    @Test
    fun setupListsTheCamerasToPickFrom() {
        var picked: Camera? = null
        val yard = Camera("yard", "Yard", 0, true, emptyMap(), 0, 0)
        compose.setContent {
            WidgetSetupScreen(Remote.Ready(listOf(yard)), onRetry = {}, onClose = {}, selectedCamera = "yard") {
                picked =
                    it
            }
        }
        val title = compose.onNodeWithText("Widget camera", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val name = compose.onNodeWithText("Yard", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertEquals(title.left, name.left, 1f)
        compose.onNodeWithText("Yard").assertIsSelected().performClick()
        assertEquals(yard, picked)
    }

    @Test
    fun setupAsksToSignInFirst() {
        compose.setContent { WidgetSetupScreen(null, onRetry = {}, onClose = {}, onPick = {}) }
        compose.onNodeWithText("Not signed in").assertExists()
    }
}
