package com.jtn.frigateviewer.ui

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.ReviewData
import com.jtn.frigateviewer.data.ReviewItem
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import mockwebserver3.junit4.MockWebServerRule
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class EventObjectsTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val server = MockWebServerRule()

    @Test
    fun leavingCancelsThePendingEventReadAndSkipsRemainingIds() {
        val cancelled = AtomicBoolean()
        val client = OkHttpClient.Builder().readTimeout(0, TimeUnit.SECONDS).eventListener(object : EventListener() {
            override fun canceled(call: Call) {
                if (call.request().url.encodedPath == "/api/events/one") cancelled.set(true)
            }
        }).build()
        val api = FrigateApi(client, server.server.url("/").toString())
        val shown = mutableStateOf(true)
        val release = CountDownLatch(1)
        server.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                release.await()
                return json("{}")
            }
        }
        val item =
            ReviewItem("review", "yard", 1.0, severity = "alert", thumbPath = "t", data = ReviewData(detections = listOf("one", "two")))
        try {
            compose.setContent { if (shown.value) eventObjects(api, item, null) }
            compose.awaitMain { server.server.requestCount == 1 }
            compose.runOnIdle { shown.value = false }
            compose.waitForIdle()
            compose.awaitMain(what = "cancellation of the first event read") { cancelled.get() }
            assertEquals(1, server.server.requestCount)
        } finally {
            release.countDown()
        }
    }
}
