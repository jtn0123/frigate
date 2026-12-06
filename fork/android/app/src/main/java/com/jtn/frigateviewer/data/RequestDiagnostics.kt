package com.jtn.frigateviewer.data

import com.jtn.frigateviewer.tunnel.redact
import java.util.logging.Logger

// The Android application installs its logcat sink at startup.
internal var requestWarning: (String) -> Unit = Logger.getLogger("FrigateRequest")::warning

internal fun reportRequestFailure(error: Exception, failure: Failure) {
    when {
        error is HttpException -> {
            // Only accept an encoded path from the request, never a full URL or server text.
            val path = error.path?.substringBefore('?')?.substringBefore('#')
                ?.takeIf { it.startsWith('/') && !it.startsWith("//") }
            val kind = if (failure == Failure.Forbidden) "Forbidden" else "Http"
            requestWarning(listOfNotNull(kind, "status=${error.code}", path?.let(::redact)).joinToString(" "))
        }
        failure == Failure.Other || failure == Failure.Offline -> {
            val types = error.causeChain().joinToString(" -> ") { it.javaClass.simpleName }
            requestWarning("$failure: $types")
        }
    }
}

internal fun Throwable.causeChain(): Sequence<Throwable> = generateSequence(this) { it.cause }.take(MAX_CAUSES)

private const val MAX_CAUSES = 8
