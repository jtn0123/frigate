package com.jtn.frigateviewer.widget

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.Context
import android.net.NetworkCapabilities
import android.widget.ImageView
import android.widget.TextView
import androidx.compose.runtime.snapshots.Snapshot
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.workDataOf
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.awaitIo
import com.jtn.frigateviewer.container
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.TunnelSettings
import com.jtn.frigateviewer.installTestContainer
import com.jtn.frigateviewer.nextRequest
import com.jtn.frigateviewer.tunnel.DirectRoute
import com.jtn.frigateviewer.tunnel.FakeBackend
import com.jtn.frigateviewer.tunnel.FakeRoute
import com.jtn.frigateviewer.tunnel.Probe
import com.jtn.frigateviewer.tunnel.Reach
import com.jtn.frigateviewer.tunnel.RemoteAccess
import com.jtn.frigateviewer.tunnel.TunnelStatus
import com.jtn.frigateviewer.tunnel.elapse
import com.jtn.frigateviewer.tunnel.tunnelFile
import com.jtn.frigateviewer.withinDeadline
import com.jtn.frigateviewer.work.WidgetWorker
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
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
class WidgetDeliveryTest {
    @get:Rule val server = MockWebServerRule()

    @get:Rule val temp = TemporaryFolder()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val scope = CoroutineScope(Dispatchers.IO + Job())
    private val timed = TestScope(StandardTestDispatcher())
    private val widgetManager = AppWidgetManager.getInstance(context)
    private val manager get() = WorkManager.getInstance(context)

    @Before
    fun setUp() {
        val config = Configuration.Builder().setExecutor(SynchronousExecutor()).setTaskExecutor(SynchronousExecutor()).build()
        WorkManagerTestInitHelper.initializeTestWorkManager(context, config)
        val container = installTestContainer(temp.root, scope)
        runBlocking { container.settingsStore.save(ServerSettings(baseUrl = server.server.url("/").toString(), trackReviews = false)) }
        for (id in 1..2) {
            shadowOf(widgetManager).addBoundWidget(
                id,
                AppWidgetProviderInfo().apply {
                    provider =
                        ComponentName(context, CameraWidget::class.java)
                },
            )
            WidgetChoices(context)[id] = WidgetChoice("camera$id", "Camera $id")
            server.server.enqueue(MockResponse.Builder().body(Buffer().write(jpegBytes())).build())
        }
    }

    @After
    fun tearDown() {
        timed.cancel()
        timed.testScheduler.runCurrent()
        scope.cancel()
        WorkManagerTestInitHelper.closeWorkDatabase()
    }

