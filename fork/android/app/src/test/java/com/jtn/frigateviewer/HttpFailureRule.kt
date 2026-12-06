package com.jtn.frigateviewer

import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import org.junit.rules.TestWatcher
import org.junit.runner.Description

/** Keep the real socket exceptions when a session or paging assertion fails after a request. */
class HttpFailureRule : TestWatcher() {
    private val errors = CopyOnWriteArrayList<IOException>()

    fun observe(client: OkHttpClient): OkHttpClient = client.newBuilder().eventListener(object : EventListener() {
        override fun callFailed(call: Call, ioe: IOException) {
            errors.add(ioe)
        }
    }).build()

    override fun failed(e: Throwable, description: Description) {
        errors.forEach { if (it !== e) e.addSuppressed(it) }
    }
}
