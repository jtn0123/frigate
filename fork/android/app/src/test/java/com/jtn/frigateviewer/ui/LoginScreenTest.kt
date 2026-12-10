package com.jtn.frigateviewer.ui

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.SavedStateHandle
import com.jtn.frigateviewer.awaitValue
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.SignOutReason
import com.jtn.frigateviewer.runMainLooper
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The sign-in form: its switch is one control, and an error goes away once the input changes. */
@RunWith(RobolectricTestRunner::class)
class LoginScreenTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val temp = TemporaryFolder()

    private val storeScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @After
    fun tearDown() {
        storeScope.cancel()
    }

    private fun viewModel() = AppViewModel(SavedStateHandle(), testSettingsStore(File(temp.root, "server.preferences_pb"), storeScope))

    private fun show(): AppViewModel {
        val vm = viewModel()
        compose.setContent { LoginScreen(vm) }
        return vm
    }

    private fun typed(label: String): Int =
        compose.onNodeWithText(label).fetchSemanticsNode().config[SemanticsProperties.EditableText].text.length

    @Test
    fun theLoginFormExplainsAConfirmedRefusalAfterRestart() {
        val store = testSettingsStore(File(temp.root, "reason.preferences_pb"), storeScope)
        runBlocking { store.clearSession(SignOutReason.SERVER_ENDED) }
        val vm = AppViewModel(SavedStateHandle(), store)
        compose.setContent { App(vm) }
        compose.awaitText("The server ended this session. Sign in again.")
        compose.onNodeWithText("Connect").assertExists()
    }

    @Test
    fun anUnsavedSessionExplainsThatSettingsAreTemporaryBelowTheStatusBarAndCutout() {
        compose.setContent { UnsavedSessionNotice(WindowInsets(left = 40, top = 90)) }
        val bounds = compose.onNodeWithText("changes to settings will be lost", substring = true).fetchSemanticsNode().boundsInRoot
        assertTrue(bounds.top >= 90)
        assertTrue(bounds.left >= 40)
    }

    @Test
    fun thePasswordIsNotKeptInSavedStateButTheRestIs() {
        val vm = viewModel()
        val restoration = StateRestorationTester(compose)
        restoration.setContent { LoginScreen(vm) }
        compose.onNodeWithText("Username (optional)").performTextReplacement("admin")
        compose.onNodeWithText("Password").performTextReplacement("secret")
        assertEquals(6, typed("Password"))

        restoration.emulateSavedInstanceStateRestore()

        compose.onNodeWithText("admin").assertExists()
        assertEquals("Saved state is written outside the encrypted settings", 0, typed("Password"))
    }

    @Test
    fun thePasswordToggleDescribesItsNextActionAndChangesTheDisplayedText() {
        show()
        val field = compose.onNodeWithText("Password")
        field.performTextReplacement("typo")
        fun displayed() = field.fetchSemanticsNode().config[SemanticsProperties.EditableText].text
        assertFalse(displayed() == "typo")
        compose.onNodeWithContentDescription("Show password").performClick()
        assertEquals("typo", displayed())
        compose.onNodeWithContentDescription("Hide password").performClick()
        assertFalse(displayed() == "typo")
        compose.onNodeWithContentDescription("Show password").assertExists()
    }

    @Test
    fun plainHttpToATailscaleAddressAsksFirst() {
        show()
        compose.onNodeWithText("Server address").performTextReplacement("http://100.101.102.103:5000")
        compose.onNodeWithText("Username (optional)").performTextReplacement("admin")
        compose.onNodeWithText("Password").performTextReplacement("secret")
        compose.onNodeWithText("Connect").performScrollTo().performClick()
        compose.waitUntil { compose.onAllNodes(hasTextContaining("used by Tailscale")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(hasTextContaining("100.101.102.103 is a shared address")).assertExists()

        compose.onNodeWithText("Cancel").performClick()

        compose.onNode(hasTextContaining("used by Tailscale")).assertDoesNotExist()
    }

    private val switch = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)

    @Test
    fun theSelfSignedSwitchIsOneControlNamedByItsLabel() {
        show()

        val toggle = compose.onNode(switch and hasTextContaining("Self-signed certificate"))
        toggle.assertIsOff()
        toggle.performClick()
        toggle.assertIsOn()
    }

    @Test
    fun anErrorClearsWhenTheAddressIsEdited() {
        show()
        compose.onNodeWithText("Server address").performTextReplacement("http://example.com:5000")
        compose.onNodeWithText("Username (optional)").performTextReplacement("admin")
        compose.onNodeWithText("Password").performTextReplacement("secret")
        compose.onNodeWithText("Connect").performScrollTo().performClick()
        compose.waitUntil { compose.onAllNodes(hasTextContaining("not a local address")).fetchSemanticsNodes().isNotEmpty() }

        compose.onNodeWithText("Server address").performTextReplacement("http://nvr.lan:5000")

        compose.onNode(hasTextContaining("not a local address")).assertDoesNotExist()
    }

    @Test
    fun passwordManagersFindTheUsernameAndPassword() {
        show()

        assertEquals(ContentType.Username, contentType("Username (optional)"))
        assertEquals(ContentType.Password, contentType("Password"))
    }

    private fun contentType(label: String) = compose.onNodeWithText(label).fetchSemanticsNode().config[SemanticsProperties.ContentType]

    @Test
    fun doneOnThePasswordConnectsAndTheErrorIsReadOut() {
        show()
        compose.onNodeWithText("Server address").performTextReplacement("http://example.com:5000")
        compose.onNodeWithText("Username (optional)").performTextReplacement("admin")
        compose.onNodeWithText("Password").performTextReplacement("secret")

        compose.onNodeWithText("Password").performImeAction()

        compose.waitUntil { compose.onAllNodes(hasTextContaining("not a local address")).fetchSemanticsNodes().isNotEmpty() }
        val error = compose.onNode(hasTextContaining("not a local address")).fetchSemanticsNode()
        assertEquals(LiveRegionMode.Polite, error.config[SemanticsProperties.LiveRegion])
    }

    @Test
    fun doneWithoutAnAddressDoesNothing() {
        val vm = show()
        compose.onNodeWithText("Server address").performTextReplacement("")

        compose.onNodeWithText("Password").performImeAction()

        compose.runOnIdle {
            assertFalse(vm.loggingIn)
            assertNull(vm.loginError)
        }
    }

    @Test
    fun introRecommendsAuthenticatedPortAndWarnsAboutNoLoginPort() {
        show()

        compose.onNode(hasTextContaining("Port 8971 with your Frigate login is recommended")).assertExists()
        compose.onNode(hasTextContaining("Port 5000 has no login: anyone on your network has full control")).assertExists()
    }

    @Test
    fun blankUsernameAsksForConfirmationAndCancelingSendsNothing() {
        MockWebServer().use { server ->
            server.start()
            show()
            compose.onNodeWithText("Server address").performTextReplacement(server.url("/").toString())
            compose.onNodeWithText("Connect").performScrollTo().performClick()

            compose.onNodeWithText("Connect without a login?").assertExists()
            compose.onNode(hasTextContaining("anyone on your network full control")).assertExists()
            assertEquals("Nothing sent before confirming", 0, server.requestCount)

            compose.onNodeWithText("Cancel").performClick()

            compose.onNodeWithText("Connect without a login?").assertDoesNotExist()
            assertEquals(0, server.requestCount)
        }
    }

    @Test
    fun connectingWithAUsernameDoesNotShowTheNoLoginConfirmation() {
        show()
        compose.onNodeWithText("Server address").performTextReplacement("http://100.101.102.103:5000")
        compose.onNodeWithText("Username (optional)").performTextReplacement("admin")
        compose.onNodeWithText("Password").performTextReplacement("secret")
        compose.onNodeWithText("Connect").performScrollTo().performClick()

        compose.onNodeWithText("Connect without a login?").assertDoesNotExist()
    }

    @Test
    fun acceptingBlankUsernameConnectsAndIsRememberedForThatServer() {
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
                    "/api/fork/app/config" -> json("""{"cameras": {}}""")
                    "/api/review" -> json("[]")
                    "/api/version" -> MockResponse.Builder().body("0.18.0").build()
                    else -> json("{}", code = 404)
                }
            }
            server.start()
            val url = server.url("/").toString()
            val store = testSettingsStore(File(temp.root, "nologin.preferences_pb"), storeScope)
            val vm = AppViewModel(SavedStateHandle(), store)
            var current by mutableStateOf(vm)
            compose.setContent { key(current) { LoginScreen(current) } }
            compose.awaitMain { vm.loaded }

            compose.onNodeWithText("Server address").performTextReplacement(url)
            compose.onNodeWithText("Connect").performScrollTo().performClick()
            compose.onNodeWithText("Connect without a login?").assertExists()

            compose.onNodeWithText("Connect anyway").performClick()

            compose.awaitMain { vm.session != null }
            assertTrue(FrigateApi.normalizeBaseUrl(url) in store.settings.awaitValue("saved settings").noLoginConfirmed)

            compose.runOnIdle { vm.logout() }
            compose.awaitMain { vm.session == null }
            store.settings.awaitValue("persisted sign-out", between = { runMainLooper() }) { it.signedOut }

            val restarted = AppViewModel(SavedStateHandle(), store)
            compose.runOnIdle { current = restarted }
            compose.awaitMain { restarted.loaded }

            compose.onNodeWithText("Server address").performTextReplacement(url)
            compose.onNodeWithText("Connect").performScrollTo().performClick()

            compose.onNodeWithText("Connect without a login?").assertDoesNotExist()
            compose.awaitMain { restarted.session != null }
        }
    }

    @Test
    fun anotherServerStillAsksForNoLoginConfirmation() {
        val store = testSettingsStore(File(temp.root, "other.preferences_pb"), storeScope)
        runBlocking {
            store.save(
                com.jtn.frigateviewer.data.ServerSettings(
                    baseUrl = "http://192.168.1.10:5000/",
                    signedOut = true,
                    noLoginConfirmed = setOf("http://192.168.1.10:5000/"),
                ),
            )
            store.clearSession()
        }
        val vm = AppViewModel(SavedStateHandle(), store)
        compose.setContent { LoginScreen(vm) }
        compose.awaitMain { vm.loaded }

        compose.onNodeWithText("Server address").performTextReplacement("http://192.168.1.20:5000")
        compose.onNodeWithText("Connect").performScrollTo().performClick()

        compose.onNodeWithText("Connect without a login?").assertExists()
    }

    @Test
    fun loginRateLimitShowsServerMessageAndFallsBackWithoutOne() {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse.Builder()
                    .code(429)
                    .addHeader("Content-Type", "application/json")
                    .body("""{"error":"Rate limit exceeded: 5 per 1 minute","message":"Rate limit exceeded: 5 per 1 minute"}""")
                    .build(),
            )
            server.enqueue(
                MockResponse.Builder()
                    .code(429)
                    .addHeader("Content-Type", "application/json")
                    .body("""{"error":"Rate limit exceeded: 5 per 1 minute"}""")
                    .build(),
            )
            server.start()
            val url = server.url("/").toString()
            val store = testSettingsStore(File(temp.root, "rate-limit.preferences_pb"), storeScope)
            val vm = AppViewModel(SavedStateHandle(), store)
            compose.setContent { LoginScreen(vm) }
            compose.awaitMain { vm.loaded }

            compose.onNodeWithText("Server address").performTextReplacement(url)
            compose.onNodeWithText("Username (optional)").performTextReplacement("admin")
            compose.onNodeWithText("Password").performTextReplacement("wrong")
            compose.onNodeWithText("Connect").performScrollTo().performClick()
            compose.awaitText("Sign in anyway")
            compose.onNodeWithText("Sign in anyway").performClick()
            compose.awaitText("Rate limit exceeded: 5 per 1 minute")

            compose.onNodeWithText("Connect").performScrollTo().performClick()
            compose.awaitText("Sign in anyway")
            compose.onNodeWithText("Sign in anyway").performClick()
            compose.awaitText("Too many attempts. Wait a moment and try again.")
        }
    }

    private fun hasTextContaining(text: String) = androidx.compose.ui.test.hasText(text, substring = true)
}
