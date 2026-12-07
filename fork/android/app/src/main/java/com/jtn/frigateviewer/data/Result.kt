package com.jtn.frigateviewer.data

import java.io.EOFException
import java.io.IOException
import java.net.HttpURLConnection.HTTP_FORBIDDEN
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Loading state for a remote list. */
sealed interface Remote<out T> {
    data object Loading : Remote<Nothing>
    data class Ready<T>(val value: T) : Remote<T>
    data class Failed(val failure: Failure) : Remote<Nothing>
}

fun <T, R> Remote<T>.map(transform: (T) -> R): Remote<R> = when (this) {
    Remote.Loading -> Remote.Loading
    is Remote.Ready -> Remote.Ready(transform(value))
    is Remote.Failed -> this
}

/** Why a request failed, so callers can tell the cases apart and the UI can say what happened. */
sealed interface Failure {
    /** The server no longer accepts the session's token (HTTP 401). */
    data object SessionExpired : Failure
    data class Refused(val resource: AuthResource) : Failure
    data object Reconnecting : Failure
    data object Cancelled : Failure

    /** The server's name could not be looked up. */
    data object ServerNotFound : Failure

    /** Nothing answered at the server's address. */
    data object Offline : Failure

    /** The server did not answer in time. */
    data object Timeout : Failure

    /** This account may not see or do this (HTTP 403); the session stays good. */
    data object Forbidden : Failure

    /** Another unsuccessful status [code], for the request to [path]. */
    data class Http(val code: Int, val path: String?, val reason: String? = null) : Failure

    /** The reply is not what Frigate sends, as after a server upgrade changed it. */
    data object BadResponse : Failure

    /** The address typed at sign-in is not one. */
    data object InvalidAddress : Failure

    /** The server's self-signed certificate differs from the one the user trusted. */
    data object CertificateChanged : Failure

    /** The server's self-signed certificate was never trusted, so the user has to see it first. */
    data object CertificateUntrusted : Failure

    /** The server failed certificate or hostname verification. */
    data object CertificateRejected : Failure

    data class Export(val issue: ExportIssue, val reason: String? = null) : Failure

    data object Other : Failure

    /** Whether the session cannot go on: the user has to sign in again. */
    val endsSession: Boolean get() = this == SessionExpired || this == CertificateChanged || this == CertificateUntrusted
}

/** Failures detected by the app while signing in or saving a file on the phone. */
enum class AppIssue : Failure { MISSING_LOGIN_TOKEN, MISSING_CERTIFICATE, MEDIA_CREATE, MEDIA_WRITE, MEDIA_PUBLISH }

internal class AppIOException(val issue: AppIssue, cause: Throwable? = null) : IOException(issue.name, cause)

/** The sign-in address cannot be parsed. */
class InvalidAddressException : IllegalArgumentException("Invalid server address")

/** What [e], thrown by a request, means. */
fun failureOf(e: Exception): Failure = foregroundFailure(e) ?: certificateFailure(e) ?: requestFailure(e)

private fun requestFailure(e: Exception): Failure = when (e) {
    is AuthException -> Failure.SessionExpired
    is UnknownHostException -> Failure.ServerNotFound
    is SocketTimeoutException -> Failure.Timeout
    is HttpException -> if (e.code == HTTP_FORBIDDEN) Failure.Forbidden else Failure.Http(e.code, e.path, e.reason)
    is AppIOException -> e.issue
    is ExportException -> e.failure
    is InvalidAddressException -> Failure.InvalidAddress
    // Includes SerializationException: a reply that is not what Frigate sends.
    is IllegalArgumentException -> Failure.BadResponse
    else -> if (e.isDroppedConnection()) Failure.Offline else Failure.Other
}.also { reportRequestFailure(e, it) }

// Android can report a reset during the handshake or a later read with only an SSLException.
private fun Throwable.isDroppedConnectionCause(): Boolean =
    this is SocketException || this is EOFException || this is ProtocolException || this is SSLException

private fun Exception.isDroppedConnection() = causeChain().any { it.isDroppedConnectionCause() }

/** HTTP status codes that indicate Frigate could not be reached through a proxy or gateway. */
internal val UNREACHABLE_HTTP_CODES = setOf(502, 503, 504)

/**
 * Whether [this] is a transport-level failure (DNS, timeout, or dropped connection) rather than
 * a certificate, auth, or application error. Pure: writes no diagnostics. Plain
 * [java.io.InterruptedIOException] is not matched, matching [requestFailure] (no call timeout).
 */
internal fun Throwable.isTransportFailure(): Boolean = !isCertificateProblem() &&
    causeChain().none { it is ResourceRefused || it is SessionReconnecting || it is RequestCancelled } &&
    causeChain().any { it is UnknownHostException || it is SocketTimeoutException || it.isDroppedConnectionCause() }

private fun foregroundFailure(e: Exception): Failure? = when (e) {
    is ResourceRefused -> Failure.Refused(e.resource)
    is SessionReconnecting -> Failure.Reconnecting
    is RequestCancelled -> Failure.Cancelled
    else -> null
}

/** Whether [this] came from a rejected, changed, or untrusted server certificate or hostname mismatch. */
internal fun Throwable.isCertificateProblem(): Boolean = certificateFailure(this) != null

/** The certificate problem [e] comes from, if it is one. */
private fun certificateFailure(e: Throwable): Failure? = when {
    e.certificateChange() != null -> Failure.CertificateChanged
    e.untrustedCertificate() != null -> Failure.CertificateUntrusted
    e.findCause(CertificateException::class.java) != null ||
        e.findCause(CertPathValidatorException::class.java) != null ||
        e.findCause(SSLPeerUnverifiedException::class.java) != null -> Failure.CertificateRejected
    else -> null
}

/**
 * Runs [block] as a [Remote], with a request's failure as [Remote.Failed].
 * Work cancelled meanwhile is not reported as failed: its caller is gone, and
 * a failure it saw must not end the session after it.
 */
suspend fun <T> remote(block: suspend () -> T): Remote<T> = try {
    Remote.Ready(block())
} catch (e: IOException) {
    currentCoroutineContext().ensureActive()
    Remote.Failed(failureOf(e))
} catch (e: IllegalArgumentException) {
    Remote.Failed(failureOf(e))
}
