package com.jtn.frigateviewer.data

import com.jtn.frigateviewer.AppPattern
import java.io.IOException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Response

private const val MAX_ERROR_BYTES = 4096L
private const val MAX_REASON_LENGTH = 200
private val requestPath = AppPattern.REQUEST_PATH.regex
private val separators = AppPattern.SEPARATORS.regex

/** Only a short JSON reason is suitable for a screen or a clip notification. */
internal fun Response.serverReason(): String? {
    val subtype = body.contentType()?.subtype
    if (subtype != "json" && subtype?.endsWith("+json") != true) return null
    if (body.contentLength() > MAX_ERROR_BYTES) return null
    val fields = try {
        frigateJson.parseToJsonElement(peekBody(MAX_ERROR_BYTES).string()) as? JsonObject
    } catch (_: IOException) {
        null
    } catch (_: SerializationException) {
        null
    }
    return fields?.reason("message") ?: fields?.reason("detail")
}

private fun JsonObject.reason(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content?.displayReason()

internal fun String.displayReason(): String? {
    // Clip notifications can appear on a locked screen. Keep request URLs and paths out.
    if ("://" in this || "/api/" in this || requestPath.containsMatchIn(this)) return null
    return replace(separators, " ").trim().take(MAX_REASON_LENGTH).trimEnd().takeIf { it.isNotEmpty() }
}
