package com.jtn.frigateviewer.ui

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.jtn.frigateviewer.awaitIo
import com.jtn.frigateviewer.data.Camera
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.Profile
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.ServerConfig
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.StartupGrid
import com.jtn.frigateviewer.data.pictureOwner
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StartupGridTest : ViewerSessionFixture() {
    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun retryBackoffResetsAfterSuccessAndStopsAtLifecycleBoundaries() = runTest {
        val owner = ServerSettings(generation = -1)
        val config = Remote.Ready(ServerConfig(emptyList(), null))
        val profile = Remote.Ready(Profile())
        var attempts = 0
        val startup = CameraStartup(store.startup, Snapshots()) { attempts++ }
        startup.begin(owner, null, backgroundScope)
        suspend fun success() = startup.update(owner, config, profile, foreground = true)
        suspend fun fail(foreground: Boolean = true) = startup.update(owner, Remote.Failed(Failure.Timeout), profile, foreground)
        fun advance(ms: Long) {
            testScheduler.advanceTimeBy(ms)
            testScheduler.runCurrent()
        }

        success()
        for ((index, wait) in listOf(5_000L, 10_000L, 20_000L, 30_000L, 30_000L).withIndex()) {
            fail()
            advance(wait - 1)
            assertEquals(index, attempts)
            advance(1)
            assertEquals(index + 1, attempts)
        }
        success()
        fail()
        advance(4_999)
        assertEquals(5, attempts)
        advance(1)
        assertEquals(6, attempts)

        fail()
        startup.cancelRetry()
        advance(60_000)
        fail(foreground = false)
        advance(60_000)
        fail()
        startup.end()
        advance(60_000)
        assertEquals(6, attempts)
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun timerIsQuietAndOnlyOneRefreshResumesAfterBackgrounding() {
        val dispatcher = StandardTestDispatcher()
        val clock = dispatcher.scheduler
        val config = "/api/fork/app/config"
        fun reads() = paths.count { it == config }
        runBlocking { store.save(ServerSettings(baseUrl = url())) }
        Dispatchers.setMain(dispatcher)
        val release = CountDownLatch(1)
        try {
            val vm = AppViewModel(SavedStateHandle(), store, elapsed = { clock.currentTime }, isMainThread = { false })
            viewModels += vm
            clock.awaitIo("confirmed list") { vm.startup.confirmed != null }
            vm.foreground(true)
            failing[config] = 503
            val manual = requireNotNull(vm.refreshCameras())
            assertTrue(vm.cameraStatus.refreshing)
            clock.awaitIo("failed user refresh") { manual.isCompleted }
            val stamp = requireNotNull(vm.cameraStatus.cachedAt)
            val beforeTimer = reads()
            hooks[config] = {
                check(release.await(10, TimeUnit.SECONDS))
                null
            }
            clock.advanceTimeBy(5_000)
            clock.awaitIo("timer request in flight") { reads() == beforeTimer + 1 }
            assertFalse(vm.cameraStatus.refreshing)
            assertEquals(stamp, vm.cameraStatus.cachedAt)
            vm.foreground(false)
            vm.foreground(true)
            clock.runCurrent()
            assertTrue(vm.startup.reading)
            release.countDown()
            // Let the timer finish and schedule the next retry before backgrounding.
            clock.awaitIo("timer response applied") { !vm.startup.reading }
            vm.foreground(false)
            clock.advanceTimeBy(60_000)
            clock.runCurrent()
            assertEquals(beforeTimer + 1, reads())
            vm.foreground(true)
            vm.foreground(true)
            clock.awaitIo("one resumed refresh completed") { reads() > beforeTimer + 1 && !vm.startup.reading }
            assertEquals(beforeTimer + 2, reads())
            failing.remove(config)
            clock.advanceTimeBy(30_000)
            clock.awaitIo("automatic recovery clears the notice") { vm.cameraStatus.cachedAt == null }
            failing[config] = 503
            val beforeLogout = requireNotNull(vm.refreshCameras())
            clock.awaitIo("pending retry before sign-out") { beforeLogout.isCompleted && vm.cameraStatus.cachedAt != null }
            val readsAtLogout = reads()
            vm.logout()
            clock.awaitIo("signed out") { vm.session == null }
            clock.advanceTimeBy(60_000)
            clock.runCurrent()
            assertEquals(readsAtLogout, reads())
        } finally {
            release.countDown()
            viewModels.forEach { it.viewModelScope.cancel() }
            clock.runCurrent()
            Dispatchers.setMain(main)
        }
    }

    @Test
    fun signedOutColdStartSweepsResidualFiles() {
        val directory = temp.newFolder()
        store.startup.frames.directory = directory
        File(directory, "orphan").writeText("old")
        val vm = viewModel()
        assertNull(runOnMain { vm.session })
        assertTrue(!directory.exists())
    }

    @Test
    fun anotherAccountsProfileClearsEvenARestoredGrid() {
        val saved = runBlocking { store.save(ServerSettings(baseUrl = url(), username = "viewer", token = "jwt")) }
        val old = Camera("front", "Front", 1, true, emptyMap(), 4, 3)
        runBlocking { store.startup.save(saved, StartupGrid(saved.pictureOwner, 1234, listOf(old))) }
        // The independent account response is decisive even when config is temporarily down.
        failing["/api/fork/app/config"] = 503
        bodies["/api/profile"] = """{"username":"different","role":"admin"}"""
        val vm = viewModel()
        await("refused camera list") { vm.cameras == Remote.Failed(Failure.Forbidden) }
        assertNull(runOnMain { vm.cameraStatus.cachedAt })
        assertNull(runOnMain { vm.startup.confirmed })
        assertNull(runBlocking { store.startup.restore(saved) })
    }

    @Test
    fun signingOutDuringAnOutageClearsTheRetainedGrid() {
        bodies["/api/fork/app/config"] = """{"cameras":{"front":{}}}"""
        val vm = readySession()
        val owner = runOnMain { requireNotNull(vm.session).settings }
        failing["/api/fork/app/config"] = 503
        val refresh = runOnMain { requireNotNull(vm.refreshCameras()) }
        runBlocking { refresh.join() }
        assertEquals("front", runOnMain { vm.startup.confirmed?.single()?.name })
        assertTrue(runOnMain { vm.cameraStatus.cachedAt != null })
        runOnMain { vm.logout() }
        await("signed out") { vm.session == null }
        assertNull(runOnMain { vm.cameraByName("front") })
        assertNull(runOnMain { vm.startup.confirmed })
        assertNull(runBlocking { store.startup.restore(owner) })
    }

    @Test
    fun savedGridAndColumnsAppearBeforeConfigAndOnlyAuthorizedFreshCamerasReplaceThem() {
        val saved = runBlocking { store.save(ServerSettings(baseUrl = url(), gridColumns = 2, username = "viewer", token = "jwt")) }
        val old = Camera("old", "Last visit", 1, true, emptyMap(), 4, 3)
        val grid = StartupGrid(saved.pictureOwner, 1234, listOf(old))
        runBlocking { store.startup.save(saved, grid) }

        val releaseConfig = CountDownLatch(1)
        hooks["/api/fork/app/config"] = {
            check(releaseConfig.await(10, TimeUnit.SECONDS))
            null
        }
        bodies["/api/fork/app/config"] = """{"cameras":{"new":{},"restricted":{}}}"""
        bodies["/api/profile"] = """{"username":"viewer","allowed_cameras":["new"]}"""
        val vm = viewModel()
        try {
            assertEquals(listOf(old), (runOnMain { vm.cameras } as Remote.Ready).value)
            assertEquals(2, runOnMain { vm.session?.settings?.gridColumns })
            assertEquals(1234L, runOnMain { vm.cameraStatus.cachedAt })
            assertNull(runOnMain { vm.startup.confirmed })
        } finally {
            releaseConfig.countDown()
        }
        await("fresh cameras") { vm.startup.confirmed?.singleOrNull()?.name == "new" }
        assertNull(runOnMain { vm.cameraStatus.cachedAt })
        assertEquals("new", runBlocking { store.startup.restore(saved) }?.cameras?.singleOrNull()?.name)
        assertTrue(runBlocking { store.clearSession() })
        assertNull(runBlocking { store.startup.restore(saved) })
    }
}
