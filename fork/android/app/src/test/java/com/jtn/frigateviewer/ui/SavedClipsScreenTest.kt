package com.jtn.frigateviewer.ui

import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.jtn.frigateviewer.data.ExportInfo
import com.jtn.frigateviewer.data.MediaFiles
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import mockwebserver3.MockResponse
import mockwebserver3.junit4.MockWebServerRule
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SavedClipsScreenTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val server = MockWebServerRule()

    @get:Rule val temp = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val info = """{"id":"clip1","name":"Door opens","camera":"porch","date":10,"video_path":"/media/frigate/exports/door.mp4"}"""

    @Volatile private var pending = false
    private val deletes = CopyOnWriteArrayList<String>()
    private val saved = CopyOnWriteArrayList<String>()
    private val calls = CopyOnWriteArrayList<String>()
    private val media = object : MediaFiles {
        override suspend fun saveVideo(name: String, write: suspend (OutputStream) -> Unit): String {
            val out = ByteArrayOutputStream()
            write(out)
            saved += "$name: $out"
            return "content://media/video/3"
        }

        override suspend fun savePicture(name: String, write: suspend (OutputStream) -> Unit): String = error("Unexpected frame save")

        override suspend fun shareable(name: String, bytes: ByteArray): String = error("Not sharing a snapshot")
    }

    @After
    fun close() = scope.cancel()

    private fun open(role: String? = "admin", deleteCode: Int = 200): AppViewModel {
        val vm = compose.showApp(server.server, temp.root, scope, media = media) { request ->
            val path = request.url.encodedPath
            calls += path
            when (path) {
                "/api/profile" -> if (role != null) json("""{"role":"$role"}""") else json("{}", code = 503)
                "/api/exports" -> json(
                    when {
                        deletes.isNotEmpty() && deleteCode in setOf(200, 404) -> "[]"
                        pending -> "[" + info.dropLast(1) + ""","in_progress":true}]"""
                        else -> "[$info]"
                    },
                )
                "/api/exports/clip1" -> json(info)
                "/api/exports/delete" -> {
                    deletes += "${request.method} ${request.body?.utf8()}"
                    json("{}", code = deleteCode)
                }
                "/exports/door.mp4" -> MockResponse.Builder().body("MP4").build()
                else -> null
            }
        }
        compose.onNodeWithText("Settings").performClick()
        compose.onNodeWithText("Saved clips").performClick()
        compose.awaitText("Door opens")
        return vm
    }

    @Test
    fun listPlaysAnExportDownloadsAndSharesItThenConfirmsDeletion() {
        val vm = open()
        compose.onNodeWithText("Sorted by recording time").assertExists()
        compose.onNodeWithText("Ready").assertExists()
        compose.onNodeWithContentDescription("Play, Door opens").performClick()
        compose.awaitMain { vm.nav.overlays.last() == Overlay.SavedClips("clip1") && "/api/exports/clip1" in calls }
        compose.awaitMain { "/exports/door.mp4" in calls }
        compose.runOnIdle { vm.nav.back() }
        compose.awaitText("Door opens")
        compose.onNodeWithContentDescription("Download to phone, Door opens").performClick()
        compose.awaitText("Saved to Movies/Frigate in your gallery, where other apps with media access can see it.")
        assertEquals(listOf("Door opens.mp4: MP4"), saved)
        compose.onNodeWithContentDescription("Download to phone, Door opens").assertIsNotEnabled()
        compose.runOnIdle { vm.clips.download(vm.session!!.api, ExportInfo("clip1"), sharing = false) }
        compose.onNodeWithContentDescription("Share, Door opens").performClick()
        compose.runOnIdle { assertEquals(null, vm.clips.share) }
        assertEquals(1, saved.size)
        compose.onNodeWithContentDescription("Delete, Door opens").performClick()
        compose.onNodeWithText("Cancel").performClick()
        assertTrue(deletes.isEmpty())
        compose.onNodeWithContentDescription("Delete, Door opens").performClick()
        compose.onNodeWithText("Delete").performClick()
        compose.awaitText("No saved clips")
        assertEquals(listOf("""POST {"ids":["clip1"]}"""), deletes)
    }

    @Test
    fun sharingFromAnotherPhoneDownloadsTheExistingFileOnce() {
        val vm = open("viewer")
        compose.onNodeWithContentDescription("Save and share, Door opens").performClick()
        compose.awaitText("Saved to Movies/Frigate in your gallery, where other apps with media access can see it.")
        compose.runOnIdle { assertEquals(null, vm.clips.share) }
        assertEquals(listOf("Door opens.mp4: MP4"), saved)
        assertTrue(calls.none { it.startsWith("/api/export/") })
    }

    @Test
    fun aPendingClipPollsUntilItCanBePlayed() {
        pending = true
        open()
        compose.onNodeWithText("In progress").assertExists()
        compose.onNodeWithContentDescription("Play, Door opens").assertDoesNotExist()
        pending = false
        compose.mainClock.advanceTimeBy(2_000)
        compose.awaitText("Ready")
        compose.onNodeWithContentDescription("Play, Door opens").assertExists()
        assertTrue(calls.count { it == "/api/exports" } >= 2)
    }

    private fun confirmDelete() {
        compose.onNodeWithContentDescription("Delete, Door opens").performClick()
        compose.onNodeWithText("Delete").performClick()
    }

    @Test
    fun anUnavailableProfileLetsTheServerDecideDeletion() {
        val vm = open(role = null)
        compose.runOnIdle { assertEquals(null, vm.controls.adminRole) }
        confirmDelete()
        compose.awaitText("No saved clips")
        assertEquals(1, deletes.size)
    }

    @Test
    fun deletingAMissingClipExplainsAndRefreshesTheList() {
        open(deleteCode = 404)
        confirmDelete()
        compose.awaitText("This clip is no longer available.")
        compose.awaitText("No saved clips")
    }

    @Test
    fun deletingAClipInUseExplainsAndKeepsTheRow() {
        open(deleteCode = 400)
        confirmDelete()
        compose.awaitText("This clip is still in use. Try deleting it later.")
        compose.onNodeWithText("Door opens").assertExists()
    }

    @Test
    fun viewerGetsAPlainExplanationWithoutSendingADelete() {
        open("viewer")
        compose.onNodeWithContentDescription("Delete, Door opens").performClick()
        compose.awaitText("Only an administrator can delete saved clips.")
        assertTrue(deletes.isEmpty())
    }

    @Test
    fun serverPermissionChangesLeaveTheClipAndSessionInPlace() {
        open(deleteCode = 403)
        compose.onNodeWithContentDescription("Delete, Door opens").performClick()
        compose.onNodeWithText("Delete").performClick()
        compose.awaitText("Only an administrator can delete saved clips.")
        compose.onNodeWithText("Door opens").assertExists()
        assertEquals(1, deletes.size)
    }
}
