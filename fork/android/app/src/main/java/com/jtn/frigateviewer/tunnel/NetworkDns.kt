package com.jtn.frigateviewer.tunnel

import android.net.DnsResolver
import android.net.InetAddresses
import android.net.Network
import android.os.CancellationSignal
import java.net.InetAddress
import java.net.UnknownHostException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine

/** A DNS lookup that can be cancelled at the network switch or at the probe deadline. */
internal suspend fun networkAddresses(network: Network?, host: String, fresh: Boolean = false): Array<InetAddress> {
    if (InetAddresses.isNumericAddress(host)) return arrayOf(InetAddresses.parseNumericAddress(host))
    return suspendCancellableCoroutine { result ->
        val signal = CancellationSignal()
        result.invokeOnCancellation { signal.cancel() }
        val flags = if (fresh) DnsResolver.FLAG_NO_CACHE_LOOKUP else DnsResolver.FLAG_EMPTY
        DnsResolver.getInstance().query(
            network,
            host,
            flags,
            Runnable::run,
            signal,
            object : DnsResolver.Callback<List<InetAddress>> {
                override fun onAnswer(answer: List<InetAddress>, rcode: Int) {
                    result.resume(answer.toTypedArray())
                }

                override fun onError(error: DnsResolver.DnsException) {
                    result.resumeWithException(UnknownHostException("DNS lookup failed (code ${error.code})"))
                }
            },
        )
    }
}
