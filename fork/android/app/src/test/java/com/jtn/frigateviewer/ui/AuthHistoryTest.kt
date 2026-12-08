package com.jtn.frigateviewer.ui

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.tunnel.FakeBackend
import com.jtn.frigateviewer.tunnel.FakeRoute
import com.jtn.frigateviewer.tunnel.Reach
import com.jtn.frigateviewer.tunnel.RemoteAccess
import com.jtn.frigateviewer.tunnel.TunnelLog
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import mockwebserver3.junit4.MockWebServerRule
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Tests localized plain on-screen wording and raw-detail report copying for Settings > Sign-in history.
 */
@RunWith(RobolectricTestRunner::class)
class AuthHistoryTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val server = MockWebServerRule()

    @get:Rule val temp = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val resources get() = ApplicationProvider.getApplicationContext<Context>().resources

    @After
    fun tearDown() = scope.cancel()

    @Test
    fun allAuthEventCodesMapToLocalizedPlainWordingWithoutRawCodes() {
        for (code in SAMPLE_AUTH_CODES) {
            val plain = authEventText(code).resolve(resources)
            assertTrue("Expected non-blank plain wording for $code", plain.isNotBlank())
            assertFalse("On-screen text for $code must not contain underscores: $plain", '_' in plain)
            assertFalse("On-screen text for $code must not contain em dashes: $plain", '\u2014' in plain)
            assertFalse("On-screen text for $code must not echo raw code: $plain", code in plain)
        }
        assertEquals("App started", authEventText("COLD_START").resolve(resources))
        assertEquals("Session check answered", authEventText("PROFILE 200 DIRECT").resolve(resources))
        assertEquals("Checking sign-in after server refusal", authEventText("SNAPSHOT 401 HOME").resolve(resources))
        assertEquals("Session event", authEventText("UNKNOWN_CODE").resolve(resources))
        assertEquals(
            "Signed out: saved sign-in and tunnel could not be read",
            authEventText("SIGNED_OUT_TUNNEL_REIMPORT").resolve(resources),
        )
        assertEquals("Session check returned a server error", authEventText("PROFILE 503 TUNNEL").resolve(resources))
        assertEquals("Session check was rate limited", authEventText("PROFILE 429 DIRECT").resolve(resources))
        assertEquals("Session check returned an unexpected response", authEventText("PROFILE 404 DIRECT").resolve(resources))
        assertEquals("Session check got no usable answer", authEventText("PROFILE NO_VALID_RESPONSE UNAVAILABLE").resolve(resources))
    }

    @Test
    fun authHistoryReportIncludesRawCodesAndRedactsAddresses() {
        val log = TunnelLog(clock = { 1_700_000_000_000L })
        log.add("COLD_START")
        log.add("PROFILE 200 DIRECT")
        log.add("API 401 192.168.1.50")

        val report = authHistoryReport(
            entries = log.entries,
            about = listOf("App 0.8.0 (release)", "Android 16 (API 36), Test Phone"),
            resources = resources,
            now = 1_700_000_005_000L,
        )
        assertTrue("Header present", "Frigate sign-in history," in report)
        assertTrue("App version present", "App 0.8.0 (release)" in report)
        assertTrue("Raw COLD_START in report", "App started (COLD_START)" in report)
        assertTrue("Raw PROFILE 200 DIRECT in report", "Session check answered (PROFILE 200 DIRECT)" in report)
        assertFalse("Raw IPv4 redacted in report", "192.168.1.50" in report)
    }

    @Test
    fun settingsSignInHistoryShowsPlainWordingAndCopiesRawReport() {
        server.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
                "/api/fork/app/config" -> json("""{"cameras":{"driveway":{"friendly_name":"Driveway"}}}""")
                "/api/review" -> json("[]")
                "/api/version" -> json("0.18.3")
                "/api/profile" -> json("""{"username":"admin","role":"admin"}""")
                else -> json("{}")
            }
        }
        useDefaultNetwork(networkCapabilities(metered = false))
        val store = testSettingsStore(File(temp.root, "server.preferences_pb"), scope)
        runBlocking { store.save(ServerSettings(baseUrl = server.server.url("/").toString())) }
        val remote = RemoteAccess(scope, store, FakeBackend(), FakeRoute(Reach.DIRECT), "com.jtn.frigateviewer").also { it.start() }
        val vm = AppViewModel(SavedStateHandle(), store, remoteAccess = remote)
        scope.coroutineContext.job.invokeOnCompletion { vm.viewModelScope.cancel() }
        compose.setContent { Phone(false) { App(vm) } }
        compose.awaitMain(what = "initial camera load") { vm.cameras !is Remote.Loading }

        compose.runOnIdle {
            vm.authHistory.clear()
            vm.authHistory.add("COLD_START")
            vm.authHistory.add("FIRST_FOREGROUND")
            vm.authHistory.add("READ_READY")
            vm.authHistory.add("PROFILE 200 DIRECT")
            vm.nav.tab = Tab.SETTINGS
        }
        compose.awaitText("Sign-in history")
        compose.onNodeWithText("Sign-in history").performScrollTo().performClick()

        compose.awaitText("App started", substring = true)
        compose.onNodeWithText("App opened", substring = true).assertExists()
        compose.onNodeWithText("Saved sign-in loaded", substring = true).assertExists()
        compose.onNodeWithText("Session check answered", substring = true).assertExists()

        // Raw codes must not appear anywhere on screen.
        for (raw in listOf("COLD_START", "FIRST_FOREGROUND", "READ_READY", "PROFILE 200 DIRECT")) {
            compose.onNodeWithText(raw, substring = true).assertDoesNotExist()
        }

        // Copying the report places plain lines plus raw codes onto the clipboard.
        compose.onNodeWithText("Copy report").performClick()
        val clipboard = ApplicationProvider.getApplicationContext<Context>()
            .getSystemService(ClipboardManager::class.java)
        val copied = clipboard.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
        assertTrue("Copied report includes COLD_START: $copied", "COLD_START" in copied)
        assertTrue("Copied report includes FIRST_FOREGROUND: $copied", "FIRST_FOREGROUND" in copied)
        assertTrue("Copied report includes READ_READY: $copied", "READ_READY" in copied)
        assertTrue("Copied report includes PROFILE 200 DIRECT: $copied", "PROFILE 200 DIRECT" in copied)

        // Empty history shows a plain empty state and disables Copy report.
        compose.runOnIdle { vm.authHistory.clear() }
        compose.awaitText("No sign-in activity yet.")
        compose.onNodeWithText("Copy report").assertIsNotEnabled()
        compose.onNodeWithText("Done").performClick()
    }

    private companion object {
        val SAMPLE_AUTH_CODES = listOf(
            "COLD_START",
            "FIRST_FOREGROUND",
            "WARM_START",
            "READ_READY",
            "READ_TEMPORARY",
            "READ_UNREADABLE",
            "SIGNED_IN",
            "SIGNED_OUT_NONE",
            "SIGNED_OUT_EXPIRED",
            "SIGNED_OUT_SERVER_ENDED",
            "SIGNED_OUT_UNREADABLE",
            "SIGNED_OUT_CERTIFICATE_CHANGED",
            "SIGNED_OUT_CERTIFICATE_UNTRUSTED",
            "SIGNED_OUT_TUNNEL_REIMPORT",
            "RENEWAL_READY",
            "RENEWAL_TEMPORARY",
            "RENEWAL_UNREADABLE",
            "KEY_RESET_FAILED",
            "SAVE_FAILED",
            "CLEAR_RETRY",
            "TRANSITION_READY",
            "TRANSITION_CHECKING",
            "TRANSITION_VERIFYING",
            "TRANSITION_RECONNECT",
            "TRANSITION_REFUSED",
            "TRANSITION_STORAGE_RETRY",
            "KEEP_ALIVE_WRONG_ACCOUNT",
            "KEEP_ALIVE_ANONYMOUS",
            "PROFILE 200 DIRECT",
            "PROFILE 401 DIRECT",
            "PROFILE 403 HOME",
            "PROFILE 404 DIRECT",
            "PROFILE 429 DIRECT",
            "PROFILE 503 TUNNEL",
            "PROFILE NO_VALID_RESPONSE UNAVAILABLE",
            "PROFILE PENDING DIRECT",
            "PROFILE_VALID DIRECT",
            "PROFILE_REFUSED DIRECT",
            "PROFILE_UNTRUSTED_REFUSAL DIRECT",
            "PROFILE_ANONYMOUS DIRECT",
            "PROFILE_UNREACHED UNAVAILABLE",
            "PROFILE_STALE DIRECT",
            "PROFILE_WRONG_ACCOUNT DIRECT",
            "PROFILE_CERT_CHANGED DIRECT",
            "PROFILE_CERT_UNTRUSTED DIRECT",
            "API 401 DIRECT",
            "PLAYBACK 4401 TUNNEL",
            "SNAPSHOT 401 HOME",
            "API FOREGROUND DIRECT",
            "API BACKOFF UNAVAILABLE",
            "API ROUTE TUNNEL",
            "API ALERT DIRECT",
            "API RETRY DIRECT",
            "API OTHER DIRECT",
            "UNKNOWN_CODE",
            "PROFILE_UNKNOWN DIRECT",
        )
    }
}
