package com.jtn.frigateviewer.tunnel

import android.content.Context
import android.net.DnsResolver
import android.net.InetAddresses
import android.net.Network
import android.os.Build
import android.os.CancellationSignal
import androidx.annotation.ChecksSdkIntAtLeast
import java.net.InetAddress
import java.net.UnknownHostException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.suspendCancellableCoroutine

/** A DNS lookup that can be cancelled at the network switch or at the probe deadline. */
internal suspend fun networkAddresses(network: Network?, host: String): Array<InetAddress> {
    // Match session lookup semantics, including search domains and Android multicast DNS.
    // Android's blocking resolver has no cancellation API. A late result cannot outlive the probe deadline.
    return suspendCancellableCoroutine { result ->
        kotlinx.coroutines.Dispatchers.IO.asExecutor().execute {
            try {
                result.resume(network?.getAllByName(host) ?: InetAddress.getAllByName(host))
            } catch (e: UnknownHostException) {
                result.resumeWithException(e)
            }
        }
    }
}

/**
 * The resolver for lookups that must skip Android's DNS cache. Android 17
 * deprecates the shared instance in favor of one made for a context; before
 * it, the shared instance is the only one, so [LegacyDnsResolver] keeps that call.
 */
internal fun createDnsResolver(context: Context): DnsResolver = dnsResolverFor(
    Build.VERSION.SDK_INT,
    perContext = { DnsResolver(context, context.mainLooper) },
    shared = LegacyDnsResolver::get,
)

/** Runs [perContext] on Android 17 and later and [shared] before it; [sdk] is the device's, or a test's. */
@ChecksSdkIntAtLeast(api = Build.VERSION_CODES.CINNAMON_BUN, lambda = 1)
internal fun <T> dnsResolverFor(sdk: Int, perContext: () -> T, shared: () -> T): T =
    if (sdk >= Build.VERSION_CODES.CINNAMON_BUN) perContext() else shared()

/** A cancellable lookup on [network] that asks its DNS servers again rather than Android's cache. */
internal suspend fun freshAddresses(resolver: DnsResolver, network: Network, host: String): Array<InetAddress> {
    if (InetAddresses.isNumericAddress(host)) return arrayOf(InetAddresses.parseNumericAddress(host))
    return suspendCancellableCoroutine { result ->
        val signal = CancellationSignal()
        result.invokeOnCancellation { signal.cancel() }
        resolver.query(
            network,
            host,
            DnsResolver.FLAG_NO_CACHE_LOOKUP,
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
