package com.jtn.frigateviewer.ui

import android.content.Context
import android.graphics.Bitmap
import androidx.test.core.app.ApplicationProvider
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.Camera
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.SettingsStore
import com.jtn.frigateviewer.data.SignOutReason
import com.jtn.frigateviewer.data.StartupGrid
import com.jtn.frigateviewer.data.pictureOwner
import com.jtn.frigateviewer.withinDeadline
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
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
@OptIn(ExperimentalCoroutinesApi::class)
class StartupPicturesTest {
    @get:Rule val temp = TemporaryFolder()
    private val scope = CoroutineScope(Dispatchers.IO + Job())
    private val store by lazy { testSettingsStore(File(temp.root, "settings.preferences_pb"), scope) }
    private val camera = Camera("../driveway", "Driveway", 1, true, emptyMap(), 16, 9)
    private val bitmap = Bitmap.createBitmap(1200, 600, Bitmap.Config.ARGB_8888)

    @After
    fun finish() = scope.cancel()

    @Test
    fun writesAreThrottledPerCameraAndStopFlushesOnlyNewFrames() = runTest {
        var now = 0L
        val receipts = mutableListOf<Pair<String, Long>>()
        val writes = PreviewWrites(this, { now }) { name, _, time, _ -> receipts += name to time }
        for (frame in 0L..59L) {
            now = frame * 1_000
            writes.offer("front", bitmap, frame, false)
            writes.offer("back", bitmap, frame, false)
            runCurrent()
        }
        assertEquals(listOf("front" to 0L, "back" to 0L), receipts)
        now = 60_000
        writes.offer("front", bitmap, 60, false)
        assertEquals(2, receipts.size)
        runCurrent()
        writes.offer("front", bitmap, 61, false)
        writes.flush()
        writes.flush()
        runCurrent()
        assertEquals(listOf(0L, 60L, 61L), receipts.filter { it.first == "front" }.map { it.second })
        assertEquals(listOf(0L, 59L), receipts.filter { it.first == "back" }.map { it.second })
    }

    @Test
    fun slowDiskDoesNotQueuePollWritesAndStopFlushesTheLatestFrame() = runTest {
        val release = CompletableDeferred<Unit>()
        val receipts = mutableListOf<Long>()
        var now = 0L
        val writes = PreviewWrites(this, { now }) { _, _, time, _ ->
            release.await()
            receipts += time
        }
        writes.offer("front", bitmap, 1, false)
        runCurrent()
        now = 90_000
        writes.offer("front", bitmap, 2, false)
        release.complete(Unit)
        runCurrent()
        writes.offer("front", bitmap, 3, false)
        runCurrent()
        assertEquals(listOf(1L), receipts)
        writes.flush()
        writes.offer("front", bitmap, 4, false)
        writes.flush()
        runCurrent()
        assertEquals(listOf(1L, 3L, 4L), receipts)
    }

    @Test
    fun productionPicturesUseNoBackupStorageAndLockRetiresFramesWhileKeepingTheList() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val production = SettingsStore.create(context)
        val saved = production.save(ServerSettings(baseUrl = "http://first", gridColumns = 2))
        val grid = StartupGrid(saved.pictureOwner, 1, listOf(camera))
        production.startup.save(saved, grid)
        val disk = requireNotNull(production.startup.frames.pictures(saved))
        disk.save(camera.name, bitmap, 1, false)
        val directory = File(context.noBackupFilesDir, "startup-pictures")
        assertEquals(1, directory.list()!!.size)
        production.update { it.copy(appLock = true) }
        assertFalse(directory.exists())
        production.startup.save(saved, grid)
        disk.save(camera.name, bitmap, 2, false)
        val locked = withinDeadline("stored picture settings") { production.settings.first() }
        assertEquals(grid, production.startup.restore(locked))
        assertNull(production.startup.frames.pictures(locked))
        assertNull(disk.read(camera.name))
        assertFalse(directory.exists())
        production.update { it.copy(appLock = false) }
        disk.save(camera.name, bitmap, 3, false)
        assertNotNull(disk.read(camera.name))
        assertTrue(production.clearSession(SignOutReason.EXPIRED, saved))
        assertFalse(directory.exists())
        assertEquals(2, withinDeadline("stored picture settings") { production.settings.first() }.gridColumns)
        assertEquals(2, production.save(saved).gridColumns)
    }

    @Test
    fun diskPictureIsSmallLabeledAndReplacedOnlyAfterTheLiveFrameArrives() = runBlocking {
        store.startup.frames.directory = temp.newFolder()
        val saved = store.save(ServerSettings(baseUrl = "http://first"))
        store.startup.save(saved, StartupGrid(saved.pictureOwner, 1, listOf(camera)))
        val disk = requireNotNull(store.startup.frames.pictures(saved))
        disk.save(camera.name, bitmap, 1, true)
        disk.save(camera.name, bitmap, 2, false)
        assertEquals(1, store.startup.frames.directory!!.list()!!.size)
        val savedFrame = requireNotNull(disk.read(camera.name))
        val image = requireNotNull(decodeFrame(savedFrame.jpeg))
        assertEquals(400, image.width)
        assertEquals(200, image.height)

        val snapshots = Snapshots(clock = { 3 }).also { it.attach(disk, this) }
        val live = CompletableDeferred<PreviewFrame>()
        val started = CompletableDeferred<Unit>()
        val following = launch {
            snapshots.follow(camera.name, 5_000) {
                started.complete(Unit)
                live.await()
            }
        }
        try {
            withinDeadline("live frame request to start") { started.await() }
            assertEquals(uiText(R.string.preview_last_available), snapshots[camera.name].label)
            assertEquals(2L, snapshots[camera.name].takenAt)
            live.complete(PreviewFrame(savedFrame.jpeg, false))
            kotlinx.coroutines.withTimeout(5000) {
                while (snapshots[camera.name].cached) kotlinx.coroutines.yield()
            }
            assertNull(snapshots[camera.name].label)
            assertEquals(3L, snapshots[camera.name].takenAt)
        } finally {
            following.cancelAndJoin()
        }
    }

    @Test
    fun changingRecorderOrUserOrSigningOutDeletesPicturesAndRejectsLateWrites() = runBlocking {
        val dir = temp.newFolder()
        store.startup.frames.directory = dir
        var saved = store.save(ServerSettings(baseUrl = "http://first"))
        for (next in listOf(
            saved.copy(baseUrl = "http://second"),
            saved.copy(baseUrl = "http://second", username = "new", token = "test"),
            null,
        )) {
            store.update { it.copy(gridColumns = 2) }
            val grid = StartupGrid(saved.pictureOwner, 1, listOf(camera))
            store.startup.save(saved, grid)
            val disk = requireNotNull(store.startup.frames.pictures(saved))
            disk.save(camera.name, bitmap, 1, false)
            assertNotNull(disk.read(camera.name))
            val replacement = if (next != null) {
                store.save(next.copy(gridColumns = 2))
            } else {
                assertTrue(store.clearSession(expected = saved))
                null
            }
            assertEquals(
                if (replacement ==
                    null
                ) {
                    2
                } else {
                    1
                },
                withinDeadline("stored picture settings") { store.settings.first() }.gridColumns,
            )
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
