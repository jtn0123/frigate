package com.jtn.frigateviewer

import java.util.concurrent.CopyOnWriteArrayList
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.QueueDispatcher
import mockwebserver3.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.rules.ExternalResource

private const val NO_REPLY_QUEUED = 599

/** Return an immediate error for an extra request and fail the test even if the caller handles that error. */
class QueuedServerRule : ExternalResource() {
    private val unexpected = CopyOnWriteArrayList<String>()
    private val noReply = MockResponse.Builder().code(NO_REPLY_QUEUED).body("No reply queued for this request").build()
    val server = MockWebServer().apply {
        dispatcher = object : QueueDispatcher() {
            // QueueDispatcher checks for an empty queue before taking its next response.
            @Synchronized
            override fun dispatch(request: RecordedRequest): MockResponse = super.dispatch(request).also {
                // Method and path only: the query can carry a token.
                if (it === noReply) unexpected += "${request.method} ${request.url.encodedPath}"
            }
        }.apply { setFailFast(noReply) }
    }

    override fun before() = server.start()

    override fun after() {
        server.close()
        assertEquals("Requests with no reply queued", emptyList<String>(), unexpected.toList())
    }
}
