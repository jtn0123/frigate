package com.jtn.frigateviewer.data

import android.annotation.SuppressLint
import java.io.IOException
import java.net.HttpURLConnection.HTTP_UNAUTHORIZED
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import okhttp3.ConnectionPool
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * The session's JWT for the Frigate server at [server]. It is sent as Frigate's
 * auth cookie rather than a Bearer header because Frigate only renews cookie
 * tokens: when one nears expiry the response carries a fresh cookie, which
 * replaces this one and is passed to [onRenewed] so it can be saved.
 */
class AuthToken(server: String, val cookieName: String, initial: String, private val onRenewed: (String) -> Unit = {}) {
    private val value = AtomicReference(initial)
    internal val origin = FrigateApi.normalizeBaseUrl(server).toHttpUrlOrNull()

    /**
     * Whether a request to [url] may carry the token: only one to the server
     * itself, with the same scheme, host and port. A redirect elsewhere, or
     * from https to plain http, does not get it.
     */
    internal fun belongsTo(url: HttpUrl): Boolean =
        url.scheme == origin?.scheme && url.host == origin.host && url.port == origin.port

    internal val cleartext get() = origin?.isHttps == false
    val current: String get() = value.get()

    internal fun renew(token: String) {
        if (token.isNotEmpty() && value.getAndSet(token) != token) onRenewed(token)
    }

    internal fun renewIfCurrent(original: String, replacement: String) {
        if (replacement != original && value.compareAndSet(original, replacement)) onRenewed(replacement)
    }

    /** Uses [token], renewed elsewhere (by the widget) and already saved, from now on. */
    internal fun adopt(token: String) {
        if (token.isNotEmpty()) value.set(token)
    }
}

/**
 * The value of cookie [name] in a `Set-Cookie` header, or null for another
 * cookie or a deletion, which Frigate sends as `name=""`.
 */
internal fun cookieValue(setCookie: String, name: String): String? {
    val pair = setCookie.substringBefore(';').trim()
    if (pair.substringBefore('=') != name) return null
    return pair.substringAfter('=', "").removeSurrounding("\"").takeIf { it.isNotEmpty() }
}

/**
 * The client every session's own is made from, so they all share one
 * connection pool, dispatcher and set of threads: a widget update, or the next
 * step of signing in, reuses an open connection, TLS handshake and all, rather
 * than starting cold.
 */
internal val baseHttpClient: OkHttpClient by lazy {
    OkHttpClient.Builder()
        .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        // The live feed and MSE video are WebSockets: without pings a connection that died
        // silently (a phone changing networks, a NAT dropping it) would look open for good.
        .pingInterval(PING_INTERVAL_SECONDS, TimeUnit.SECONDS)
        .addInterceptor { chain ->
            val request = chain.request()
            // Frigate's CSRF check only needs the header to be present.
            chain.proceed(if (request.method != "GET") request.newBuilder().header("X-CSRF-TOKEN", "1").build() else request)
        }
        .build()
}

/**
 * Builds a session's HTTP client, shared by its API, image loading and video
 * playback, so every request carries the same credentials. It is made from
 * [baseHttpClient], whose connections and threads it shares. A [pin] limits
 * TLS to one self-signed certificate; without one the system trust store applies.
 */
fun buildHttpClient(auth: AuthToken?, pin: CertificatePin?, routes: CleartextRoutes = CleartextRoutes.unavailable): OkHttpClient {
    val access = if (auth?.cleartext == true && auth.current.isNotEmpty()) {
        CleartextAccess(routes, requireNotNull(auth.origin).host, emptySet(), passwordLogin = false)
    } else {
        null
    }
    return buildSessionClient(auth, pin, access)
}

internal fun buildSessionClient(
    auth: AuthToken?,
    pin: CertificatePin?,
    access: CleartextAccess?,
    connectionPool: ConnectionPool? = null,
): OkHttpClient {
    val builder = baseHttpClient.newBuilder()
    if (connectionPool != null) builder.connectionPool(connectionPool)
    // OkHttp asks the cookie jar on each hop of a redirect, WebSockets included, so the token goes only where it belongs.
    if (auth != null) builder.cookieJar(TokenCookieJar(auth, access))
    access?.configure(builder)
    if (pin != null) builder.trustOnly(pin)
    return builder.build()
}

