package com.jtn.frigateviewer.data

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** What signing in came to. Failures are thrown: [AuthException] for a refused login. */
sealed interface SignInResult {
    /** Signed in, with the settings to save and start a session from. */
    data class SignedIn(val settings: ServerSettings, val config: ServerConfig) : SignInResult

    /**
     * The server presented a self-signed certificate that is not trusted for
     * this address. Nothing was sent; sign in again with [fingerprint] once
     * the user trusts it. [changed] is set when another one was trusted before.
     */
    data class NeedsTrust(val fingerprint: String, val changed: Boolean) : SignInResult

    /**
     * The private or shared address would receive a password over HTTP.
     * Consent applies to the network seen when this prompt was prepared.
     */
    data class NeedsHttpConsent(val host: String, val networkKey: String, val kind: NetworkKind) : SignInResult
}

/**
 * Signs in to a Frigate server. For a self-signed server the certificate is
 * checked before the password is sent, and the one the user trusted is the
 * only one accepted afterwards. Login and config share a short-lived pool for
 * that attempt (one TLS handshake across both, evicted afterwards), while the
 * signed-in session opens its own connection in the shared pool.
 */
class SignIn internal constructor(
    private val apiFor: (Session) -> FrigateApi,
    private val routes: CleartextRoutes = CleartextRoutes.unavailable,
    private val certificateOf: suspend (baseUrl: String) -> String = FrigateApi::serverCertificate,
) {
    constructor(
        routes: CleartextRoutes = CleartextRoutes.unavailable,
        certificateOf: suspend (baseUrl: String) -> String = FrigateApi::serverCertificate,
    ) : this(Session::api, routes, certificateOf)

    /**
     * [previous] are the saved settings: their pin counts only for the same
     * address with self-signed on, and their preferences carry over.
     * [trustedFingerprint] is the certificate the user just accepted, and
     * [consentKey] that they agreed to send the password over plain HTTP to
     * a private or shared address.
     */
    suspend fun signIn(
        previous: ServerSettings,
        url: String,
        user: String,
        password: String,
        selfSignedCert: Boolean,
        trustedFingerprint: String? = null,
        consentKey: String? = null,
    ): SignInResult {
        val base = FrigateApi.normalizeBaseUrl(url)
        // The parsed scheme, not the text, so no spelling of it skips a check.
        val parsed = base.toHttpUrlOrNull() ?: throw InvalidAddressException()
        val network = loginNetwork(parsed, user)
        val known = previous.trustedNetworks.takeIf { previous.baseUrl == base && previous.username == user.trim() }.orEmpty()
        if (network != null && consentKey != network.networkKey && network.networkKey !in known) return network
        var pin = ""
        if (selfSignedCert && parsed.isHttps) {
            val saved = previous.pinFor(base)
            // None trusted yet: read it, sending nothing, for the user to decide on.
            pin = trustedFingerprint ?: saved ?: return SignInResult.NeedsTrust(certificateOf(base), changed = false)
        }
        return try {
            val networks = known + setOfNotNull(network?.networkKey?.takeUnless { it == OWN_TUNNEL })
            val probe = ServerSettings(baseUrl = base, selfSignedCert = selfSignedCert, certificatePin = pin, trustedNetworks = networks)
            signIn(previous, probe, user, password)
        } catch (e: IOException) {
            // The TLS handshake fails before anything is sent, the password included.
            val change = e.certificateChange() ?: throw e
            SignInResult.NeedsTrust(change.actual, changed = true)
        }
    }

    private suspend fun loginNetwork(url: okhttp3.HttpUrl, user: String): SignInResult.NeedsHttpConsent? {
        if (!requiresHttpConsent(url.isHttps, url.host, user)) return null
        val path = withContext(Dispatchers.IO) { routes.current(url.host) } ?: throw UntrustedNetwork()
        val key = if (path.ownTunnel) OWN_TUNNEL else path.fingerprint ?: throw UntrustedNetwork()
        return SignInResult.NeedsHttpConsent(url.host, key, if (path.ownTunnel) NetworkKind.VPN else path.kind)
    }

    private fun ServerSettings.pinFor(base: String) = certificatePin.takeIf { baseUrl == base && selfSignedCert && it.isNotEmpty() }

    /** Logs in to the server [probe] names, trusting the certificate it pins, and checks the result works. */
    private suspend fun signIn(previous: ServerSettings, probe: ServerSettings, user: String, password: String): SignInResult {
        // Each sign-in attempt uses its own short-lived pool so it cannot pick up a dead HTTP/2
        // connection from the shared pool and cannot linger if cancelled, while still reusing one
        // TLS handshake across login and config.
        val pool = ConnectionPool(1, SIGN_IN_POOL_KEEP_ALIVE_SECONDS, TimeUnit.SECONDS)
        return try {
            val login = if (user.isBlank()) {
                null
            } else {
                apiFor(Session(probe, probe.cleartextAccess(routes, passwordLogin = true), connectionPool = pool))
                    .login(user.trim(), password)
            }
            val settings = previous.copy(
                baseUrl = probe.baseUrl,
                username = user.trim(),
                token = login?.token.orEmpty(),
                tokenCookie = login?.cookieName ?: ServerSettings.DEFAULT_TOKEN_COOKIE,
                selfSignedCert = probe.selfSignedCert,
                certificatePin = probe.certificatePin,
                signedOut = false,
                trustedNetworks = probe.trustedNetworks,
                noLoginConfirmed = if (user.isBlank()) previous.noLoginConfirmed + probe.baseUrl else previous.noLoginConfirmed,
            )
            // Prove the credentials work before they are saved.
            SignInResult.SignedIn(
                settings,
                apiFor(Session(settings, settings.cleartextAccess(routes), connectionPool = pool)).config(),
            )
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { pool.evictAll() }
        }
    }

    private companion object {
        const val SIGN_IN_POOL_KEEP_ALIVE_SECONDS = 5L
    }
}

