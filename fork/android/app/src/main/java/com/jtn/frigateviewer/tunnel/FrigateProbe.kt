package com.jtn.frigateviewer.tunnel

import com.jtn.frigateviewer.data.CertificatePin
import com.jtn.frigateviewer.data.buildHttpClient
import com.jtn.frigateviewer.data.certificateChange
import com.jtn.frigateviewer.data.untrustedCertificate
import java.io.IOException
import java.net.HttpURLConnection.HTTP_UNAUTHORIZED
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.Request
import okhttp3.Response

/** Only the origin and its trust policy travel into a route check. */
data class ProbeTarget(val baseUrl: String, val fingerprint: String? = null)

enum class OriginAnswer { VERSION, SIGN_IN, UNREACHED }

/** The origin responded but cannot serve a trusted version. Its route is already in place. */
internal class OriginProblem(message: String) : IOException(message)

private const val LAST_HTTP_ERROR = 599
private val probeDispatcher = okhttp3.Dispatcher()

/** Each attempt uses a new socket on the chosen network and never follows redirects or sends cookies. */
internal suspend fun requestVersion(
    url: HttpUrl,
    fingerprint: String?,
    address: InetAddress,
    sockets: SocketFactory,
    budgetMs: Int,
): OriginAnswer {
    val client = buildHttpClient(null, fingerprint?.let(::CertificatePin)).newBuilder()
        .dispatcher(probeDispatcher)
        .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
        .socketFactory(sockets)
        .proxy(Proxy.NO_PROXY)
        .dns(object : Dns {
            override fun lookup(hostname: String) = listOf(address)
        })
        .followRedirects(false)
        .connectTimeout(budgetMs.toLong(), TimeUnit.MILLISECONDS)
        .callTimeout(budgetMs.toLong(), TimeUnit.MILLISECONDS)
        .build()
    val version = url.newBuilder().username("").password("").query(null).fragment(null).addPathSegments("api/version").build()
    val call = client.newCall(Request.Builder().url(version).build())
    return suspendCancellableCoroutine { result ->
        result.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                val untrusted = e.certificateChange() != null || e.untrustedCertificate() != null ||
                    e is javax.net.ssl.SSLHandshakeException || e is javax.net.ssl.SSLPeerUnverifiedException
                result.resumeWithException(if (untrusted) OriginProblem("TLS handshake or trust check failed") else e)
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    result.resume(response.use(::versionAnswer))
                } catch (e: IOException) {
                    result.resumeWithException(e)
                }
            }
        })
    }
}

private fun versionAnswer(response: Response): OriginAnswer = when {
    response.code == HTTP_UNAUTHORIZED -> OriginAnswer.SIGN_IN
    response.isSuccessful && response.hasVersion() -> OriginAnswer.VERSION
    response.code in java.net.HttpURLConnection.HTTP_BAD_REQUEST..LAST_HTTP_ERROR -> throw OriginProblem("HTTP ${response.code}")
    else -> throw IOException("Unexpected version response (HTTP ${response.code})")
}

private fun Response.hasVersion(): Boolean {
    val text = peekBody(MAX_VERSION_BYTES + 1).string()
    return text.length <= MAX_VERSION_BYTES && VERSION.matches(text.trim())
}

private val VERSION = Regex("""\d+\.\d+(?:[.\-+a-zA-Z0-9_]+)?""")
private const val MAX_VERSION_BYTES = 256L

internal suspend fun DirectRoute.probeTunnel(target: ProbeTarget, log: TunnelLog, elapsed: () -> Long, generation: Int): Probe =
    throughTunnel(target).also { log.add("Frigate probe: ${it.detail}, ${elapsed()} ms since setup, route $generation") }
