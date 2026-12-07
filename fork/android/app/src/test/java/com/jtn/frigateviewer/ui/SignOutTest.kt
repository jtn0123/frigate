package com.jtn.frigateviewer.ui

import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.viewModelScope
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.buildHttpClient
import javax.net.ssl.SSLPeerUnverifiedException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import mockwebserver3.junit4.MockWebServerRule
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Signing out asks first, since it is one tap at the bottom of Settings. */
@RunWith(RobolectricTestRunner::class)
class SignOutTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val serverRule = MockWebServerRule()

    @get:Rule val temp = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun show(): AppViewModel {
        val vm = compose.showApp(serverRule.server, temp.root, scope, settings = { it.copy(username = "admin", token = "jwt1") })
        compose.runOnIdle { vm.nav.tab = Tab.SETTINGS }
        return vm
    }

    @Test
    fun camerasRetriesBothReadsAfterCancellingSignOut() {
        val vm = compose.showApp(serverRule.server, temp.root, scope, settings = { it.copy(username = "admin", token = "jwt1") }) { req ->
            if (req.url.encodedPath == "/api/profile") json("""{"username":"admin","role":"admin"}""") else null
        }
        val rejected = Remote.Failed(Failure.CertificateRejected)
        val client = buildHttpClient(null, null).newBuilder().addInterceptor { throw SSLPeerUnverifiedException("hostname") }.build()
        val api = FrigateApi(client, serverRule.server.url("/").toString())
        compose.runOnIdle {
            vm.reviewStore.refresh(api)
            vm.viewModelScope.launch { vm.startup.update(vm.session!!.settings, rejected, null, foreground = true) }
        }
        compose.awaitMain { vm.cameras == rejected && vm.reviews == rejected }
        compose.onNodeWithText("Could not verify the server's certificate").assertExists()
        compose.onNodeWithText("Sign out").performScrollTo().performClick()
        compose.runOnIdle { assertNotNull(vm.session) }
        compose.onNodeWithText("Sign out?").assertExists()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Retry").performScrollTo().performClick()
        compose.awaitMain(what = "camera list and activity recovered") { vm.cameras is Remote.Ready && vm.reviews is Remote.Ready }
    }

    @Test
    fun cancelKeepsTheSession() {
        val vm = show()

        compose.onNodeWithText("Sign out").performScrollTo().performClick()
        compose.onNodeWithText("Sign out?").assertExists()
        compose.onNodeWithText(
            "Open screens close so you can connect again. Saved clips and pictures stay in your gallery.",
        ).assertExists()
        compose.onNodeWithText("Cancel").performClick()

        compose.onNodeWithText("Sign out?").assertDoesNotExist()
        compose.runOnIdle { assertNotNull(vm.session) }
    }

    @Test
    fun confirmingSignsOut() {
        val vm = show()

        compose.onNodeWithText("Sign out").performScrollTo().performClick()
        compose.runOnIdle { assertNotNull("Not on the first tap", vm.session) }
        // The dialog's button, not the row behind it.
        compose.onNode(hasText("Sign out") and hasAnyAncestor(isDialog())).performClick()

        compose.awaitMain { vm.session == null }
    }
}
