package com.jtn.frigateviewer.data

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.OutputStream
import java.net.SocketException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

/** Saving clips to the media store: a save that does not finish leaves nothing behind. */
@RunWith(RobolectricTestRunner::class)
class MediaFilesTest {
    private lateinit var media: FakeMediaStore
    private val files = AndroidMediaFiles(ApplicationProvider.getApplicationContext())

    @Before
    fun setUp() {
        media = Robolectric.setupContentProvider(FakeMediaStore::class.java, MediaStore.AUTHORITY)
    }

    private fun failedSave(failure: Throwable): Throwable? = runCatching {
        runBlocking {
            files.saveVideo("clip.mp4") { out ->
                out.write(1)
                throw failure
            }
        }
    }.exceptionOrNull()

    @Test
    fun clearingTheCachesDeletesThumbnailsAndTheLastShare() {
        val cache = ApplicationProvider.getApplicationContext<Context>().cacheDir
        val thumbnail = File(cache, "image_cache/journal").apply {
            parentFile?.mkdirs()
            writeText("thumbnails")
        }
        runBlocking { files.shareable("snapshot.jpg", byteArrayOf(1, 2, 3)) }

        runBlocking { files.clearCaches() }

        assertFalse(thumbnail.exists())
        assertFalse(File(cache, "shared").exists())
    }

    @Test
    fun aPictureIsPendingInPicturesUntilAllItsJpegBytesAreWritten() {
        val uri = runBlocking { files.savePicture("frame.jpg") { it.write(byteArrayOf(1, 2, 3)) } }
        assertTrue(uri.startsWith(MediaStore.Images.Media.EXTERNAL_CONTENT_URI.toString()))
        assertEquals("Pictures/Frigate", media.values.getAsString(MediaStore.MediaColumns.RELATIVE_PATH))
        assertEquals("image/jpeg", media.values.getAsString(MediaStore.MediaColumns.MIME_TYPE))
        assertEquals("frame.jpg", media.values.getAsString(MediaStore.MediaColumns.DISPLAY_NAME))
        assertEquals(1, media.values.getAsInteger(MediaStore.MediaColumns.IS_PENDING))
        assertEquals(listOf(0), media.published)
        assertTrue(media.deleted.isEmpty())
    }

    @Test
    fun aFinishedSaveIsPublished() {
        val uri = runBlocking { files.saveVideo("clip.mp4") { it.write(byteArrayOf(1, 2, 3)) } }
        assertEquals(media.inserted.single().toString(), uri)
        assertTrue(media.deleted.isEmpty())
        assertEquals(listOf(0), media.published)
    }

    @Test
    fun concurrentDownloadsAndRelaunchReuseThePublishedUriUntilItsFileIsRemoved() = runBlocking {
        val key = "recorderA/exports/id"
        val name = "Gate.mp4"
        val writes = java.util.concurrent.atomic.AtomicInteger()
        val downloads = List(2) {
            async {
                files.saveExport(key, name) { out ->
                    writes.incrementAndGet()
                    out.write(1)
                }
            }
        }.awaitAll()
        assertEquals(1, writes.get())
        assertEquals(downloads.first(), downloads.last())
        val reopened = AndroidMediaFiles(ApplicationProvider.getApplicationContext())
        assertEquals(downloads.first(), reopened.savedExport(key))
        val second = reopened.saveExport("recorderB/exports/id", name) { it.write(2) }
        org.junit.Assert.assertNotEquals(downloads.first(), second)
        media.delete(Uri.parse(downloads.first()), null, null)
        org.junit.Assert.assertNull(reopened.savedExport(key))
        val replacement = reopened.saveExport(key, name) { it.write(3) }
        org.junit.Assert.assertNotEquals(downloads.first(), replacement)
    }

    @Test
    fun aTrashedOrInaccessibleVideoIsNoLongerOfferedForPlayback() = runBlocking {
        val key = "recorder/exports/removed"
        val uri = Uri.parse(files.saveExport(key, "clip.mp4") { it.write(1) })
        media.trashed += uri
        org.junit.Assert.assertNull(files.savedExport(key))
        media.trashed.clear()
        media.allowRead = false
        org.junit.Assert.assertNull(files.savedExport(key))
        media.allowRead = true
        media.invalidUri = true
        org.junit.Assert.assertNull(files.savedExport(key))
    }

