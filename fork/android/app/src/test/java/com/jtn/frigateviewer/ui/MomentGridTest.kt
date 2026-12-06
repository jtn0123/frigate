package com.jtn.frigateviewer.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import coil3.ImageLoader
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import com.jtn.frigateviewer.data.Camera
import com.jtn.frigateviewer.data.FrigateApi
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@Config(qualifiers = "w411dp-h891dp")
@RunWith(RobolectricTestRunner::class)
class MomentGridTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun onlyVisibleTilesRequestFramesAndLeavingCancelsOutstandingCalls() {
        val started = CopyOnWriteArrayList<Call>()
        val release = CountDownLatch(1)
        val client = OkHttpClient.Builder().eventListener(object : EventListener() {
            override fun callStart(call: Call) {
                started += call
            }
        }).addInterceptor {
            release.await()
            throw IOException("Stopped")
        }.build()
        val loader = ImageLoader.Builder(ApplicationProvider.getApplicationContext())
            .components { add(OkHttpNetworkFetcherFactory(callFactory = { client })) }.diskCache(null).build()
        val api = FrigateApi(client, "http://camera.invalid")
        val cameras = List(100) { Camera("cam$it", "Camera $it", it, true, emptyMap(), 16, 9) }
        val open = mutableStateOf(true)
        try {
            compose.setContent {
                if (open.value) Box(Modifier.size(350.dp, 460.dp)) { MomentGrid(cameras, 123, api, loader) {} }
            }
            compose.awaitMain { started.size >= 3 }
            compose.onAllNodes(
                SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo),
                useUnmergedTree = true,
            ).fetchSemanticsNodes().let { assertTrue(it.isNotEmpty()) }
            val tile = compose.onNodeWithText("Camera 0").fetchSemanticsNode().config
            assertEquals(Role.Button, tile[SemanticsProperties.Role])
            assertEquals("Open Camera 0", tile[SemanticsActions.OnClick].label)
            compose.runOnIdle { open.value = false }
            // Wait for the removal to be applied, including disposal of the lazy grid's children.
            compose.onNodeWithText("Camera 0").assertDoesNotExist()
            compose.awaitMain { started.all { it.isCanceled() } }
            assertEquals(3, started.size)
            assertTrue(started.all { it.request().url.encodedPath.endsWith("/recordings/123.0/snapshot.jpg") })
        } finally {
            release.countDown()
            loader.shutdown()
        }
    }
}
