package com.jtn.frigateviewer.ui

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.Remote
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ServerVersionNoticeTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun comparesReleaseSeriesIncludingForkBuilds() {
        for (version in listOf("0.18.0", "0.18.2-39064133f", "v0.18.12", "", "0.x.2", "0.19.2junk", "dev")) {
            assertNull(version, serverVersionWarning(version))
        }
        assertEquals(R.string.server_version_older, serverVersionWarning("0.9.99"))
        assertEquals(R.string.server_version_newer, serverVersionWarning(" 0.19.0-beta1 "))
        assertEquals(R.string.server_version_newer, serverVersionWarning("1.0.0"))
    }

    @Test
    fun dismissalSurvivesReopeningSettingsUntilTheClientChanges() {
        val client = mutableStateOf(OkHttpClient())
        val version = mutableStateOf<Remote<String>>(Remote.Loading)
        val open = mutableStateOf(true)
        compose.setContent { if (open.value) ServerVersionNotice(client.value, version.value) }
        compose.onNodeWithText("Dismiss").assertDoesNotExist()
        compose.runOnIdle { version.value = Remote.Ready("0.19.0") }
        compose.onNodeWithText("This server is newer", substring = true).assertExists()
        compose.onNodeWithText("Dismiss").performClick()
        compose.runOnIdle { open.value = false }
        compose.runOnIdle { open.value = true }
        compose.onNodeWithText("Dismiss").assertDoesNotExist()
        compose.runOnIdle {
            client.value = OkHttpClient()
            version.value = Remote.Ready("0.17.2")
        }
        compose.onNodeWithText("This server is older", substring = true).assertExists()
    }
}
