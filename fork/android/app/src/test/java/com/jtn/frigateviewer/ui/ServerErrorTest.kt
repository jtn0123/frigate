package com.jtn.frigateviewer.ui

import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.failureOf
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.junit4.MockWebServerRule
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class ServerErrorTest {
    @get:Rule val serverRule = MockWebServerRule()

    private suspend fun failure(body: String, type: String = "application/json", code: Int = 400): Failure {
        val server = serverRule.server
        server.enqueue(MockResponse.Builder().code(code).addHeader("Content-Type", type).body(body).build())
        return readFailure()
    }

    private suspend fun readFailure(): Failure {
        val api = FrigateApi(OkHttpClient(), serverRule.server.url("/").toString())
        return try {
            api.version()
            error("Expected a failed request")
        } catch (e: java.io.IOException) {
            failureOf(e)
        }
    }

    @Test
    fun reasonsReachClipAndDeleteText() = runTest {
        val message = failure("""{"message":"  Queue\n\t full. ","detail":"ignored"}""", code = 503)
        assertEquals(Failure.Http(503, "/api/version", "Queue full."), message)
        assertEquals(UiText.Plain("Queue full."), message.clipMessage)
        val detail = failure("""{"message":false,"detail":"Export in progress"}""", "application/problem+json")
        assertEquals(UiText.Plain("Export in progress"), detail.deleteMessage())
    }

    @Test
    fun aChunkedResponseCannotSupplyAReasonBeyondTheReadLimit() = runTest {
        val body = okio.Buffer().writeUtf8(" ".repeat(4096) + """{"message":"Beyond the limit"}""")
        serverRule.server.enqueue(
            MockResponse.Builder().code(503).addHeader("Content-Type", "application/json").chunkedBody(body, 512).build(),
        )
        assertEquals(Failure.Http(503, "/api/version"), readFailure())
    }

    @Test
    fun oversizedMalformedOrUnsuitableResponsesFallBackToStatus() = runTest {
        val fallback = Failure.Http(400, "/api/version")
        assertEquals(fallback, failure("""{"message":"${"x".repeat(4096)}"}"""))
        assertEquals(fallback, failure("""{"message":"wrong type"}""", "text/plain"))
        assertEquals(fallback, failure("{"))
        assertEquals(fallback, failure("""{"message":" ","detail":[{"msg":"field error"}]}"""))
        assertEquals(fallback, failure("""{"message":"Cannot read /api/example"}"""))
        assertEquals(fallback, failure("""{"message":"Could not read /exports/private.mp4"}"""))
        assertEquals(UiText.Plain("x".repeat(200)), failure("""{"message":"${"x".repeat(201)}"}""").clipMessage)
        assertEquals(Failure.SessionExpired, failure("""{"detail":"private"}""", code = 401))
        assertEquals(Failure.Forbidden, failure("""{"detail":"private"}""", code = 403))
    }
}
