package com.jtn.frigateviewer

import mockwebserver3.MockResponse
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.Description
import org.junit.runners.model.Statement

class QueuedServerRuleTest {
    @Test
    fun consumingTheFallbackResponseStillFailsAtTeardown() {
        val rule = QueuedServerRule()
        val client = OkHttpClient()
        val statement = object : Statement() {
            override fun evaluate() {
                val request = Request.Builder().url(rule.server.url("/api/review?token=secret")).build()
                // An explicitly queued error with the same status is a legitimate fixture response.
                rule.server.enqueue(MockResponse.Builder().code(599).body("queued").build())
                client.newCall(request).execute().use { assertEquals("queued", it.body.string()) }
                client.newCall(request).execute().use {
                    assertEquals(599, it.code)
                    assertEquals("No reply queued for this request", it.body.string())
                }
            }
        }

        val error = assertThrows(AssertionError::class.java) { rule.apply(statement, Description.EMPTY).evaluate() }
        assertEquals("Requests with no reply queued expected:<[]> but was:<[GET /api/review]>", error.message)
    }
}
