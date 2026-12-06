package com.jtn.frigateviewer.data

import com.jtn.frigateviewer.nextRequest
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.junit4.MockWebServerRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class ConfigEndpointTest {
    @get:Rule val serverRule = MockWebServerRule()
    private val server get() = serverRule.server
    private fun api() = FrigateApi(buildHttpClient(null, null), server.url("/").toString())

    @Test
    fun compactAndLegacyRepliesGiveTheSameConfiguration() = runTest {
        val compact = """{"cameras":{"cam":{"onvif_configured":true}},
            "stream_names":["alias"],"refresh_time":42,"semantic_search_enabled":true}"""
        val legacy = """{"cameras":{"cam":{"onvif":{"host":"example.test"}}},
            "go2rtc":{"streams":{"alias":[]}},"auth":{"refresh_time":42},"semantic_search":{"enabled":true}}"""
        server.enqueue(MockResponse.Builder().body(compact).build())
        server.enqueue(MockResponse.Builder().code(404).build())
        server.enqueue(MockResponse.Builder().body(legacy).build())
        val expected = FrigateApi.parseConfig(legacy)
        assertEquals(expected, api().config())
        assertEquals(expected, api().config())
        assertEquals(
            listOf("/api/fork/app/config", "/api/fork/app/config", "/api/config"),
            List(server.requestCount) { server.nextRequest().url.encodedPath },
        )
    }

    @Test
    fun serverFailureDoesNotRetryTheLegacyRoute() = runTest {
        server.enqueue(MockResponse.Builder().code(503).build())
        server.enqueue(MockResponse.Builder().body("{}").build())
        val failure = runCatching { api().config() }.exceptionOrNull()
        assertEquals(503, (failure as HttpException).code)
        assertEquals(1, server.requestCount)
    }
}
