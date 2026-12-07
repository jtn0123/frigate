package com.jtn.frigateviewer.alerts

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.jtn.frigateviewer.AppContainer
import com.jtn.frigateviewer.data.Camera
import com.jtn.frigateviewer.data.ReviewData
import com.jtn.frigateviewer.data.ReviewItem
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.Session
import com.jtn.frigateviewer.data.StartupGrid
import com.jtn.frigateviewer.data.pictureOwner
import com.jtn.frigateviewer.nextRequest
import com.jtn.frigateviewer.runWithDeadline
import com.jtn.frigateviewer.ui.json
import com.jtn.frigateviewer.ui.testSettingsStore
import com.jtn.frigateviewer.withinDeadline
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import mockwebserver3.MockResponse
import mockwebserver3.junit4.MockWebServerRule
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
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
class AlertDeliveryTest {
    @get:Rule val temp = TemporaryFolder()

    @get:Rule val server = MockWebServerRule()
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val store by lazy { testSettingsStore(File(temp.root, "alerts.preferences_pb"), scope) }
    private val container by lazy { AppContainer(store, null, { error("Alert work accessed the tunnel") }) }
    private val notices by lazy { AlertNotifications(app) }
    private val manager by lazy { app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager }
    private val work get() = WorkManager.getInstance(app)
    private var now = 105_000L
    private val check by lazy { AlertCheck(container, notices::permitted, notices::show, notices::expired) { now } }
    private val yard = ReviewItem("first", "yard", 101.0, severity = "alert", thumbPath = "")

    @Before
    fun setup() {
        runBlocking { store.save(ServerSettings(baseUrl = server.server.url("/").toString())) }
    }

    @After
    fun tearDown() = scope.cancel()

    private suspend fun optIn(vararg cameras: String) {
        store.update { it.copy(cameraAlerts = cameras.associateWith { AlertCursor(100_000L) }) }
    }

