package com.jtn.frigateviewer.ui

import okhttp3.Call
import okhttp3.Request

/** Cancel even a preview waiting on its first response, without cancelling the session's other calls. */
internal class PreviewCalls(private val client: Call.Factory) : Call.Factory {
    private val calls = mutableListOf<Call>()
    private var closed = false

    @Synchronized
    override fun newCall(request: Request): Call = client.newCall(request).also {
        if (closed) it.cancel() else calls += it
    }

    @Synchronized
    fun close() {
        closed = true
        calls.forEach(Call::cancel)
        calls.clear()
    }
}
