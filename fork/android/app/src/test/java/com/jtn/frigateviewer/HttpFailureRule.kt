package com.jtn.frigateviewer

import java.io.IOException
import java.net.Inet6Address
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.Call
import okhttp3.Connection
import okhttp3.EventListener
import okhttp3.OkHttpClient
import org.junit.rules.TestWatcher
import org.junit.runner.Description

/** Attach the socket errors and routes already observed when an HTTP-dependent test fails. */
class HttpFailureRule : TestWatcher() {
    private val errors = CopyOnWriteArrayList<IOException>()
    private val routes = CopyOnWriteArrayList<String>()
    private val calls = AtomicInteger()

    fun observe(client: OkHttpClient): OkHttpClient = client.newBuilder().eventListenerFactory {
        val id = calls.incrementAndGet()
        object : EventListener() {
            override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
                routes.add("Call $id tried ${inetSocketAddress.fixtureAddress()}")
            }

            override fun connectionAcquired(call: Call, connection: Connection) {
                // Also fires when this call reuses an open connection.
                routes.add("Call $id acquired ${connection.route().socketAddress.fixtureAddress()}")
            }

            override fun callFailed(call: Call, ioe: IOException) {
                errors.add(ioe)
            }
        }
    }.build()

    override fun failed(e: Throwable, description: Description) {
        errors.forEach { if (it !== e) e.addSuppressed(it) }
        if (routes.isNotEmpty()) {
            val summary = routes.joinToString("\n", prefix = "HTTP routes observed during this test (diagnostic information):\n")
            e.addSuppressed(AssertionError(summary))
        }
    }

    private fun InetSocketAddress.fixtureAddress(): String {
        val ip = address?.takeIf { it.isLoopbackAddress } ?: return "<non-loopback or unresolved>"
        return if (ip is Inet6Address) "[${ip.hostAddress}]:$port" else "${ip.hostAddress}:$port"
    }
}
