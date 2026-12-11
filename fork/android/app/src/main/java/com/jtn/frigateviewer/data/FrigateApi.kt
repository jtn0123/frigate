package com.jtn.frigateviewer.data

import com.jtn.frigateviewer.AppPattern
import java.io.IOException
import java.net.HttpURLConnection.HTTP_FORBIDDEN
import java.net.HttpURLConnection.HTTP_UNAUTHORIZED
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.CacheControl
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/**
 * How the app reads Frigate's replies, the live feed's included: a field it
 * does not know, a null where it has a default, or a value of the wrong kind
 * for a field with a default, takes the default rather than failing the reply.
 */
internal val frigateJson = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    coerceInputValues = true
}

/** The server no longer accepts this session (HTTP 401): it has to be signed in again. */
class AuthException(message: String) : IOException(message)

/**
 * The server answered [code], which is not a success. A 403 is one of these,
 * not an [AuthException]: Frigate sends it when this account may not see a
 * camera or do something, while the session itself stays good.
 */
class HttpException(val code: Int, message: String, val path: String? = null, val reason: String? = null) : IOException(message)

/** The JWT from a login and the name of the cookie Frigate delivered it in (`auth.cookie_name`). */
data class LoginToken(val cookieName: String, val token: String)

/** Thin client for the parts of the Frigate HTTP API this app uses. */
class FrigateApi(private val client: OkHttpClient, baseUrl: String) {

    val base: HttpUrl = normalizeBaseUrl(baseUrl).toHttpUrl()

    internal val json = frigateJson

    /**
     * Logs in and returns the JWT. Frigate only delivers it as a cookie named
     * by `auth.cookie_name`, which the app cannot read before signing in, and
     * a proxy in front may add cookies of its own. So `frigate_token` (the
     * default name) is taken if present, else a cookie holding a JWT, else the first.
     */
    suspend fun login(user: String, password: String): LoginToken {
        val body = buildJsonObject {
            put("user", user)
            put("password", password)
        }.toString().toRequestBody(JSON)
        val request = Request.Builder().url(url("api/login")).post(body).build()
        return call(request) { response ->
            val cookies = response.headers("Set-Cookie").mapNotNull { cookie ->
                val name = cookie.substringBefore(';').trim().substringBefore('=')
                cookieValue(cookie, name)?.let { LoginToken(name, it) }
            }
            cookies.firstOrNull { it.cookieName == ServerSettings.DEFAULT_TOKEN_COOKIE }
                ?: cookies.firstOrNull { it.token.isJwt() }
                ?: cookies.firstOrNull()
                ?: throw AppIOException(AppIssue.MISSING_LOGIN_TOKEN)
        }
    }

