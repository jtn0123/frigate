package com.jtn.frigateviewer

import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.jtn.frigateviewer.data.SettingsStore
import com.jtn.frigateviewer.data.TokenCipher
import java.io.File
import java.net.HttpURLConnection.HTTP_NOT_FOUND
import java.net.HttpURLConnection.HTTP_UNAUTHORIZED
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import mockwebserver3.junit4.MockWebServerRule
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** Signs in through MainActivity with a fresh settings store and a server on device loopback. */
@RunWith(AndroidJUnit4::class)
class SignInDeviceTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as FrigateApp

    @get:Rule(order = 0)
    val folder = TemporaryFolder(app.cacheDir)

    @get:Rule(order = 1)
    val serverRule = MockWebServerRule()

    @get:Rule(order = 2)
    val session = object : ExternalResource() {
        private val original = app.container
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        override fun before() {
            fun preferences(name: String) = PreferenceDataStoreFactory.create(scope = scope) { File(folder.root, "$name.preferences_pb") }
            val settings = SettingsStore(preferences("settings"), TokenCipher.androidKeystore(), preferences("marker"))
            settings.routes = original.settingsStore.routes
            app.container = AppContainer(settings, mediaFiles = null, remoteAccess = { null })
        }

        override fun after() {
            app.container = original
            scope.cancel()
        }
    }

    @get:Rule(order = 3)
    val compose = createAndroidComposeRule<MainActivity>()

    @Test
    fun signingInShowsTheCameraFromTheAuthenticatedConfig() {
        serverRule.server.dispatcher = SignInServer

        awaitNode(hasText("Server address")).performTextReplacement(serverRule.server.url("/").toString())
        compose.onNodeWithText("Username (optional)").performTextReplacement("viewer")
        compose.onNodeWithText("Password").performTextReplacement("sample")
        compose.onNodeWithText("Connect").performScrollTo().performClick()
        awaitNode(hasText("Sign in anyway")).performClick()
        awaitNode(hasContentDescription("Front entrance", substring = true)).assertIsDisplayed()
    }

    private fun awaitNode(matcher: SemanticsMatcher) = compose.onNode(matcher).also {
        compose.waitUntil(SCREEN_MS) { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
    }

    private companion object {
        const val SCREEN_MS = 15_000L
    }
}

/** Only a successful password login can obtain the camera config. */
private object SignInServer : Dispatcher() {
    private const val COOKIE = "frigate_token=device-test"

    override fun dispatch(request: RecordedRequest): MockResponse {
        val path = request.url.encodedPath
        val response = MockResponse.Builder()
        return when {
            path == "/api/version" -> response.body("0.18.0").build()
            path == "/api/login" && request.method == "POST" -> login(request)
            request.headers["Cookie"] != COOKIE -> response.code(HTTP_UNAUTHORIZED).build()
            path == "/api/fork/app/config" -> response.body(
                """{"cameras":{"front_door":{"enabled":true,"friendly_name":"Front entrance","ui":{"dashboard":true}}}}""",
            ).build()
            path == "/api/profile" -> response.body(
                """{"username":"viewer","role":"viewer","allowed_cameras":["front_door"]}""",
            ).build()
            path == "/api/review" -> response.body("[]").build()
            else -> response.code(HTTP_NOT_FOUND).build()
        }
    }

    private fun login(request: RecordedRequest): MockResponse {
        val login = JSONObject(request.body?.utf8().orEmpty())
        val response = MockResponse.Builder()
        return if (login.optString("user") == "viewer" && login.optString("password") == "sample") {
            response.addHeader("Set-Cookie", "$COOKIE; Path=/; HttpOnly").build()
        } else {
            response.code(HTTP_UNAUTHORIZED).build()
        }
    }
}