/** Gives [auth]'s cookie only to its server, and takes a renewed token only from it. */
private class TokenCookieJar(private val auth: AuthToken, private val access: CleartextAccess?) : CookieJar {
    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        val token = auth.current
        if (token.isEmpty() || !auth.belongsTo(url)) return emptyList()
        if (!url.isHttps) access?.path() ?: throw UntrustedNetwork()
        return listOf(Cookie.Builder().name(auth.cookieName).value(token).hostOnlyDomain(url.host).build())
    }

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        if ((!url.isHttps && auth.current.isEmpty()) || !auth.belongsTo(url)) return
        // OkHttp still owns the response here. Discard an untrusted renewal and let the
        // route interceptor recheck access with the response in hand so it can close it.
        if (!url.isHttps) {
            try {
                access?.path() ?: return
            } catch (_: UntrustedNetwork) {
                return
            }
        }
        cookies.firstNotNullOfOrNull { cookieValue("${it.name}=${it.value}", auth.cookieName) }?.let(auth::renew)
    }
}

/** How long a TCP connect or socket read (including TLS handshake and time to first byte) may wait. */
internal const val CONNECT_TIMEOUT_SECONDS = 8L
internal const val READ_TIMEOUT_SECONDS = 30L

/** How often an open WebSocket on the shared client (such as MSE live video) is pinged. */
internal const val PING_INTERVAL_SECONDS = 30L

/** Tighter ping and read bounds for the event feed and Cameras outage confirmation requests only. */
internal const val FEED_PING_INTERVAL_SECONDS = 5L
internal const val QUICK_READ_TIMEOUT_SECONDS = 10L

/** SHA-256 of the certificate, as colon-separated uppercase hex like browsers show it. */
fun certificateFingerprint(certificate: X509Certificate): String =
    MessageDigest.getInstance("SHA-256").digest(certificate.encoded).joinToString(":") { "%02X".format(it) }

/** The server presented a different certificate from the one the user accepted. */
class CertificateChangedException(val expected: String, val actual: String) :
    CertificateException("The server's certificate changed")

/**
 * The server presented a self-signed certificate, [actual], while none is
 * trusted for it yet, as after an install from before certificates were
 * pinned. The user has to see and accept it first.
 */
class CertificateUntrustedException(val actual: String) : CertificateException("The server's certificate is not trusted yet")

/**
 * The [CertificateChangedException] behind a failed connection, if that is why
 * it failed. OkHttp reports the last route it tried and attaches earlier
 * routes' failures as suppressed, so those are searched too.
 */
fun Throwable.certificateChange(): CertificateChangedException? = findCause(CertificateChangedException::class.java)

/** The [CertificateUntrustedException] behind a failed connection, found like [certificateChange]. */
fun Throwable.untrustedCertificate(): CertificateUntrustedException? = findCause(CertificateUntrustedException::class.java)

internal fun <T : Throwable> Throwable.findCause(type: Class<T>, depth: Int = 0): T? = when {
    type.isInstance(this) -> type.cast(this)
    depth > MAX_CAUSE_DEPTH -> null
    else -> (listOfNotNull(cause) + suppressed).firstNotNullOfOrNull { it.findCause(type, depth + 1) }
}

/** How deep [findCause] looks; causes do not nest further than this in practice. */
private const val MAX_CAUSE_DEPTH = 8

/**
 * Trust for a server with a self-signed certificate, such as Frigate's port
 * 8971: only the certificate with [fingerprint] is accepted. An empty
 * fingerprint trusts nothing: the certificate is never accepted unseen, and
 * the connection fails with [CertificateUntrustedException] so the user can be
 * shown it. [seen] is the last certificate presented, trusted or not.
 */
class CertificatePin(val fingerprint: String) {
    private val presented = AtomicReference<String?>()

    val seen: String? get() = presented.get()

    internal fun check(certificate: X509Certificate) {
        val actual = certificateFingerprint(certificate)
        presented.set(actual)
        when {
            fingerprint.isEmpty() -> throw CertificateUntrustedException(actual)
            !fingerprint.equals(actual, ignoreCase = true) -> throw CertificateChangedException(fingerprint, actual)
        }
    }
}

/**
 * Accepts exactly the pinned certificate. The hostname is not checked: a
 * self-signed certificate rarely names the address it is reached at, and the
 * pin already identifies the server more strictly than a hostname would.
 */
private fun OkHttpClient.Builder.trustOnly(pin: CertificatePin) {
    // A certificate being read to show the user records what it saw, so it gets its own.
    val trust = if (pin.fingerprint.isEmpty()) PinnedTrust(pin) else pinnedTrusts.getOrPut(pin.fingerprint.uppercase()) { PinnedTrust(pin) }
    sslSocketFactory(trust.socketFactory, trust.trustManager)
    hostnameVerifier(trust.hostnames)
}

/**
 * The TLS set-up trusting each pinned certificate, made once per certificate.
 * OkHttp reuses a pooled connection only for the same socket factory and
 * hostname verifier, so sessions trusting the same certificate share their
 * connections.
 */