    @Test
    fun onlyTransientFailuresAreRetriedAndTheThirdAttemptEnds() = runBlocking {
        val bytes = jpegBytes()
        server.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if ("camera1" in request.url.pathSegments) {
                    MockResponse.Builder().code(503).build()
                } else {
                    MockResponse.Builder().body(Buffer().write(bytes)).build()
                }
        }
        val name = WidgetWorker.enqueue(context, intArrayOf(1, 2))
        for (attempt in 0..2) {
            val worker = TestListenableWorkerBuilder<WidgetWorker>(context)
                .setInputData(workDataOf(WidgetWorker.BATCH to name)).setRunAttemptCount(attempt).build()
            val expected = if (attempt < 2) ListenableWorker.Result.retry() else ListenableWorker.Result.success()
            assertEquals(expected, worker.doWork())
        }
        assertEquals(4, server.server.requestCount)
        val cameras = (1..4).map { server.server.nextRequest().url.pathSegments[1] }
        assertEquals(1, cameras.count { it == "camera2" })
        assertEquals(3, cameras.count { it == "camera1" })
    }

    @Test
    fun anotherVpnBecomingReachableHandsTheRouteToOneJobUntilItsPicturesArrive() = runBlocking {
        val store = context.container.settingsStore
        store.saveTunnel(TunnelSettings(tunnelFile(), "home", enabled = true))
        val backend = FakeBackend()
        val route = FakeRoute(Reach.NOT_DIRECT, otherVpn = true)
        val access = RemoteAccess(timed, store, backend, route, context.packageName)
        access.foreground()
        timed.testScheduler.awaitIo("blocked VPN route") { access.status == TunnelStatus.OtherVpnInTheWay }
        val handoff = timed.async { refreshOnForeground(context, access) }
        timed.testScheduler.runCurrent()
        val jobs = manager.getWorkInfosByTagFlow(WidgetWorker::class.java.name)
        assertEquals(emptyList<WorkInfo>(), withinDeadline("scheduled widget jobs") { jobs.first() })
        route.reach = Reach.DIRECT
        access.check()
        timed.testScheduler.awaitIo("ready VPN route") { access.status == TunnelStatus.OtherVpn && access.routeReady }
        Snapshot.sendApplyNotifications()
        withTimeout(5_000) { handoff.await() }
        val work = withTimeout(5_000) { jobs.first { it.isNotEmpty() }.single() }
        val released = scope.async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { access.holds.released() }
        assertEquals(false, released.isCompleted)
        access.background()
        WorkManagerTestInitHelper.getTestDriver(context)!!.setAllConstraintsMet(work.id)
        withTimeout(10_000) { released.await() }
        assertEquals(2, server.server.requestCount)
        assertEquals(0, backend.ups.size)
    }

    @Test
    fun settledHomeWithAnOriginErrorHandsOffWidgetsWithoutAnotherProbe() = runBlocking {
        val store = context.container.settingsStore
        store.saveTunnel(TunnelSettings(tunnelFile(), "home", enabled = true))
        val access = RemoteAccess(timed, store, FakeBackend(), FakeRoute(Reach.ORIGIN_ERROR), context.packageName)
        access.foreground()
        timed.testScheduler.awaitIo("settled home route") { access.routeDecision.value.status == TunnelStatus.Home }
        assertFalse(access.routeReady)
        withTimeout(5_000) { refreshOnForeground(context, access) }
        val jobs = manager.getWorkInfosByTagFlow(WidgetWorker::class.java.name)
        val job = withTimeout(5_000) { jobs.first { it.isNotEmpty() }.single() }
        WorkManagerTestInitHelper.getTestDriver(context)!!.setAllConstraintsMet(job.id)
        withTimeout(10_000) { jobs.first { it.single().state.isFinished } }
        assertEquals(2, server.server.requestCount)
    }

    @Test
    fun staleHomeFromTheLastVisitWaitsForTheNewDecision() = runBlocking {
        val store = context.container.settingsStore
        store.saveTunnel(TunnelSettings(tunnelFile(), "home", enabled = true))
        val prior = FakeRoute(Reach.DIRECT)
        val probing = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        val route = object : DirectRoute by prior {
            override suspend fun check(baseUrl: String, ownTunnelUp: Boolean, fingerprint: String?): Probe {
                if (prior.checkedWithTunnel.isNotEmpty()) {
                    probing.complete(Unit)
                    answer.await()
                }
                return prior.check(baseUrl, ownTunnelUp, fingerprint)
            }
        }
        val access = RemoteAccess(timed, store, FakeBackend(), route, context.packageName)
        access.foreground()
        timed.testScheduler.awaitIo("ready route") { access.routeReady }
        access.background()
        access.foreground()
        timed.testScheduler.awaitIo("fresh route probe") { probing.isCompleted }
        assertFalse(access.routeDecision.value.isSettled)
        assertFalse(access.routeReady)
        val handoff = async(start = CoroutineStart.UNDISPATCHED) { refreshOnForeground(context, access) }
        val jobs = manager.getWorkInfosByTagFlow(WidgetWorker::class.java.name)
        assertTrue(withinDeadline("scheduled widget jobs") { jobs.first() }.isEmpty())
        answer.complete(Unit)
        timed.testScheduler.awaitIo("ready route") { access.routeReady }
        Snapshot.sendApplyNotifications()
        withTimeout(5_000) { handoff.await() }
        val job = withTimeout(5_000) { jobs.first { it.isNotEmpty() }.single() }
        WorkManagerTestInitHelper.getTestDriver(context)!!.setAllConstraintsMet(job.id)
        withTimeout(10_000) { jobs.first { it.single().state.isFinished } }
        assertEquals(2, server.server.requestCount)
    }

    @Test
    fun tunnelIdleCloseWaitsForAnInFlightWidgetAtTheEndOfTheMinute() = runBlocking {
        val store = context.container.settingsStore
        store.saveTunnel(TunnelSettings(tunnelFile(), "home", enabled = true))
        val backend = FakeBackend()
        val access = RemoteAccess(timed, store, backend, FakeRoute(Reach.NOT_DIRECT), context.packageName)
        val reply = CountDownLatch(1)
        val requested = CountDownLatch(1)
        val bytes = jpegBytes()
        server.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requested.countDown()
                check(reply.await(10, TimeUnit.SECONDS))
                return MockResponse.Builder().body(Buffer().write(bytes)).build()
            }
        }
        try {
            access.foreground()
            timed.testScheduler.awaitIo("connected tunnel", 10_000) { access.routeReady }
            assertEquals(TunnelStatus.Connected, access.status)
            refreshOnForeground(context, access, timed)
            val jobs = manager.getWorkInfosByTagFlow(WidgetWorker::class.java.name)
            val queued = scope.async { jobs.first { it.isNotEmpty() }.single() }
            timed.testScheduler.awaitIo("widget work enqueued", 10_000) { queued.isCompleted }
            access.background()
            timed.elapse(59_000)
            WorkManagerTestInitHelper.getTestDriver(context)!!.setAllConstraintsMet(queued.await().id)
            assertTrue(requested.await(5, TimeUnit.SECONDS))
            timed.elapse(1_001)
            assertEquals(0, backend.downs.get())
            reply.countDown()
            withTimeout(10_000) { jobs.first { it.single().state.isFinished } }
            timed.testScheduler.awaitIo("tunnel released", 10_000) { backend.downs.get() == 1 }
        } finally {
            reply.countDown()
        }
    }

    @Test
    fun resizingUsesTheCachedPictureAndOnlySchedulesMissingPictures() = runBlocking {
        val updates = WidgetUpdates(context)
        updates.refresh(intArrayOf(1))
        repeat(3) { CameraWidget.prepare(context, intArrayOf(1), onlyMissing = true) }
        val jobs = manager.getWorkInfosByTagFlow(WidgetWorker::class.java.name)
        assertTrue(withinDeadline("scheduled widget jobs") { jobs.first() }.isEmpty())
        val cached = shadowOf(widgetManager).getViewFor(1)
        assertNotNull(cached.findViewById<ImageView>(R.id.widget_frame).drawable)
        assertTrue(cached.findViewById<TextView>(R.id.widget_status).text.startsWith("Updated"))
        assertEquals(1, server.server.requestCount)
        CameraWidget.prepare(context, intArrayOf(2), onlyMissing = true)
        assertEquals(WorkInfo.State.ENQUEUED, withinDeadline("scheduled widget jobs") { jobs.first() }.single().state)
    }

    @Test
    fun foregroundHandoffAndRefreshTapsShareOneConstrainedJobAndDeliverEveryPicture() = runBlocking {
        refreshOnForeground(context, null)
        val jobs = manager.getWorkInfosByTagFlow(WidgetWorker::class.java.name)
        val queued = withTimeout(5_000) { jobs.first { it.isNotEmpty() }.single() }
        CameraWidget.prepare(context, intArrayOf(1))
        CameraWidget.prepare(context, intArrayOf(1))
        assertEquals(queued.id, withinDeadline("scheduled widget jobs") { jobs.first() }.single().id)
        val network = requireNotNull(queued.constraints.requiredNetworkRequest)
        assertFalse(network.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
        assertFalse(network.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET))
        assertFalse(network.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN))
        assertEquals(0, server.server.requestCount)
        for (id in 1..2) {
            val view = shadowOf(widgetManager).getViewFor(id)
            assertNotNull(shadowOf(view.findViewById<ImageView>(R.id.widget_refresh)).onClickListener)
        }
        WorkManagerTestInitHelper.getTestDriver(context)!!.setAllConstraintsMet(queued.id)
        val done = withTimeout(10_000) { jobs.first { it.single().state.isFinished }.single() }
        assertEquals(WorkInfo.State.SUCCEEDED, done.state)
        assertEquals(2, server.server.requestCount)
        assertEquals(setOf("camera1", "camera2"), (1..2).map { server.server.nextRequest().url.pathSegments[1] }.toSet())
        for (id in 1..2) assertNotNull(shadowOf(widgetManager).getViewFor(id).findViewById<ImageView>(R.id.widget_frame).drawable)
    }
}