    private fun allow() = shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)

    private fun profile() = server.server.enqueue(json("""{"allowed_cameras":["yard"]}"""))

    private fun reviews(vararg items: ReviewItem) = server.server.enqueue(json(Json.encodeToString(items.toList())))

    @Test
    fun aForeignNetworkCannotReceiveTheAlertWorkerCookie() = runBlocking {
        store.save(ServerSettings(baseUrl = server.server.url("/").toString(), token = "saved", trustedNetworks = setOf("home")))
        store.routes = com.jtn.frigateviewer.data.CleartextRoutes { com.jtn.frigateviewer.data.HttpPath("away") }
        allow()
        optIn("yard")
        check.run()
        assertEquals(0, server.server.requestCount)
        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Test
    fun defaultPermissionAndLockGateWorkBeforeNetworkAccess() = runBlocking {
        check.run()
        optIn("yard")
        assertFalse(notices.permitted)
        check.run()
        allow()
        store.update { it.copy(appLock = true) }
        check.run()
        assertEquals(0, server.server.requestCount)
        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Test
    fun alertShowsTheLatestEventsCameraObjectsAndStartTime() = runBlocking {
        allow()
        val key = "back_yard"
        optIn(key)
        val login = savedSettings()
        val camera = Camera(key, "Kitchen garden", 0, true, emptyMap(), 16, 9)
        val grid = StartupGrid(login.pictureOwner, now, listOf(camera))
        for (confirmed in listOf(true, false)) {
            store.startup.save(login, grid.takeIf { confirmed })
            server.server.enqueue(json("""{"allowed_cameras":["back_yard"]}"""))
            val seconds = now / 1000.0
            reviews(
                yard.copy(
                    id = "newest-$now",
                    camera = key,
                    startTime = seconds,
                    data = ReviewData(objects = listOf("person-verified", "car")),
                ),
                yard.copy(id = "older-$now", camera = key, startTime = seconds - 1, data = ReviewData(objects = listOf("dog"))),
            )
            check.run()
            val posted = manager.activeNotifications.single().notification
            assertEquals(if (confirmed) "Kitchen garden" else "Back yard", posted.extras.getCharSequence("android.title"))
            assertEquals("2 new alerts. Latest: Person, Car.", posted.extras.getCharSequence("android.text"))
            assertEquals(now, posted.`when`)
            assertTrue(posted.extras.getBoolean("android.showWhen"))
            assertEquals("Quiet alerts for cameras you turn on.", manager.getNotificationChannel(posted.channelId).description)
            now += 301_000
        }
    }

    @Test
    fun notificationTimeUsesThePhoneClockWhenTheServerClockIsAheadOrBehind() {
        allow()
        val cursor = AlertCursor(0, enabledServerMs = 0)
        for (offset in listOf(60_000L, -60_000L)) {
            val event = yard.copy(startTime = (now + offset) / 1000.0, data = ReviewData(objects = listOf("dog")))
            val batch = cursor.advance("yard", listOf(event), now, offset)
            notices.show(1L, "yard", "Yard", batch)
            val posted = manager.activeNotifications.single().notification
            assertEquals(now, posted.`when`)
            assertEquals("Dog. Tap to review.", posted.extras.getCharSequence("android.text"))
        }
    }

    @Test
    fun offlineCatchUpDeduplicatesFiltersAndUpdatesOneSilentNotification() = runBlocking {
        allow()
        optIn("yard", "removed")
        profile()
        server.server.enqueue(MockResponse.Builder().code(503).build())
        check.run()
        assertEquals(mapOf("yard" to AlertCursor(100_000)), savedSettings().cameraAlerts)
        assertTrue(manager.activeNotifications.isEmpty())

        profile()
        reviews(
            yard,
            yard,
            yard.copy(id = "newer", startTime = 102.0),
            yard.copy(camera = "indoor"),
            yard.copy(id = "motion", severity = "detection"),
            yard.copy(id = "old", startTime = 99.0),
        )
        check.run()
        val saved = savedSettings()
        val posted = manager.activeNotifications.single().notification
        assertEquals("2 new alerts. Tap to review the latest.", posted.extras.getCharSequence("android.text"))
        val channel = manager.getNotificationChannel(posted.channelId)
        assertEquals(NotificationManager.IMPORTANCE_LOW, channel.importance)
        assertFalse(channel.canShowBadge())
        assertNull(channel.sound)
        val intent = shadowOf(posted.contentIntent).savedIntent
        val target = AlertTarget.from(app, intent)!!
        assertEquals(AlertTarget(saved.generation, "yard", "newer"), target)
        assertTrue(target.current(saved))
        val advanced = saved.cameraAlerts.getValue("yard").copy(latestId = "another-review")
        assertTrue(target.current(saved.copy(cameraAlerts = mapOf("yard" to advanced))))
        assertFalse(target.current(saved.copy(cameraAlerts = emptyMap())))
        assertFalse(target.current(saved.copy(appLock = true)))
        assertFalse(target.current(saved.copy(signedOut = true)))
        assertFalse(target.current(saved.copy(generation = saved.generation + 1)))
        assertNull(AlertTarget.from(app, Intent(intent).replaceExtras(null as android.os.Bundle?)))

        now += 299_999
        profile()
        check.run()
        assertEquals(5, server.server.requestCount)
        now++
        profile()
        reviews(yard, yard.copy(id = "newer", startTime = 102.0))
        check.run()
        assertEquals(saved.cameraAlerts.getValue("yard").postedAtMs, savedSettings().cameraAlerts.getValue("yard").postedAtMs)
        now += 1_000
        profile()
        reviews(yard, yard.copy(id = "latest", startTime = 405.5))
        check.run()
        assertEquals("New alert. Tap to review.", manager.activeNotifications.single().notification.extras.getCharSequence("android.text"))
        val requests = List(server.server.requestCount) { server.server.nextRequest().url }
        val reads = requests.filter { it.encodedPath == "/api/review" }
        assertEquals(listOf("100", "100", "105", "405"), reads.map { it.queryParameter("after") })
        assertTrue(reads.all { it.queryParameter("severity") == "alert" && it.queryParameter("cameras") == "yard" })
        notices.clearExcept(saved.generation, emptySet())
        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Test
    fun expiredProfileOrReviewPostsOncePerLoginAndPreservesTheLastSuccessfulTime() = runBlocking {
        allow()
        for (stage in listOf("profile", "review")) {
            val login = store.save(ServerSettings(baseUrl = server.server.url("/").toString(), token = "saved"))
            optIn("yard")
            profile()
            reviews()
            check.run()
            assertEquals(now, savedSettings().lastAlertCheckMs)
            now += 1_000
            if (stage == "review") profile()
            server.server.enqueue(MockResponse.Builder().code(401).build())
            check.run()
            val notice = manager.activeNotifications.single()
            assertEquals(android.app.Notification.VISIBILITY_SECRET, notice.notification.visibility)
            assertEquals(login.generation, expiryGeneration(app, shadowOf(notice.notification.contentIntent).savedIntent))
            assertEquals("Sign in again to keep camera alerts", notice.notification.extras.getCharSequence("android.title"))
            manager.cancelAll()
            server.server.enqueue(MockResponse.Builder().code(401).build())
            check.run()
            assertTrue(manager.activeNotifications.isEmpty())
            assertEquals(now - 1_000, savedSettings().lastAlertCheckMs)
            assertTrue(savedSettings().alertLoginRequired)
            profile()
            reviews()
            check.run()
            assertFalse(savedSettings().alertExpiryNotified)
            server.server.enqueue(MockResponse.Builder().code(401).build())
            check.run()
            assertEquals(1, manager.activeNotifications.size)
            manager.cancelAll()
            store.update { it.copy(token = "renewed") }
            assertFalse(savedSettings().alertExpiryNotified)
            assertFalse(savedSettings().alertLoginRequired)
        }
    }

    @Test
    fun aValidProfileRearmsExpiryEvenWhenACameraPageFails() = runBlocking {
        allow()
        store.save(ServerSettings(baseUrl = server.server.url("/").toString(), token = "saved"))
        optIn("yard")
        server.server.enqueue(MockResponse.Builder().code(401).build())
        check.run()
        assertTrue(savedSettings().alertExpiryNotified)
        profile()
        server.server.enqueue(MockResponse.Builder().code(500).build())
        check.run()
        val settings = savedSettings()
        assertFalse(settings.alertExpiryNotified)
        assertFalse(settings.alertLoginRequired)
        assertEquals(0L, settings.lastAlertCheckMs)
    }

    @Test
    fun aDifferentRecorderProfileCannotProvideCamerasForTheSavedLogin() = runBlocking {
        val named = ServerSettings(baseUrl = server.server.url("/").toString(), username = "owner", token = "test")
        store.save(named)
        allow()
        optIn("yard")
        server.server.enqueue(json("""{"username":"other","allowed_cameras":["yard"]}"""))
        check.run()
        assertEquals(1, server.server.requestCount)
        assertNull(savedSettings().cameraAlerts["yard"]?.after)
        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Test
    fun lateReviewCannotPublishAfterPrivacyOrIdentityChanges() = runBlocking {
        allow()
        for (change in listOf("lock", "permission", "signout", "replace")) {
            store.save(ServerSettings(baseUrl = server.server.url("/").toString()))
            optIn("yard")
            var granted = true
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            server.server.dispatcher = object : mockwebserver3.Dispatcher() {
                override fun dispatch(request: mockwebserver3.RecordedRequest): MockResponse {
                    if (request.url.encodedPath == "/api/profile") return json("""{"allowed_cameras":["yard"]}""")
                    started.complete(Unit)
                    runWithDeadline("release held alert response") { release.await() }
                    return json(Json.encodeToString(listOf(yard)))
                }
            }
            val running = async(Dispatchers.IO) { AlertCheck(container, { granted }, notices::show, notices::expired) { now }.run() }
            try {
                kotlinx.coroutines.withTimeout(10_000) { started.await() }
                when (change) {
                    "lock" -> store.update { it.copy(appLock = true) }
                    "permission" -> granted = false
                    "signout" -> store.clearSession()
                    "replace" -> store.save(savedSettings().copy(username = "other", token = "test"))
                }
            } finally {
                release.complete(Unit)
            }
            withinDeadline("completed alert delivery") { running.await() }
            assertTrue(change, manager.activeNotifications.isEmpty())
            assertNull(savedSettings().cameraAlerts["yard"]?.postedAtMs)
        }
    }

    @Test
    fun firstPollUsesTheRecorderTimeAtOptInAfterADeviceClockJump() = runBlocking {
        allow()
        val saved = savedSettings()
        server.server.enqueue(
            MockResponse.Builder().addHeader("Date", "Thu, 01 Jan 1970 00:01:40 GMT")
                .body("""{"allowed_cameras":["yard"]}""").build(),
        )
        val sample = Session(saved).api.alertAccess(saved)
        store.alerts.setEnabled(saved, "yard", true, sample.serverNowMs())
        val cursor = savedSettings().cameraAlerts.getValue("yard")
        assertEquals(100L, cursor.enabledServerMs!! / 1000)
        // Before this first poll the device clock was corrected to match the recorder.
        profile()
        reviews(yard.copy(id = "old", startTime = 99.0), yard)
        check.run()
        val query = List(3) { server.server.nextRequest() }.last().url
        assertEquals("100", query.queryParameter("after"))
        assertEquals("New alert. Tap to review.", manager.activeNotifications.single().notification.extras.getCharSequence("android.text"))
    }

    @Test
    fun observerFailuresAreContainedAndOnlyLogTheExceptionType() = runBlocking {
        withinDeadline("failed alert observer to stop") {
            AlertWork.start(scope, app, flow { throw IllegalStateException("private details") }).join()
        }
        assertTrue(scope.isActive)
        assertEquals("Alert scheduler failed: IllegalStateException", ShadowLog.getLogsForTag("FrigateAlerts").last().msg)
    }

    @Test
    fun foregroundPermissionRefreshCancelsAndRestoresThePeriodicCheck() = runBlocking {
        val config = Configuration.Builder().setExecutor(SynchronousExecutor()).setTaskExecutor(SynchronousExecutor()).build()
        WorkManagerTestInitHelper.initializeTestWorkManager(app, config)
        allow()
        optIn("yard")
        val observer = AlertWork.start(scope, app, store.settings)
        try {
            val first = awaitScheduled(true).single()
            shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
            AlertWork.refreshPermission()
            awaitScheduled(false)
            assertEquals(WorkInfo.State.CANCELLED, work.getWorkInfoById(first.id).get(5, TimeUnit.SECONDS)?.state)
            allow()
            AlertWork.refreshPermission()
            assertTrue(awaitScheduled(true).single().id != first.id)
            assertTrue("The subscription survives revocation", "yard" in savedSettings().cameraAlerts)
        } finally {
            observer.cancel()
            withinDeadline("cancelled alert observer to stop") { observer.join() }
            WorkManagerTestInitHelper.closeWorkDatabase()
        }
    }

    private suspend fun savedSettings() = withinDeadline("saved alert settings") { store.settings.first() }

    private suspend fun awaitScheduled(active: Boolean): List<WorkInfo> = kotlinx.coroutines.withTimeout(10_000) {
        work.getWorkInfosForUniqueWorkFlow(AlertWork.PERIODIC)
            .map { jobs -> jobs.filterNot { it.state.isFinished } }
            .first { it.isNotEmpty() == active }
    }

    @Test
    fun schedulerUsesOneNetworkConstrainedJobAndCancelsOnSignOut() = runBlocking {
        val config = Configuration.Builder().setExecutor(SynchronousExecutor()).setTaskExecutor(SynchronousExecutor()).build()
        WorkManagerTestInitHelper.initializeTestWorkManager(app, config)
        try {
            val empty = savedSettings()
            AlertWork.observe(app, flowOf(empty), flowOf(0L))
            AlertWork.foreground(app, empty)
            assertTrue(work.getWorkInfosForUniqueWork(AlertWork.FOREGROUND).get(5, TimeUnit.SECONDS).isEmpty())
            assertTrue(work.getWorkInfosForUniqueWork(AlertWork.PERIODIC).get(5, TimeUnit.SECONDS).isEmpty())
            allow()
            optIn("yard")
            val saved = savedSettings()
            AlertWork.observe(app, flowOf(saved, saved), flowOf(0L))
            repeat(2) { AlertWork.foreground(app, saved) }
            val periodic = work.getWorkInfosForUniqueWork(AlertWork.PERIODIC).get(5, TimeUnit.SECONDS).single()
            assertEquals(TimeUnit.MINUTES.toMillis(15), periodic.periodicityInfo?.repeatIntervalMillis)
            for (job in listOf(periodic, work.getWorkInfosForUniqueWork(AlertWork.FOREGROUND).get(5, TimeUnit.SECONDS).single())) {
                assertEquals(NetworkType.CONNECTED, job.constraints.requiredNetworkType)
            }
            // Recreated process: the observer never saw the old login in memory.
            AlertWork.observe(app, flowOf(saved.copy(signedOut = true)), flowOf(0L))
            assertEquals(WorkInfo.State.CANCELLED, work.getWorkInfoById(periodic.id).get(5, TimeUnit.SECONDS)?.state)
        } finally {
            WorkManagerTestInitHelper.closeWorkDatabase()
        }
    }

    @Test
    fun alertObserverCreatesSilentChannelOnOptInWithoutPostingAndPreservesUserSettings() = runBlocking {
        val config = Configuration.Builder().setExecutor(SynchronousExecutor()).setTaskExecutor(SynchronousExecutor()).build()
        WorkManagerTestInitHelper.initializeTestWorkManager(app, config)
        try {
            val empty = savedSettings()
            AlertWork.observe(app, flowOf(empty), flowOf(0L))
            assertNull(manager.getNotificationChannel("camera_alerts"))
            assertTrue(manager.activeNotifications.isEmpty())

            allow()
            optIn("yard")
            val enabled = savedSettings()
            AlertWork.observe(app, flowOf(enabled), flowOf(0L))
            val channel = manager.getNotificationChannel("camera_alerts")
            assertNotNull(channel)
            assertEquals(NotificationManager.IMPORTANCE_LOW, channel.importance)
            assertFalse(channel.canShowBadge())
            assertNull(channel.sound)
            assertTrue(manager.activeNotifications.isEmpty())

            channel.importance = NotificationManager.IMPORTANCE_DEFAULT
            AlertWork.observe(app, flowOf(enabled.copy(cameraAlerts = emptyMap())), flowOf(0L))
            assertEquals(NotificationManager.IMPORTANCE_DEFAULT, manager.getNotificationChannel("camera_alerts")?.importance)
            assertTrue(manager.activeNotifications.isEmpty())

            AlertWork.observe(app, flowOf(enabled), flowOf(0L))
            assertEquals(NotificationManager.IMPORTANCE_DEFAULT, manager.getNotificationChannel("camera_alerts")?.importance)
            assertTrue(manager.activeNotifications.isEmpty())
        } finally {
            WorkManagerTestInitHelper.closeWorkDatabase()
        }
    }
}