private val pinnedTrusts = ConcurrentHashMap<String, PinnedTrust>()

@SuppressLint("CustomX509TrustManager")
private class PinnedTrust(pin: CertificatePin) {
    val trustManager = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) =
            throw CertificateException("Client certificates are not supported")

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            pin.check(chain?.firstOrNull() ?: throw CertificateException("The server sent no certificate"))
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    val socketFactory: SSLSocketFactory = SSLContext.getInstance("TLS").apply {
        init(null, arrayOf<TrustManager>(trustManager), SecureRandom())
    }.socketFactory

    val hostnames = HostnameVerifier { _, _ -> true }
}

/** Bounded categories only. Addresses, camera names, query strings and credentials never enter auth history. */
enum class AuthResource { API, REVIEW, FEED, SNAPSHOT, PLAYBACK, COMMAND }

internal fun Request.authResource(): AuthResource = when {
    method != "GET" -> AuthResource.COMMAND
    url.encodedPath.endsWith(".jpg") || url.encodedPath.endsWith(".webp") -> AuthResource.SNAPSHOT
    url.pathSegments.any { it in setOf("vod", "mse", "go2rtc") } -> AuthResource.PLAYBACK
    url.pathSegments.last() == "ws" -> AuthResource.FEED
    "review" in url.pathSegments -> AuthResource.REVIEW
    else -> AuthResource.API
}

/** Rejected resource even though the signed-in profile is valid. */
class ResourceRefused(val resource: AuthResource) : IOException(resource.name)

internal class RequestCancelled : IOException()
internal class SessionReconnecting : IOException()

/**
 * Installed only on the foreground session. The interceptor runs on the calling
 * transport's IO thread. The profile probe has an independent dispatcher.
 */
internal class ProtectedRequests(
    private val permitted: () -> Boolean,
    private val verify: (AuthResource, cancelled: () -> Boolean) -> Boolean,
    private val refused: (AuthResource) -> Unit,
    private val settledGeneration: () -> Long?,
    private val unreadyGeneration: () -> Long?,
    private val successful: (Long?) -> Unit,
) : Interceptor {
    // Pausing the screen can cancel its request during verification. Its newly
    // opened player or snapshot then consumes the same single retry.
    private val retrying = linkedSetOf<String>()
    private val confirmations = AtomicLong()

    fun reset() = synchronized(retrying) { retrying.clear() }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        requireConnected()
        val path = request.url.encodedPath
        val before = confirmations.get()
        val response = proceed(chain, request)
        if (response.code != HTTP_UNAUTHORIZED) {
            synchronized(retrying) { retrying.remove(path) }
            return response
        }
        response.close()
        val category = request.authResource()
        if (synchronized(retrying) { path in retrying }) reject(category)
        // A slower sibling may deliver its original 401 just after confirmation completed.
        val confirmed = before != confirmations.get() || verify(category) { chain.call().isCanceled() }
        if (!confirmed) throw if (chain.call().isCanceled()) RequestCancelled() else SessionReconnecting()
        confirmations.compareAndSet(before, before + 1)
        rememberRetry(path)
        if (request.method != "GET") reject(category)
        requireConnected()
        if (chain.call().isCanceled()) throw RequestCancelled()
        val retried = proceed(chain, request)
        if (retried.code == HTTP_UNAUTHORIZED) {
            retried.close()
            reject(category)
        }
        synchronized(retrying) { retrying.remove(path) }
        return retried
    }

    private fun proceed(chain: Interceptor.Chain, request: Request): Response {
        val started = settledGeneration()
        val generation = unreadyGeneration()
        val response = chain.proceed(request)
        if (response.code == HTTP_UNAUTHORIZED && started != null && started != settledGeneration()) {
            // A late refusal from the previous route must not challenge the current session.
            response.close()
            throw RequestCancelled()
        }
        if (response.isSuccessful) {
            // Only the configured origin receives the session cookie. A cached or redirected reply cannot confirm this route.
            val authenticated = response.priorResponse == null && response.networkResponse?.request?.header("Cookie") != null
            successful(generation.takeIf { authenticated })
        }
        return response
    }

    private fun rememberRetry(path: String) = synchronized(retrying) {
        if (retrying.size >= MAX_PATHS) retrying.remove(retrying.first())
        retrying.add(path)
    }

    private fun reject(category: AuthResource): Nothing {
        refused(category)
        throw ResourceRefused(category)
    }

    private fun requireConnected() {
        if (!permitted()) throw SessionReconnecting()
    }

    private companion object {
        const val MAX_PATHS = 64
    }
}