/**
 * HTTPS permits password login. Private and shared HTTP addresses require
 * explicit consent, and public HTTP addresses cannot receive a password.
 */
internal fun requiresHttpConsent(https: Boolean, host: String, user: String): Boolean {
    if (https || user.isBlank()) return false
    if (!isPrivateHost(host) && !isSharedAddress(host)) throw InsecureLoginException(host)
    return true
}

/** Signing in over plain HTTP to [host], which is not on a private network, would expose the password. */
class InsecureLoginException(val host: String) :
    Exception("$host is not a local address, so plain HTTP would send your password unencrypted. Use https:// instead.")

/**
 * Whether [host] is on a private network: a private, loopback or link-local
 * address, or a local name such as `nvr` or `frigate.local`. Names are judged
 * as written; nothing is looked up. Carrier-grade NAT addresses are not
 * counted (see [isSharedAddress]).
 */
fun isPrivateHost(host: String): Boolean {
    val name = host.lowercase().trimEnd('.')
    if (':' in name) {
        return name == "::1" || name.startsWith("fc") || name.startsWith("fd") || name.startsWith("fe80:")
    }
    ipv4(name)?.let { address -> return PRIVATE_IPV4.any { it.contains(address) } }
    return '.' !in name || LOCAL_SUFFIXES.any { name.endsWith(it) }
}

/**
 * Whether [host] is in the carrier-grade NAT range, 100.64.0.0/10. Tailscale
 * gives its devices these addresses, but so do mobile carriers for their
 * customers, so plain HTTP to one may or may not leave the user's own network.
 */
fun isSharedAddress(host: String): Boolean = ipv4(host.trimEnd('.'))?.let(SHARED_IPV4::contains) ?: false

internal const val OWN_TUNNEL = "own-tunnel"

private val LOCAL_SUFFIXES = listOf(".local", ".lan", ".home", ".home.arpa", ".internal", ".localdomain")

/** Private, loopback and link-local IPv4 networks. */
private val PRIVATE_IPV4 = listOf(
    "10.0.0.0/8",
    "127.0.0.0/8",
    "172.16.0.0/12",
    "192.168.0.0/16",
    "169.254.0.0/16",
).map(::ipv4Network)

/** Carrier-grade NAT, as used by Tailscale and by mobile carriers. */
private val SHARED_IPV4 = ipv4Network("100.64.0.0/10")

private fun ipv4Network(cidr: String): Ipv4Network {
    val (network, prefix) = cidr.split('/')
    return Ipv4Network(ipv4(network)!!, prefix.toInt())
}

private class Ipv4Network(private val network: Long, private val prefix: Int) {
    fun contains(address: Long) = address ushr (IPV4_BITS - prefix) == network ushr (IPV4_BITS - prefix)
}

/** [text] as a 32-bit number if it is a dotted IPv4 address. */
private fun ipv4(text: String): Long? {
    val parts = text.split('.')
    if (parts.size != IPV4_OCTETS) return null
    return parts.fold(0L) { address, part ->
        val octet = part.toIntOrNull()?.takeIf { it in 0..OCTET_MAX } ?: return null
        (address shl Byte.SIZE_BITS) or octet.toLong()
    }
}

private const val IPV4_BITS = 32
private const val IPV4_OCTETS = 4
private const val OCTET_MAX = 255