    @Test
    fun exportChangesEmitsInitiallyAndWhenExternalVideosChange() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val emissions = mutableListOf<Unit>()
        val collecting = launch {
            files.exportChanges().take(2).toList(emissions)
        }
        withTimeout(5_000) {
            while (emissions.isEmpty()) kotlinx.coroutines.yield()
        }
        val videoUri = Uri.withAppendedPath(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "1")
        context.contentResolver.notifyChange(videoUri, null)
        withTimeout(5_000) { collecting.join() }
        assertEquals(2, emissions.size)
    }

    @Test
    fun pendingAndFailedWritesNeverAppearAsSavedCopies() = runBlocking {
        val key = "recorder/exports/partial"
        val result = runCatching {
            files.saveExport(key, "clip.mp4") {
                org.junit.Assert.assertNull(files.savedExport(key))
                throw IOException("connection lost")
            }
        }
        assertTrue(result.exceptionOrNull() is IOException)
        org.junit.Assert.assertNull(files.savedExport(key))
        val uri = files.saveExport(key, "clip.mp4") { it.write(1) }
        assertEquals(uri, files.savedExport(key))
    }

    @Test
    fun aRefusedInsertReportsThatTheFileCouldNotBeCreated() {
        media.allowInsert = false
        val result = runCatching { runBlocking { files.saveVideo("clip.mp4") { it.write(1) } } }
        assertEquals(AppIssue.MEDIA_CREATE, failureOf(result.exceptionOrNull() as Exception))
        assertTrue(media.inserted.isEmpty())
    }

    @Test
    fun aFileThatCannotBeOpenedForWritingIsRemoved() {
        media.allowOpen = false
        val result = runCatching { runBlocking { files.saveVideo("clip.mp4") { it.write(1) } } }
        assertEquals(AppIssue.MEDIA_WRITE, failureOf(result.exceptionOrNull() as Exception))
        assertEquals(media.inserted, media.deleted)
        assertTrue(media.published.isEmpty())
    }

    @Test
    fun failingToPublishAlsoRemovesThePendingEntry() {
        media.allowPublish = false
        val result = runCatching { runBlocking { files.saveVideo("clip.mp4") { it.write(1) } } }
        assertEquals(AppIssue.MEDIA_PUBLISH, failureOf(result.exceptionOrNull() as Exception))
        assertEquals(media.inserted, media.deleted)
        assertTrue(media.published.isEmpty())
    }

    @Test
    fun cancellationAfterWritingTheLastByteDiscardsTheVideo() {
        val result = runCatching {
            runBlocking {
                files.saveVideo("clip.mp4") {
                    it.write(1)
                    currentCoroutineContext().cancel()
                }
            }
        }
        assertTrue(result.exceptionOrNull() is CancellationException)
        assertEquals(1, media.inserted.size)
        assertEquals(media.inserted, media.deleted)
        assertTrue(media.published.isEmpty())
    }

    @Test
    fun aLocalWriteFailureTellsTheUserToCheckPhoneStorage() {
        val stream = MediaOutput(object : OutputStream() {
            override fun write(b: Int) = throw IOException("disk full")
        })
        val error = runCatching { stream.write(byteArrayOf(1)) }.exceptionOrNull() as AppIOException
        assertEquals(AppIssue.MEDIA_WRITE, failureOf(error))
    }

    @Test
    fun aFailedDownloadIsDeleted() {
        val error = failedSave(SocketException("dropped"))
        assertTrue(error is SocketException)
        assertEquals(Failure.Offline, failureOf(error as SocketException))
        assertEquals(media.inserted, media.deleted)
    }

    @Test
    fun aCancelledOrBrokenSaveIsDeletedToo() {
        assertTrue(failedSave(CancellationException("signed out")) is CancellationException)
        assertTrue(failedSave(IllegalStateException("bug")) is IllegalStateException)
        assertEquals(2, media.deleted.size)
        assertEquals(media.inserted, media.deleted)
        assertTrue("Nothing was published", media.published.isEmpty())
    }
}

/** Just enough of the media store for saving a video. */
class FakeMediaStore : ContentProvider() {
    lateinit var file: File
    lateinit var values: ContentValues
    var allowInsert = true
    var allowOpen = true
    var allowPublish = true
    val inserted = mutableListOf<Uri>()
    val deleted = mutableListOf<Uri>()
    val ready = mutableSetOf<Uri>()
    val trashed = mutableSetOf<Uri>()
    var allowRead = true
    var invalidUri = false

    /** The IS_PENDING value of each update. */
    val published = mutableListOf<Int>()

    override fun onCreate() = true

    override fun insert(uri: Uri, values: ContentValues?): Uri? {
        if (!allowInsert) return null
        return Uri.withAppendedPath(uri, "${inserted.size + 1}").also {
            this.values = ContentValues(values)
            inserted += it
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (!allowOpen) throw FileNotFoundException()
        file = File.createTempFile("video", ".mp4").apply { deleteOnExit() }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode))
    }

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
        deleted += uri
        return 1
    }

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int {
        if (!allowPublish) return 0
        ready += uri
        published += values?.getAsInteger(MediaStore.Video.Media.IS_PENDING) ?: -1
        return 1
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        if (!allowRead) throw SecurityException("Media access revoked")
        if (invalidUri) throw IllegalArgumentException("Unknown volume")
        return MatrixCursor(requireNotNull(projection)).apply {
            if (uri in inserted && uri !in deleted) {
                addRow(
                    projection.map { column ->
                        when (column) {
                            MediaStore.MediaColumns.IS_PENDING -> if (uri in ready) 0 else 1
                            MediaStore.MediaColumns.IS_TRASHED -> if (uri in trashed) 1 else 0
                            else -> error("Unknown column $column")
                        }
                    },
                )
            }
        }
    }

    override fun getType(uri: Uri): String = "video/mp4"
}
