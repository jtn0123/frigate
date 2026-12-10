package com.jtn.frigateviewer.widget

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.provider.Settings
import android.text.format.DateFormat
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.test.core.app.ApplicationProvider
import com.jtn.frigateviewer.AppContainer
import com.jtn.frigateviewer.FrigateApp
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.SettingsStore
import com.jtn.frigateviewer.data.TokenCipher
import com.jtn.frigateviewer.installTestContainer
import com.jtn.frigateviewer.nextRequest
import com.jtn.frigateviewer.ui.FIXED_TEST_NOW_MS
import com.jtn.frigateviewer.ui.testSessionMarker
import com.jtn.frigateviewer.withinDeadline
import java.io.File
import java.io.IOException
import java.time.Duration
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Date
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.KeyGenerator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.job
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
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WidgetCacheTest {
    @get:Rule val server = MockWebServerRule()

    @get:Rule val folder = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val scope = CoroutineScope(Dispatchers.IO + Job())
    private val pictures = WidgetPictures(context)
    private lateinit var settings: ServerSettings
    private val owner get() = checkNotNull(settings.widgetOwner)
    private val manager = AppWidgetManager.getInstance(context)
    private val updates = WidgetUpdates(context)
    private val ids = intArrayOf(7, 9)
    private val store by lazy { installTestContainer(folder.root, scope).settingsStore }

    @Before
    fun prepare() {
        settings = runBlocking { store.save(ServerSettings(baseUrl = server.server.url("/").toString(), trackReviews = false)) }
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
    fun close() = runBlocking {
        // The privacy observer unregisters its receiver before Robolectric releases the application.
        scope.coroutineContext.job.cancelAndJoin()
    }

    private fun image(id: Int = 7) = shadowOf(manager).getViewFor(id).findViewById<ImageView>(R.id.widget_frame).drawable
    private fun text(id: Int, field: Int) = shadowOf(manager).getViewFor(id).findViewById<TextView>(field).text.toString()
    private fun picture() = WidgetPicture(requireNotNull(decodeFrame(jpegBytes())), FIXED_TEST_NOW_MS - 720_000, false)

    private suspend fun withPrivacyObserver(settings: Flow<ServerSettings>, block: suspend () -> Unit) {
        val observer = scope.launch { updates.observePrivacy(settings) }
        try {
            block()
        } finally {
            observer.cancelAndJoin()
        }
    }

    @Test
    fun firstRunOfflineAndColdLauncherAfterUpdateAndReboot() {
        assertNull(image())
        val picture = picture()
        pictures.save(owner, "yard", picture)
        for (boot in listOf(0, 21)) {
            Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, boot)
            runBlocking { WidgetUpdates(context).local(ids) }
            assertNotNull(image())
            assertTrue(
                text(7, R.id.widget_status),
                text(7, R.id.widget_status).contains(DateFormat.getTimeFormat(context).format(Date(picture.fetchedAt))),
            )
            assertEquals(picture.fetchedAt, WidgetPictures(context).read(owner, "yard")?.fetchedAt)
        }
        assertEquals(0, server.server.requestCount)
    }

    @Test
    fun captionUsesLocalTimePreferenceAndAddsTheDateForAnOlderPicture() {
        val date = LocalDateTime.of(2026, 6, 14, 17, 42).atZone(ZoneId.systemDefault())
        val picture = picture().copy(fetchedAt = date.toInstant().toEpochMilli())
        val fetched = Date(picture.fetchedAt)
        for (format in listOf("12", "24")) {
            Settings.System.putString(context.contentResolver, Settings.System.TIME_12_24, format)
            val time = DateFormat.getTimeFormat(context).format(fetched)
            for (days in listOf(0L, 1L, 2L)) {
                val view =
                    views(
                        context,
                        7,
                        WidgetChoices(context)[7],
                        WidgetContent.Ready(picture),
                        now = date.plusDays(days).toInstant().toEpochMilli(),
                    )
                manager.updateAppWidget(7, view)
                val stamp = when (days) {
                    0L -> time
                    1L -> "Yesterday $time"
                    else -> {
                        val day = com.jtn.frigateviewer.ui.dayLabel(date.toLocalDate(), date.plusDays(days).toLocalDate())
                        "${day.resolve(context.resources)} $time"
                    }
                }
                assertEquals("Updated $stamp", text(7, R.id.widget_status))
            }
        }
    }

    @Test
    fun decoderIgnoringRgb565StillProducesAPictureWithinBudget() {
        val wide = Bitmap.createBitmap(MAX_FRAME_WIDTH, FRAME_HEIGHT, Bitmap.Config.ARGB_8888)
        assertTrue(wide.allocationByteCount > 700_000)
        val fitted = fitBitmapBudget(wide)
        assertTrue(wide.isRecycled)
        assertTrue(fitted.allocationByteCount <= 700_000)
        assertEquals(MAX_FRAME_WIDTH.toDouble() / FRAME_HEIGHT, fitted.width.toDouble() / fitted.height, 0.02)
    }

    @Test
    fun privacyObservationResubscribesAfterAReadErrorAndClearsBothWidgets() = runBlocking {
        pictures.save(owner, "yard", picture())
        updates.local(ids)
        val retry = CompletableDeferred<Unit>()
        var first = true
        val flaky = flow {
            if (first) {
                first = false
                throw IOException("sensitive fixture")
            }
            retry.complete(Unit)
            emitAll(store.settings)
        }
        withPrivacyObserver(flaky) {
            withTimeout(5_000) { retry.await() }
            store.save(settings.copy(appLock = true))
            withTimeout(5_000) { while (ids.any { image(it) != null }) delay(10) }
            assertNull(pictures.read(owner, "yard"))
        }
    }

    @Test
    fun theSameAccountSigningInAgainCannotUseItsPreviousThumbnail() = runBlocking {
        pictures.save(owner, "yard", picture())
        updates.local(ids)
        assertNotNull(image())
        // The observer need not see the intermediate sign-out. The new login has a different generation.
        store.clearSession()
        val next = store.save(settings)
        assertTrue(next.widgetOwner != owner)
        WidgetUpdates(context).local(ids, WidgetUpdateReason.Resize)
        assertNull(image())
        assertNull(pictures.read(owner, "yard"))
    }

    @Test
    fun signOutRedactsTheLauncherAndStopsFetchingEvenWhenTheTokenFileCannotBeCleared() = runBlocking {
        val primary = PreferenceDataStoreFactory.create(scope = scope) { File(folder.root, "readonly.preferences_pb") }
        val marker = testSessionMarker(folder.newFolder(), scope)
        val key = KeyGenerator.getInstance("AES").generateKey()
        val cipher = TokenCipher { key }
        settings = SettingsStore(primary, cipher, marker).save(settings.copy(username = "viewer", token = "old"))
        val unwritable = object : DataStore<Preferences> by primary {
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences = throw IOException()
        }
        val held = SettingsStore(unwritable, cipher, marker)
        (context.applicationContext as FrigateApp).container = AppContainer(held, null, { null })
        updates.local(ids)
        pictures.save(owner, "yard", picture())
        updates.local(ids)
        assertNotNull(image())
        withPrivacyObserver(held.settings) {
            assertTrue(runCatching { held.clearSession() }.exceptionOrNull() is IOException)
            withTimeout(5_000) { while (ids.any { image(it) != null }) delay(10) }
            assertNull(pictures.read(owner, "yard"))
            assertTrue(updates.local(ids).isEmpty())
            assertTrue(updates.refresh(ids).isEmpty())
            assertEquals(0, server.server.requestCount)
            assertEquals(context.getString(R.string.widget_sign_in), text(7, R.id.widget_message))
        }
    }

    @Test
    fun unreadableStorageHidesEveryWidgetUntilTheSameOwnerCanBeVerifiedAgain() = runBlocking {
        val db = PreferenceDataStoreFactory.create(scope = scope) { File(folder.root, "temporary.preferences_pb") }
        val locked = AtomicBoolean(false)
        val gate = object : DataStore<Preferences> by db {
            override val data = flow {
                if (locked.get()) throw IOException()
                emitAll(db.data)
            }
        }
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val intermittent = SettingsStore(gate, TokenCipher { key }, testSessionMarker(folder.newFolder(), scope))
        settings = intermittent.save(settings)
        (context.applicationContext as FrigateApp).container = AppContainer(intermittent, null, { null })
        val saved = picture()
        pictures.save(owner, "yard", saved)
        updates.local(ids)
        val epoch = WidgetChoices(context).epoch
        val requested = CountDownLatch(1)
        val release = CountDownLatch(1)
        val bytes = jpegBytes()
        server.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requested.countDown()
                check(release.await(10, TimeUnit.SECONDS))
                return MockResponse.Builder().body(Buffer().write(bytes)).build()
            }
        }
        val earlier = async(Dispatchers.IO) { updates.refresh(ids) }
        assertTrue(requested.await(5, TimeUnit.SECONDS))
        locked.set(true)
        try {
            assertEquals(ids.toList(), updates.local(ids, WidgetUpdateReason.Resize).toList())
            assertEquals(ids.toSet(), updates.refresh(ids))
            assertTrue(WidgetChoices(context).epoch > epoch)
            ids.forEach {
                assertNull(image(it))
                assertEquals("", text(it, R.id.widget_label))
                assertEquals(context.getString(R.string.widget_awaiting_storage), text(it, R.id.widget_message))
            }
        } finally {
            release.countDown()
        }
        withinDeadline("earlier widget refresh") { earlier.await() }
        assertNull(image())
        assertEquals(saved.fetchedAt, pictures.read(owner, "yard")?.fetchedAt)
        val unavailable = CompletableDeferred<Unit>()
        // Unlock before the retry delay starts so load cannot push it into longer backoffs.
        val recovered = intermittent.settings.onCompletion { if (unavailable.complete(Unit)) locked.set(false) }
        withPrivacyObserver(recovered) {
            // A successful re-read after unlock needs no preference change or launcher tap.
            withTimeout(5_000) { unavailable.await() }
            withTimeout(5_000) { while (ids.any { image(it) == null }) delay(10) }
            assertEquals(saved.fetchedAt, pictures.read(owner, "yard")?.fetchedAt)
        }
    }

    @Test
    fun corruptThumbnailIsDiscardedAndTheTotalStoreIsBounded() {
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
    fun stoppingARunningRequestRestoresTheCachedPictureWithATerminalMessage() = runBlocking {
        val saved = picture()
        pictures.save(owner, "yard", saved)
        server.server.enqueue(MockResponse.Builder().body(Buffer().write(jpegBytes())).bodyDelay(2, TimeUnit.SECONDS).build())
        val fetch = launch(Dispatchers.IO) { updates.refresh(ids) }
        assertNotNull(server.server.takeRequest(5, TimeUnit.SECONDS))
        assertTrue(text(7, R.id.widget_status).contains(context.getString(R.string.widget_refreshing)))
        fetch.cancelAndJoin()
        val disconnected = context.getSystemService(android.net.ConnectivityManager::class.java).activeNetwork == null
        val terminal = context.getString(if (disconnected) R.string.widget_unreachable_short else R.string.widget_interrupted)
        for (id in ids) {
            assertNotNull(image(id))
            assertTrue(text(id, R.id.widget_status).contains(terminal))
        }
        assertEquals(saved.fetchedAt, pictures.read(owner, "yard")?.fetchedAt)
    }

    @Test
    fun invalidEmptyAndRedirectedResponsesPreserveThePictureAndItsTimestamp() {
        val picture = picture()
        pictures.save(owner, "yard", picture)
        for (body in listOf("invalid", "", "redirect")) {
            if (body == "redirect") {
                server.server.enqueue(MockResponse.Builder().code(302).addHeader("Location", "/login").build())
            }
            server.server.enqueue(MockResponse.Builder().addHeader("Content-Type", "text/html").body(body).build())
            runBlocking { updates.refresh(ids) }
            assertEquals(picture.fetchedAt, pictures.read(owner, "yard")?.fetchedAt)
            assertNotNull(image(9))
            assertFalse(WidgetChoices(context).updatedWithin(7, CameraWidget.FRESH_MS))
            if (body == "redirect") assertTrue(text(7, R.id.widget_status).contains("Sign in"))
        }
    }

    @Test
    fun oversizedChunkedJpegCannotReplaceTheSavedFrame() {
        val picture = picture()
        pictures.save(owner, "yard", picture)
        val body = Buffer().write(jpegBytes()).write(ByteArray(8 * 1024 * 1024))
        server.server.enqueue(MockResponse.Builder().chunkedBody(body, 16 * 1024).build())
        runBlocking { updates.refresh(ids) }
        assertEquals(picture.fetchedAt, pictures.read(owner, "yard")?.fetchedAt)
        assertFalse(WidgetChoices(context).updatedWithin(7, CameraWidget.FRESH_MS))
        assertTrue(text(7, R.id.widget_status).contains("cannot read"))
    }

    @Test
    fun placeholdersAndOfflinePreviewsNeverReplaceARealFrameOrItsTimestamp() = runBlocking {
        for (header in listOf("X-Frigate-Offline", "X-Frigate-Placeholder")) {
            val original = picture()
            for (cached in listOf(false, true)) {
                if (cached) pictures.save(owner, "yard", original) else pictures.remove(owner, "yard")
                server.server.enqueue(MockResponse.Builder().addHeader(header, "true").body(Buffer().write(jpegBytes())).build())
                updates.refresh(ids)
                if (cached) {
                    assertEquals(original.fetchedAt, pictures.read(owner, "yard")?.fetchedAt)
                    assertNotNull(image())
                    assertTrue(
                        text(7, R.id.widget_status).startsWith("Camera offline · "),
                    )
                } else if (header == "X-Frigate-Offline") {
                    assertNotNull(image())
                    assertTrue(requireNotNull(pictures.read(owner, "yard")).offline)
                    assertEquals("Camera offline", text(7, R.id.widget_status))
                    WidgetUpdates(context).local(ids, WidgetUpdateReason.Resize)
                    assertNotNull(image())
                } else {
                    assertNull(image())
                    assertNull(pictures.read(owner, "yard"))
                    assertEquals("No picture", text(7, R.id.widget_message))
                }
                assertFalse(WidgetChoices(context).updatedWithin(7, CameraWidget.FRESH_MS))
            }
        }
    }

    @Test
    fun aNewerOfflinePreviewReachesTheLauncherAndSurvivesARestart() = runBlocking {
        val old = picture().copy(offline = true)
        pictures.save(owner, "yard", old)
        server.server.enqueue(MockResponse.Builder().addHeader("X-Frigate-Offline", "true").body(Buffer().write(jpegBytes(80, 40))).build())
        updates.refresh(ids)
        val saved = requireNotNull(pictures.read(owner, "yard"))
        assertTrue(saved.offline && saved.fetchedAt > old.fetchedAt)
        assertEquals(80, saved.bitmap.width)
        assertNull(WidgetContent.CameraOffline(old).newerPreview(saved))
        assertEquals(80, (image() as android.graphics.drawable.BitmapDrawable).bitmap.width)
        assertEquals("Camera offline", text(7, R.id.widget_status))
        WidgetUpdates(context).local(ids)
        assertEquals(80, (image() as android.graphics.drawable.BitmapDrawable).bitmap.width)
        assertEquals("Refresh requested · Camera offline", text(7, R.id.widget_status))
        assertFalse(WidgetChoices(context).updatedWithin(7, CameraWidget.FRESH_MS))
        server.server.enqueue(MockResponse.Builder().body(Buffer().write(jpegBytes())).build())
        updates.refresh(ids)
        assertFalse(requireNotNull(pictures.read(owner, "yard")).offline)
    }

    @Test
    fun sharedCameraIsFetchedOnceAndAccessLossRedactsEveryCopy() {
        server.server.enqueue(MockResponse.Builder().body(Buffer().write(jpegBytes())).build())
        runBlocking { updates.refresh(ids) }
        assertEquals(1, server.server.requestCount)
        assertEquals("360", server.server.nextRequest().url.queryParameter("height"))
        assertNotNull(image(7))
        assertNotNull(image(9))
        server.server.enqueue(MockResponse.Builder().code(403).build())
        server.server.enqueue(MockResponse.Builder().body("""{"username":"viewer"}""").build())
        runBlocking { updates.refresh(intArrayOf(7)) }
        assertNull(image(9))
        assertNull(pictures.read(owner, "yard"))
        assertTrue(text(9, R.id.widget_message).contains("denied"))
    }

    @Test
    fun refusalsVerifyOnceAndOnlyRestoreAuthorizedCameras() = runBlocking {
        settings = store.save(settings.copy(username = "viewer", token = "session"))
        WidgetChoices(context)[9] = WidgetChoice("door", "Door")
        updates.local(ids)
        pictures.save(owner, "yard", picture())
        pictures.save(owner, "door", picture())
        updates.local(ids)
        val profileRequested = CountDownLatch(1)
        val releaseProfile = CountDownLatch(1)
        val first = AtomicBoolean(true)
        val profiles = java.util.concurrent.atomic.AtomicInteger()
        val jpeg = jpegBytes()
        server.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
                "/api/profile" -> {
                    profiles.incrementAndGet()
                    profileRequested.countDown()
                    check(releaseProfile.await(5, TimeUnit.SECONDS))
                    MockResponse.Builder().body("""{"username":"viewer","allowed_cameras":["yard"]}""").build()
                }
                "/api/door/latest.jpg" -> MockResponse.Builder().code(403).build()
                else -> if (first.getAndSet(false)) {
                    MockResponse.Builder().code(401).build()
                } else {
                    MockResponse.Builder().body(Buffer().write(jpeg)).build()
                }
            }
        }
        val refresh = async(Dispatchers.IO) { updates.refresh(intArrayOf(9)) }
        try {
            assertTrue(profileRequested.await(5, TimeUnit.SECONDS))
            assertNull(image(9))
            assertNotNull(image(7))
        } finally {
            releaseProfile.countDown()
        }
        withinDeadline("widget refresh after profile verification") { refresh.await() }
        updates.refresh(ids)
        assertEquals(1, profiles.get())
        assertNotNull(image(7))
        assertNull(image(9))
        assertTrue(text(9, R.id.widget_message).contains("denied"))
        assertTrue(withinDeadline("saved widget settings") { store.settings.first() }.canResume)
    }

    @Test
    fun confirmedProfileRefusalClearsEveryPictureAndSurvivesColdLocalRendering() = runBlocking {
        settings = store.save(settings.copy(username = "viewer", token = "revoked"))
        WidgetChoices(context)[9] = WidgetChoice("door", "Door")
        updates.local(ids)
        pictures.save(owner, "door", picture())
        pictures.save(owner, "yard", picture())
        updates.local(ids)
        assertNotNull(image(9))
        repeat(2) { server.server.enqueue(MockResponse.Builder().code(401).build()) }
        updates.refresh(intArrayOf(7))
        assertTrue(withinDeadline("saved widget settings") { store.settings.first() }.canResume)
        val restarted = WidgetUpdates(context)
        assertEquals(ids.toList(), restarted.local(ids).toList())
        assertTrue(restarted.refresh(ids).isEmpty())
        assertEquals(2, server.server.requestCount)
        for (id in ids) {
            assertNull(image(id))
            assertEquals("Sign in to Frigate", text(id, R.id.widget_message))
        }
        assertNull(pictures.read(owner, "door"))
        assertNull(pictures.read(owner, "yard"))

        // Reopening the widget's gate requires a matching profile before any image request.
        ShadowSystemClock.advanceBy(Duration.ofSeconds(31))
        server.server.enqueue(MockResponse.Builder().body("""{"username":"viewer"}""").build())
        server.server.enqueue(MockResponse.Builder().body(Buffer().write(jpegBytes())).build())
        restarted.refresh(intArrayOf(7))
        assertNotNull(image())
        assertNull(image(9))
        assertEquals(4, server.server.requestCount)
    }

    @Test
    fun unverifiableProfilesLeaveOtherCamerasAloneAndRetryTheAffectedWidget() = runBlocking {
        WidgetChoices(context)[9] = WidgetChoice("door", "Door")
        for (reply in listOf(MockResponse.Builder().code(503).build(), MockResponse.Builder().body("""{"username":"someone"}""").build())) {
            settings = store.save(settings.copy(username = "viewer", token = "session"))
            updates.local(ids)
            pictures.save(owner, "yard", picture())
            pictures.save(owner, "door", picture())
            updates.local(ids)
            server.server.enqueue(MockResponse.Builder().code(401).build())
            server.server.enqueue(reply)
            assertEquals(setOf(7), updates.refresh(intArrayOf(7)))
            assertNull(image())
            assertNotNull(image(9))
            assertNotNull(pictures.read(owner, "door"))
            assertTrue(withinDeadline("saved widget settings") { store.settings.first() }.canResume)
        }
    }

    @Test
    fun anUnverifiedRefusalHidesTheSavedFrameThroughResizeAndRestartUntilAuthorized() = runBlocking {
        val original = picture()
        pictures.save(owner, "yard", original)
        updates.local(ids)
        server.server.enqueue(MockResponse.Builder().code(401).build())
        server.server.enqueue(MockResponse.Builder().code(503).build())
        assertEquals(ids.toSet(), updates.refresh(intArrayOf(7)))
        val restarted = WidgetUpdates(context)
        restarted.local(ids, WidgetUpdateReason.Resize)
        for (id in ids) assertNull(image(id))
        assertEquals(original.fetchedAt, pictures.read(owner, "yard")?.fetchedAt)

        server.server.enqueue(MockResponse.Builder().body("""{"username":"viewer","allowed_cameras":["yard"]}""").build())
        server.server.enqueue(MockResponse.Builder().addHeader("X-Frigate-Placeholder", "true").body("error graphic").build())
        assertTrue(restarted.refresh(intArrayOf(9)).isEmpty())
        for (id in ids) assertNotNull(image(id))
        assertEquals(original.fetchedAt, pictures.read(owner, "yard")?.fetchedAt)
    }

    @Test
    fun a401OnACameraOutsideTheProfileKeepsItsFrameHiddenUntilAccessReturns() = runBlocking {
        val original = picture()
        pictures.save(owner, "yard", original)
        server.server.enqueue(MockResponse.Builder().code(401).build())
        server.server.enqueue(MockResponse.Builder().body("""{"username":"viewer","allowed_cameras":[]}""").build())
        assertTrue(updates.refresh(ids).isEmpty())
        assertEquals(2, server.server.requestCount)
        assertTrue(text(7, R.id.widget_message).contains("denied"))
        WidgetUpdates(context).local(ids, WidgetUpdateReason.Resize)
        for (id in ids) assertNull(image(id))
        assertEquals(original.fetchedAt, pictures.read(owner, "yard")?.fetchedAt)

        ShadowSystemClock.advanceBy(Duration.ofSeconds(31))
        server.server.enqueue(MockResponse.Builder().body("""{"username":"viewer","allowed_cameras":["yard"]}""").build())
        server.server.enqueue(MockResponse.Builder().addHeader("X-Frigate-Placeholder", "true").build())
        updates.refresh(ids)
        for (id in ids) assertNotNull(image(id))
        assertEquals(original.fetchedAt, pictures.read(owner, "yard")?.fetchedAt)
    }

    @Test
    fun aSlowProfileGetsItsOwnDeadlineAfterTheFrameBatchEnds() = runBlocking {
        server.server.enqueue(MockResponse.Builder().code(401).build())
        server.server.enqueue(
            MockResponse.Builder().headersDelay(2, TimeUnit.SECONDS).body("""{"username":"viewer","allowed_cameras":["yard"]}""").build(),
        )
        server.server.enqueue(MockResponse.Builder().body(Buffer().write(jpegBytes())).build())
        assertTrue(WidgetUpdates(context, frameBudgetMs = 1_000).refresh(ids).isEmpty())
        assertNotNull(image())
        assertNotNull(image(9))
        assertEquals(3, server.server.requestCount)
    }

    @Test
    fun aProfileTimeoutRetriesTheHeldCameraWithoutReusingTheTimeout() = runBlocking {
        WidgetChoices(context)[9] = WidgetChoice("door", "Door")
        server.server.enqueue(MockResponse.Builder().code(401).build())
        server.server.enqueue(MockResponse.Builder().headersDelay(12, TimeUnit.SECONDS).body("{}").build())
        assertEquals(setOf(7), updates.refresh(intArrayOf(7)))
        server.server.enqueue(MockResponse.Builder().body("""{"username":"viewer"}""").build())
        server.server.enqueue(MockResponse.Builder().body(Buffer().write(jpegBytes())).build())
        assertTrue(updates.refresh(intArrayOf(7)).isEmpty())
        assertNotNull(image())
        assertEquals(4, server.server.requestCount)
    }

    @Test
    fun aCancelledProfileDoesNotBlockTheNextWorkerFromVerifyingImmediately() = runBlocking {
        server.server.enqueue(MockResponse.Builder().code(401).build())
        server.server.enqueue(MockResponse.Builder().headersDelay(2, TimeUnit.SECONDS).body("{}").build())
        val worker = launch(Dispatchers.IO) { updates.refresh(ids) }
        assertEquals("/api/yard/latest.jpg", server.server.takeRequest(5, TimeUnit.SECONDS)?.url?.encodedPath)
        assertEquals("/api/profile", server.server.takeRequest(5, TimeUnit.SECONDS)?.url?.encodedPath)
        worker.cancelAndJoin()
        server.server.enqueue(MockResponse.Builder().body("""{"username":"viewer"}""").build())
        server.server.enqueue(MockResponse.Builder().body(Buffer().write(jpegBytes())).build())
        assertTrue(updates.refresh(ids).isEmpty())
        assertNotNull(image())
        assertEquals(4, server.server.requestCount)
    }

    @Test
    fun privacyChangesDuringNetworkReadPreventLatePublication() = runBlocking {
        val observed = MutableStateFlow<String?>(null)
        withPrivacyObserver(store.settings.onEach { observed.value = it.widgetOwner }) {
            for (next in listOf(
                settings.copy(appLock = true),
                settings.copy(signedOut = true),
                settings.copy(username = "other", token = "other"),
            )) {
                settings = store.save(settings)
                // Let the observer receive the restored owner so DataStore cannot conflate it with [next].
                withTimeout(5_000) { observed.first { it == owner } }
                updates.local(ids)
                pictures.save(owner, "yard", picture())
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
                withinDeadline("held widget frame") { fetch.await() }
                assertNull(image())
                assertNull(image(9))
                assertNull(pictures.read(owner, "yard"))
                assertEquals(View.VISIBLE, shadowOf(manager).getViewFor(9).findViewById<View>(R.id.widget_message).visibility)
            }
        }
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
        withinDeadline("held widget frame") { fetch.await() }
        assertNull(image())
        assertNull(pictures.read(owner, "yard"))
    }

    @Test
    fun compactWidgetsShowTheProblemWithACachedPictureAndHideRoutineStatus() {
        val compact = android.os.Bundle().apply {
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 110)
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 80)
        }
        val large = android.os.Bundle().apply {
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 300)
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 180)
        }
        val picture = picture()
        val choice = requireNotNull(WidgetChoices(context)[7])
        fun render(size: android.os.Bundle, content: WidgetContent): View {
            manager.updateAppWidgetOptions(7, size)
            manager.updateAppWidget(7, views(context, 7, choice, content, cached = picture))
            return shadowOf(manager).getViewFor(7)
        }
        val offline = WidgetContent.CameraOffline()
        val small = render(compact, offline)
        assertEquals(View.VISIBLE, small.findViewById<View>(R.id.widget_compact_caption).visibility)
        val problem = small.findViewById<TextView>(R.id.widget_problem)
        assertEquals(View.VISIBLE, problem.visibility)
        assertEquals(context.getString(R.string.widget_camera_offline), problem.text)
        assertEquals(View.GONE, small.findViewById<View>(R.id.widget_status).visibility)
        val expanded = render(large, offline)
        assertEquals(View.GONE, expanded.findViewById<View>(R.id.widget_compact_caption).visibility)
        assertEquals(View.VISIBLE, expanded.findViewById<View>(R.id.widget_status).visibility)
        assertTrue(text(7, R.id.widget_status).contains(problem.text))
        assertEquals(View.VISIBLE, expanded.findViewById<View>(R.id.widget_large_message).visibility)
        val signedOut = render(compact, WidgetContent.SignedOut)
        assertEquals(View.GONE, signedOut.findViewById<View>(R.id.widget_label).visibility)
        assertEquals(View.GONE, signedOut.findViewById<View>(R.id.widget_large_message).visibility)
        assertEquals(View.VISIBLE, signedOut.findViewById<View>(R.id.widget_problem).visibility)
        assertEquals(context.getString(R.string.widget_sign_in), text(7, R.id.widget_problem))
        val ready = render(compact, WidgetContent.Ready(picture))
        assertEquals(View.GONE, ready.findViewById<View>(R.id.widget_problem).visibility)
    }

    @Test
    fun resizingKeepsTheCameraAndSpokenStatusAndBadgeAcrossSizes() {
        val picture = picture()
        val choice = requireNotNull(WidgetChoices(context)[7])
        pictures.save(owner, choice.camera, picture)
        WidgetChoices(context).markUpdated(7)
        manager.updateAppWidget(7, views(context, 7, choice, WidgetContent.Ready(picture, 2)))
        for ((width, height) in listOf(110 to 80, 180 to 95, 150 to 200, 180 to 110, 360 to 320)) {
            val compact = width <= 150 || height <= 95
            manager.updateAppWidgetOptions(
                7,
                android.os.Bundle().apply {
                    putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, width)
                    putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, height)
                },
            )
            runBlocking { updates.local(intArrayOf(7), WidgetUpdateReason.Resize) }
            val view = shadowOf(manager).getViewFor(7)
            // Robolectric does not implement partiallyUpdateAppWidget. Apply the launcher payload to its existing view.
            resizedCaption(context, 7).reapply(context, view)
            assertEquals(View.VISIBLE, view.findViewById<View>(R.id.widget_label).visibility)
            assertEquals(if (compact) View.GONE else View.VISIBLE, view.findViewById<View>(R.id.widget_status).visibility)
            assertEquals("Yard, ${text(7, R.id.widget_status)}, 2 alerts to review across all cameras", view.contentDescription)
        }
    }

    @Test
    fun switchingCamerasAndDeletingTheLastWidgetExpireTheOldPicture() {
        pictures.save(owner, "yard", picture())
        val choices = WidgetChoices(context)
        choices[7] = WidgetChoice("door", "Door")
        runBlocking { updates.local(ids) }
        assertNull(image(7))
        assertNotNull(image(9))
        choices.forget(intArrayOf(9))
        assertNull(pictures.read(owner, "yard"))
    }
}
