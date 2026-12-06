package com.jtn.frigateviewer.ui

import com.jtn.frigateviewer.data.Camera
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.StartupGrid
import com.jtn.frigateviewer.data.pictureOwner
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StartupGridTest : ViewerSessionFixture() {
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
