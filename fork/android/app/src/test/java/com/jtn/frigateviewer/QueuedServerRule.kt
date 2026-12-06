package com.jtn.frigateviewer

import mockwebserver3.MockResponse
import mockwebserver3.QueueDispatcher
import mockwebserver3.junit4.MockWebServerRule

/** Reply immediately when a request arrives after the fixture's last queued response. */
fun queuedServerRule(): MockWebServerRule = MockWebServerRule().apply {
    (server.dispatcher as QueueDispatcher).setFailFast(MockResponse.Builder().code(599).build())
}
