package com.jtn.frigateviewer.widget

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.installTestContainer
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import mockwebserver3.junit4.MockWebServerRule
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WidgetCacheTest {
    @get:Rule val server = MockWebServerRule()

    @get:Rule val folder = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val scope = CoroutineScope(Dispatchers.IO + Job())
    private val pictures = WidgetPictures(context)
    private val settings get() = ServerSettings(baseUrl = server.server.url("/").toString(), trackReviews = false)
    private val manager = AppWidgetManager.getInstance(context)
    private val updates = WidgetUpdates(context)
    private val ids = intArrayOf(7, 9)
    private val store by lazy { installTestContainer(folder.root, scope).settingsStore }

    @Before
    fun prepare() {
        runBlocking { store.save(settings) }
        ids.forEach {
            shadowOf(manager).addBoundWidget(
                it,
                AppWidgetProviderInfo().apply {
                    provider = ComponentName(context, CameraWidget::class.java)
                },
            )
            WidgetChoices(context)[it] = WidgetChoice("yard", "Yard")
        }
        runBlocking { updates.local(ids) }
    }

    @After
    fun close() {
        scope.cancel()
    }

    private fun image(id: Int = 7) = shadowOf(manager).getViewFor(id).findViewById<ImageView>(R.id.widget_frame).drawable
    private fun text(id: Int, field: Int) = shadowOf(manager).getViewFor(id).findViewById<TextView>(field).text.toString()
    private fun picture() = WidgetPicture(requireNotNull(decodeFrame(jpegBytes())), System.currentTimeMillis() - 720_000, false)

    @Test
    fun firstRunOfflineAndColdLauncherAfterUpdateAndReboot() {
        assertNull(image())
        val picture = picture()
        pictures.save(settings.widgetOwner, "yard", picture)
        for (boot in listOf(0, 21)) {
            Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, boot)
            runBlocking { WidgetUpdates(context).local(ids) }
            assertNotNull(image())
            assertTrue(text(7, R.id.widget_status), text(7, R.id.widget_status).contains("12m ago"))
            assertEquals(picture.fetchedAt, WidgetPictures(context).read(settings.widgetOwner, "yard")?.fetchedAt)
        }
        assertEquals(0, server.server.requestCount)
    }

    @Test
    fun corruptThumbnailIsDiscardedAndTheTotalStoreIsBounded() {
        val owner = settings.widgetOwner
        val thumbnail = picture()
        val directory = File(context.noBackupFilesDir, "widget-pictures")
        repeat(40) { pictures.save(owner, it.toString(), thumbnail) }
        assertEquals(32, directory.listFiles()!!.size)
        pictures.save(owner, "yard", thumbnail)
        File(directory, widgetKey(owner, "yard")).writeBytes(byteArrayOf(1, 2))
        assertNull(pictures.read(owner, "yard"))
        assertFalse(File(directory, widgetKey(owner, "yard")).exists())
        assertNull(pictures.read("another account", "yard"))
    }

    @Test
    fun portraitLandscapeAndPanoramaFitTheLauncher() {
        for ((width, height) in listOf(3840 to 2160, 2160 to 3840, 8192 to 200)) {
            val frame = requireNotNull(decodeFrame(jpegBytes(width, height)))
            assertTrue(frame.width <= MAX_FRAME_WIDTH && frame.height <= FRAME_HEIGHT)
            assertTrue(frame.allocationByteCount <= 700_000)
        }
    }

    @Test
    fun invalidEmptyAndRedirectedResponsesPreserveThePictureAndItsTimestamp() {
        val picture = picture()
        pictures.save(settings.widgetOwner, "yard", picture)
        for (body in listOf("invalid", "", "redirect")) {
            if (body == "redirect") {
                server.server.enqueue(MockResponse.Builder().code(302).addHeader("Location", "/login").build())
            }
            server.server.enqueue(MockResponse.Builder().addHeader("Content-Type", "text/html").body(body).build())
            runBlocking { updates.refresh(ids) }
            assertEquals(picture.fetchedAt, pictures.read(settings.widgetOwner, "yard")?.fetchedAt)
            assertNotNull(image(9))
            assertFalse(WidgetChoices(context).updatedWithin(7, CameraWidget.FRESH_MS))
            if (body == "redirect") assertTrue(text(7, R.id.widget_status).contains("Sign in"))
        }
    }

    @Test
    fun oversizedChunkedJpegCannotReplaceTheSavedFrame() {
        val picture = picture()
        pictures.save(settings.widgetOwner, "yard", picture)
        val body = Buffer().write(jpegBytes()).write(ByteArray(8 * 1024 * 1024))
        server.server.enqueue(MockResponse.Builder().chunkedBody(body, 16 * 1024).build())
        runBlocking { updates.refresh(ids) }
        assertEquals(picture.fetchedAt, pictures.read(settings.widgetOwner, "yard")?.fetchedAt)
        assertFalse(WidgetChoices(context).updatedWithin(7, CameraWidget.FRESH_MS))
        assertTrue(text(7, R.id.widget_status).contains("cannot read"))
    }

    @Test
    fun sharedCameraIsFetchedOnceAndAccessLossRedactsEveryCopy() {
        server.server.enqueue(MockResponse.Builder().addHeader("X-Frigate-Offline", "true").body(Buffer().write(jpegBytes())).build())
        runBlocking { updates.refresh(ids) }
        assertEquals(1, server.server.requestCount)
        assertEquals("360", server.server.takeRequest().url.queryParameter("height"))
        assertNotNull(image(7))
        assertNotNull(image(9))
        assertTrue(text(7, R.id.widget_status).contains("Camera offline"))
        server.server.enqueue(MockResponse.Builder().code(403).build())
        runBlocking { updates.refresh(intArrayOf(7)) }
        assertNull(image(9))
        assertNull(pictures.read(settings.widgetOwner, "yard"))
        assertTrue(text(9, R.id.widget_message).contains("denied"))
    }

    @Test
    fun privacyChangesDuringNetworkReadPreventLatePublication() = runBlocking {
        val observer = scope.launch { updates.observePrivacy(store) }
        for (next in listOf(
            settings.copy(appLock = true),
            settings.copy(signedOut = true),
            settings.copy(username = "other", token = "other"),
        )) {
            store.save(settings)
            updates.local(ids)
            pictures.save(settings.widgetOwner, "yard", picture())
            updates.local(ids)
            assertNotNull(image())
            val requested = CountDownLatch(1)
            val respond = CountDownLatch(1)
            val bytes = jpegBytes()
            server.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requested.countDown()
                    check(respond.await(10, TimeUnit.SECONDS))
                    return MockResponse.Builder().body(Buffer().write(bytes)).build()
                }
            }
            val fetch = async(Dispatchers.IO) { updates.refresh(ids) }
            try {
                assertTrue(requested.await(10, TimeUnit.SECONDS))
                store.save(next)
                withTimeout(5_000) { while (image() != null) delay(10) }
            } finally {
                respond.countDown()
            }
            fetch.await()
            assertNull(image())
            assertNull(image(9))
            assertNull(pictures.read(settings.widgetOwner, "yard"))
            assertEquals(View.VISIBLE, shadowOf(manager).getViewFor(9).findViewById<View>(R.id.widget_message).visibility)
        }
        observer.cancel()
    }

    @Test
    fun anOldSelectionFinishingAfterReconfigurationCannotRepopulateTheStore() = runBlocking {
        val requestIds = intArrayOf(7)
        WidgetChoices(context).forget(intArrayOf(9))
        server.server.enqueue(MockResponse.Builder().body(Buffer().write(jpegBytes())).bodyDelay(500, TimeUnit.MILLISECONDS).build())
        val fetch = async(Dispatchers.IO) { updates.refresh(requestIds) }
        assertNotNull(server.server.takeRequest(5, TimeUnit.SECONDS))
        WidgetChoices(context)[7] = WidgetChoice("door", "Door")
        updates.local(requestIds)
        fetch.await()
        assertNull(image())
        assertNull(pictures.read(settings.widgetOwner, "yard"))
    }

    @Test
    fun smallLauncherSizesReserveSpaceForThePictureStatus() {
        val options = android.os.Bundle().apply {
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 110)
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 80)
        }
        manager.updateAppWidgetOptions(7, options)
        pictures.save(settings.widgetOwner, "yard", picture())
        runBlocking { updates.local(ids) }
        val view = shadowOf(manager).getViewFor(7)
        assertEquals(View.GONE, view.findViewById<View>(R.id.widget_label).visibility)
        assertEquals("Yard", view.contentDescription)
        assertTrue(text(7, R.id.widget_status).contains("12m ago"))
    }

    @Test
    fun switchingCamerasAndDeletingTheLastWidgetExpireTheOldPicture() {
        pictures.save(settings.widgetOwner, "yard", picture())
        val choices = WidgetChoices(context)
        choices[7] = WidgetChoice("door", "Door")
        runBlocking { updates.local(ids) }
        assertNull(image(7))
        assertNotNull(image(9))
        choices.forget(intArrayOf(9))
        assertNull(pictures.read(settings.widgetOwner, "yard"))
    }
}
