package com.jtn.frigateviewer

import mockwebserver3.MockResponse
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.runner.Description
import org.junit.runners.model.Statement

class HttpFailureRuleTest {
    @get:Rule val serverRule = queuedServerRule()

    @Test
    fun aFailedTestNamesTheRouteOfEachCallIncludingReusedConnections() {
        val server = serverRule.server
        val rule = HttpFailureRule()
        val failure = AssertionError("fixture assertion")
        val client = rule.observe(OkHttpClient())
        val request = Request.Builder().url(server.url("/sensitive-path?private=value")).build()
        val statement = object : Statement() {
            override fun evaluate() {
                server.enqueue(MockResponse.Builder().code(200).build())
                client.newCall(request).execute().use { assertEquals(200, it.code) }
                // The second call uses the same connection and exhausts the fixture queue.
                client.newCall(request).execute().use { assertEquals(599, it.code) }
                throw failure
            }
        }

        val error = assertThrows(AssertionError::class.java) { rule.apply(statement, Description.EMPTY).evaluate() }
        assertSame(failure, error)
        val address = "127.0.0.1:${server.port}"
        assertEquals("Call 1 tried $address\nCall 1 acquired $address\nCall 2 acquired $address", error.suppressed.single().message)
    }
}