    /**
     * Ends the session on the server, so the token stops working now rather
     * than when it expires. Frigate answers with a redirect to its login page,
     * which is not followed.
     */
    suspend fun logout() = withContext(Dispatchers.IO) {
        client.newBuilder()
            .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
            .followRedirects(false)
            .callTimeout(LOGOUT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
            .newCall(Request.Builder().url(url("api/logout")).build())
            .execute()
            .close()
    }

    internal val feedClient: OkHttpClient by lazy {
        val targetPingMs = TimeUnit.SECONDS.toMillis(FEED_PING_INTERVAL_SECONDS).toInt()
        val targetReadMs = TimeUnit.SECONDS.toMillis(QUICK_READ_TIMEOUT_SECONDS).toInt()
        val needsPing = client.pingIntervalMillis !in 1..targetPingMs
        val needsRead = client.readTimeoutMillis !in 1..targetReadMs
        if (!needsPing && !needsRead) {
            client
        } else {
            client.newBuilder().apply {
                if (needsPing) pingInterval(FEED_PING_INTERVAL_SECONDS, TimeUnit.SECONDS)
                if (needsRead) readTimeout(QUICK_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            }.build()
        }
    }

    internal val quickClient: OkHttpClient by lazy {
        val targetMs = TimeUnit.SECONDS.toMillis(QUICK_READ_TIMEOUT_SECONDS).toInt()
        if (client.readTimeoutMillis in 1..targetMs) {
            client
        } else {
            client.newBuilder().readTimeout(QUICK_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS).build()
        }
    }

    suspend fun version(): String = getBody(url("api/version")) { it.trim() }

    suspend fun config(quickRead: Boolean = false): ServerConfig = try {
        getBody(url("api/fork/app/config"), quickRead = quickRead, parse = ::parseConfig)
    } catch (e: HttpException) {
        if (e.code != java.net.HttpURLConnection.HTTP_NOT_FOUND) throw e
        getBody(url("api/config"), quickRead = quickRead, parse = ::parseConfig)
    }

    suspend fun stats(): ServerStats = getBody(url("api/stats"), parse = ::parseStats)

    /** One JPEG frame of the camera's current view. */
    suspend fun latestFrame(camera: String, height: Int): ByteArray = snapshot(camera, height).bytes

    /** Frigate's live feed of reviews, motion and camera switches, on the same login as everything else. */
    fun feed(): Flow<FeedEvent> = eventFeed(feedClient, url("ws").toString())

    internal fun url(path: String): HttpUrl = base.newBuilder().addPathSegments(path).build()

    /**
     * Fetches [url] and hands its body to [parse] on the same IO thread, so
     * decoding a large reply never runs on the caller's dispatcher (often Main).
     */
    internal suspend fun <T> getBody(url: HttpUrl, quickRead: Boolean = false, parse: (String) -> T): T =
        call(Request.Builder().url(url).build(), quickRead = quickRead) { parse(it.body.string()) }

    /** The JSON at [url], decoded as [T] like [getBody]. */
    internal suspend inline fun <reified T> getJson(url: HttpUrl): T = getBody(url) { json.decodeFromString<T>(it) }

    /**
     * Runs [request] and hands a successful response to [read]. Cancelling the
     * caller cancels the call itself, so a timeout such as the widget's really
     * stops waiting for a slow server instead of blocking until OkHttp gives up.
     */
    internal suspend fun <T> call(request: Request, quickRead: Boolean = false, read: (Response) -> T): T = withContext(Dispatchers.IO) {
        val call = (if (quickRead) quickClient else client).newCall(request)
        suspendCancellableCoroutine { pending ->
            // Register before the blocking read starts, even when the IO dispatcher is busy.
            pending.invokeOnCancellation { call.cancel() }
            pending.resumeWith(
                runCatching {
                    call.execute().use { response ->
                        when {
                            response.code == HTTP_UNAUTHORIZED -> throw AuthException("Not authorized (HTTP ${response.code})")
                            response.code == HTTP_FORBIDDEN -> throw HttpException(response.code, NOT_ALLOWED, request.url.encodedPath)
                            !response.isSuccessful -> throw HttpException(
                                response.code,
                                "HTTP ${response.code} for ${request.url.encodedPath}",
                                request.url.encodedPath,
                                response.serverReason(),
                            )
                            else -> read(response)
                        }
                    }
                },
            )
        }
    }

    companion object {
        /** Initial page size for the daily review list. */
        const val REVIEW_LIMIT = 1000

        /** Signing out does not wait longer than this for the server. */
        private const val LOGOUT_TIMEOUT_SECONDS = 5L

        internal val JSON = "application/json".toMediaType()

        /** What a 403 means for a signed-in user. */
        const val NOT_ALLOWED = "Your account is not allowed to see or do this (HTTP 403)"

        /**
         * Accepts `host:port`, adds `http://` when no scheme is given, lowercases
         * the scheme (so `Https://` is checked as `https://`), and drops a trailing slash.
         */
        fun normalizeBaseUrl(input: String): String {
            val trimmed = input.trim().trimEnd('/')
            val withScheme = if ("://" in trimmed) {
                trimmed.substringBefore("://").lowercase() + "://" + trimmed.substringAfter("://")
            } else {
                "http://$trimmed"
            }
            return "$withScheme/"
        }

        /**
         * Reads cameras and go2rtc stream names from the full config, tolerating
         * fields older versions lack. Stream names come from here rather than
         * `/api/go2rtc/streams` because Frigate masks the credentials in this
         * copy, so camera passwords never reach the phone.
         */
        fun parseConfig(configJson: String): ServerConfig {
            val root = Json.parseToJsonElement(configJson).jsonObject
            return ServerConfig(
                cameras = parseCameras(root),
                objectAttributes = parseObjectAttributes(root),
                refreshSeconds = (root["refresh_time"] ?: root.obj("auth")?.get("refresh_time")).primitive()?.intOrNull,
                liveStreams = (root["stream_names"] as? kotlinx.serialization.json.JsonArray)
                    ?.mapNotNull { it.primitive()?.contentOrNull }?.toSet()
                    ?: root.obj("go2rtc")?.obj("streams")?.keys,
                semanticSearch = (root["semantic_search_enabled"] ?: root.obj("semantic_search")?.get("enabled"))
                    .primitive()?.booleanOrNull ?: false,
                cameraEnabled = parseCameraEnabled(root),
            )
        }

        private fun parseObjectAttributes(root: JsonObject): Set<String> {
            val models = (root["models"] as? kotlinx.serialization.json.JsonArray).orEmpty() + listOfNotNull(root.obj("model"))
            return models.filterIsInstance<JsonObject>().flatMap { model ->
                model["all_attributes"].names() + model.obj("attributes_map")?.values.orEmpty().flatMap { it.names() }
            }.toSet()
        }

        /** Each camera read on its own: one oddly shaped is skipped, or its odd fields defaulted, not the whole list. */
        private fun parseCameras(root: JsonObject): List<Camera> {
            val cameras = root.obj("cameras") ?: return emptyList()
            return cameras.mapNotNull { (name, element) ->
                val cam = element as? JsonObject ?: return@mapNotNull null
                val ui = cam.obj("ui")
                val detect = cam.obj("detect")
                val streams = cam.obj("live")?.obj("streams")
                    ?.mapNotNull { (label, value) -> value.primitive()?.contentOrNull?.let { label to it } }
                    ?.toMap()
                    .orEmpty()
                Camera(
                    name = name,
                    label = cam["friendly_name"].primitive()?.contentOrNull?.takeIf { it.isNotBlank() }
                        ?: name.replace('_', ' ').replaceFirstChar { it.uppercase() },
                    order = ui?.get("order").primitive()?.intOrNull ?: 0,
                    enabled = cam["enabled"].primitive()?.booleanOrNull ?: true,
                    liveStreams = streams,
                    width = detect?.get("width").primitive()?.intOrNull ?: 0,
                    height = detect?.get("height").primitive()?.intOrNull ?: 0,
                    onvif = cam["onvif_configured"].primitive()?.booleanOrNull
                        ?: !cam.obj("onvif")?.get("host").primitive()?.contentOrNull.isNullOrBlank(),
                ).takeIf { ui?.get("dashboard").primitive()?.booleanOrNull != false }
            }.sortedWith(compareBy({ it.order }, { it.label }))
        }

        /** Enabled flag for every camera object in `/api/config`, including `ui.dashboard: false` cameras. */
        private fun parseCameraEnabled(root: JsonObject): Map<String, Boolean> {
            val cameras = root.obj("cameras") ?: return emptyMap()
            return cameras.mapNotNull { (name, element) ->
                val cam = element as? JsonObject ?: return@mapNotNull null
                name to (cam["enabled"].primitive()?.booleanOrNull ?: true)
            }.toMap()
        }

        /**
         * The SHA-256 fingerprint of the certificate [baseUrl] presents, read
         * without trusting it, so the user can decide whether to.
         */
        suspend fun serverCertificate(baseUrl: String): String {
            // Trusting nothing, the handshake stops at the certificate, so nothing is sent.
            val pin = CertificatePin("")
            val failure = try {
                FrigateApi(buildHttpClient(null, pin), baseUrl).version()
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                e
            }
            return pin.seen ?: throw (failure ?: AppIOException(AppIssue.MISSING_CERTIFICATE))
        }

        private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

        private fun JsonElement?.primitive(): JsonPrimitive? = this as? JsonPrimitive

        /** Three base64url parts joined by dots, as a JWT is. */
        private fun String.isJwt(): Boolean = JWT.matches(this)

        private val JWT = AppPattern.JWT.regex
    }
}

/** Isolated from resource retries. The caller validates the route and identity before using a renewal. */
internal suspend fun Session.freshProfile(): Profile = suspendCancellableCoroutine { pending ->
    val request = Request.Builder().url(api.url("api/profile")).cacheControl(CacheControl.FORCE_NETWORK).build()
    val direct = client.newBuilder().dispatcher(PROFILE_DISPATCHER).followRedirects(false).followSslRedirects(false)
        .callTimeout(PROFILE_TIMEOUT_SECONDS, TimeUnit.SECONDS).build()
    val call = direct.newCall(request)
    pending.invokeOnCancellation { call.cancel() }
    call.enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) = pending.resumeWithException(e)

        override fun onResponse(call: Call, response: Response) {
            val result = runCatching {
                response.use {
                    when (it.code) {
                        HTTP_UNAUTHORIZED -> throw AuthException("Profile refused")
                        java.net.HttpURLConnection.HTTP_OK -> frigateJson.decodeFromString<Profile>(it.body.string())
                        else -> throw HttpException(it.code, "Profile unavailable", request.url.encodedPath)
                    }
                }
            }
            pending.resumeWith(result)
        }
    })
}

private const val PROFILE_TIMEOUT_SECONDS = 8L

// A full host queue of paused media calls must never block the verifier itself.
private val PROFILE_DISPATCHER = Dispatcher()
