package com.jtn.frigateviewer

import java.util.concurrent.atomic.AtomicInteger
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.QueueDispatcher
import mockwebserver3.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.rules.ExternalResource

private const val NO_REPLY_QUEUED = 599

/** Return an immediate error for an extra request and fail the test even if the caller handles that error. */
class QueuedServerRule : ExternalResource() {
    private val unexpected = AtomicInteger()
    private val noReply = MockResponse.Builder().code(NO_REPLY_QUEUED).body("No reply queued for this request").build()
    val server = MockWebServer().apply {
        dispatcher = object : QueueDispatcher() {
            // QueueDispatcher checks for an empty queue before taking its next response.
            @Synchronized
            override fun dispatch(request: RecordedRequest): MockResponse = super.dispatch(request).also {
                if (it === noReply) unexpected.incrementAndGet()
            }
        }.apply { setFailFast(noReply) }
    }

    override fun before() = server.start()

    override fun after() {
        server.close()
        assertEquals("Requests with no reply queued", 0, unexpected.get())
    }
}
