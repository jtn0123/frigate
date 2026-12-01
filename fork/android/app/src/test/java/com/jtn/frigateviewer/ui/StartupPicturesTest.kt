package com.jtn.frigateviewer.ui

import android.graphics.Bitmap
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.Camera
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.StartupGrid
import com.jtn.frigateviewer.data.pictureOwner
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StartupPicturesTest {
    @get:Rule val temp = TemporaryFolder()
    private val scope = CoroutineScope(Dispatchers.IO + Job())
    private val store by lazy { testSettingsStore(File(temp.root, "settings.preferences_pb"), scope) }
    private val camera = Camera("../driveway", "Driveway", 1, true, emptyMap(), 16, 9)
    private val bitmap = Bitmap.createBitmap(1200, 600, Bitmap.Config.ARGB_8888)

    @After
    fun finish() = scope.cancel()

    @Test
    fun diskPictureIsSmallLabeledAndReplacedOnlyAfterTheLiveFrameArrives() = runBlocking {
        store.startup.directory = temp.newFolder()
        val saved = store.save(ServerSettings(baseUrl = "http://first"))
        store.startup.save(saved, StartupGrid(saved.pictureOwner, 1, listOf(camera)))
        val disk = requireNotNull(store.startup.pictures(saved))
        disk.save(camera.name, bitmap, 1, true)
        disk.save(camera.name, bitmap, 2, false)
        assertEquals(1, store.startup.directory!!.list()!!.size)
        val savedFrame = requireNotNull(disk.read(camera.name))
        val image = requireNotNull(decodeFrame(savedFrame.jpeg))
        assertEquals(400, image.width)
        assertEquals(200, image.height)

        val snapshots = Snapshots(clock = { 3 }).also { it.pictures = disk }
        val live = CompletableDeferred<PreviewFrame>()
        val started = CompletableDeferred<Unit>()
        val following = launch {
            snapshots.follow(camera.name, 5_000) {
                started.complete(Unit)
                live.await()
            }
        }
        started.await()
        assertEquals(uiText(R.string.preview_last_available), snapshots[camera.name].label)
        assertEquals(2L, snapshots[camera.name].takenAt)
        live.complete(PreviewFrame(savedFrame.jpeg, false))
        kotlinx.coroutines.withTimeout(5000) {
            while (snapshots[camera.name].cached) kotlinx.coroutines.yield()
        }
        assertNull(snapshots[camera.name].label)
        assertEquals(3L, snapshots[camera.name].takenAt)
        following.cancelAndJoin()
    }

    @Test
    fun changingRecorderOrUserOrSigningOutDeletesPicturesAndRejectsLateWrites() = runBlocking {
        val dir = temp.newFolder()
        store.startup.directory = dir
        var saved = store.save(ServerSettings(baseUrl = "http://first"))
        for (next in listOf(
            saved.copy(baseUrl = "http://second"),
            saved.copy(baseUrl = "http://second", username = "new", token = "test"),
            null,
        )) {
            store.update { it.copy(gridColumns = 2) }
            val grid = StartupGrid(saved.pictureOwner, 1, listOf(camera))
            store.startup.save(saved, grid)
            val disk = requireNotNull(store.startup.pictures(saved))
            disk.save(camera.name, bitmap, 1, false)
            assertNotNull(disk.read(camera.name))
            val replacement = if (next != null) {
                store.save(next.copy(gridColumns = 2))
            } else {
                assertTrue(store.clearSession(expected = saved))
                null
            }
            assertEquals(1, store.settings.first().gridColumns)
            disk.save(camera.name, bitmap, 2, false)
            store.startup.save(saved, grid)
            assertFalse(dir.exists())
            assertNull(store.startup.restore(saved))
            if (replacement != null) {
                assertNull(store.startup.restore(replacement))
                saved = replacement
            }
        }
    }
}
