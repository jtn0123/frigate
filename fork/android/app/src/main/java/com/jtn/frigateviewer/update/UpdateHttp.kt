package com.jtn.frigateviewer.update

import com.jtn.frigateviewer.AppPattern
import com.jtn.frigateviewer.BuildConfig
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection.HTTP_FORBIDDEN
import java.net.HttpURLConnection.HTTP_NOT_FOUND
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okhttp3.CookieJar
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * Builds a dedicated OkHttp client for GitHub release checks and APK downloads.
 *
 * It never shares Frigate's session pool, cookies, CSRF/auth headers, custom
 * certificate pins, or WireGuard tunnel logic, relies solely on default system
 * TLS trust, and blocks HTTPS-to-HTTP redirects.
 */
fun createUpdateHttpClient(): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(HTTP_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    .readTimeout(HTTP_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    .cookieJar(CookieJar.NO_COOKIES)
    .followRedirects(true)
    .followSslRedirects(false)
    .build()

private const val HTTP_CONNECT_TIMEOUT_SECONDS = 15L
private const val HTTP_READ_TIMEOUT_SECONDS = 30L

/** Enforces scheme and host pinning on every network hop, including redirects. */
private class UpdateHostGuard(
    private val requireHttps: Boolean,
    private val allowedHosts: Set<String>,
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val url = chain.request().url
        if (requireHttps && !url.isHttps) {
            throw IOException("Rejected non-HTTPS update hop")
        }
        val host = url.host.lowercase()
        if (allowedHosts.isNotEmpty() && host !in allowedHosts) {
            throw IOException("Rejected untrusted update host: $host")
        }
        return chain.proceed(chain.request())
    }
}

/**
 * Fetches Android releases from GitHub and downloads APK assets using a separate
 * system-trust HTTP client with host pinning, HTTPS-only redirects, and bounded reads.
 */
class UpdateClient(
    baseClient: OkHttpClient = createUpdateHttpClient(),
    private val repo: String = BuildConfig.UPDATE_GITHUB_REPO,
    private val apiBaseUrl: String = BuildConfig.UPDATE_API_BASE_URL,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val userAgent: String = "FrigateViewer-Android/${BuildConfig.VERSION_NAME}",
    private val allowedAssetHosts: Set<String> = defaultAssetHosts(apiBaseUrl),
    private val maxReleasesBytes: Int = MAX_RELEASES_BODY_BYTES,
    private val maxManifestBytes: Int = MAX_MANIFEST_BODY_BYTES,
    private val maxApkBytes: Long = DEFAULT_MAX_APK_BYTES,
) {
    private val requireHttps: Boolean = apiBaseUrl.startsWith("https://", ignoreCase = true)
    private val allowedApiHosts: Set<String> = defaultApiHosts(apiBaseUrl)
    private val client: OkHttpClient = baseClient.newBuilder()
        .followRedirects(true)
        .followSslRedirects(false)
        .addNetworkInterceptor(UpdateHostGuard(requireHttps, allowedApiHosts + allowedAssetHosts))
        .build()

    suspend fun checkForUpdate(currentVersionCode: Int, deviceSdk: Int): UpdateCheckResult = withContext(io) {
        val releasesUrl = "${apiBaseUrl.trimEnd('/')}/repos/$repo/releases?per_page=$RELEASES_PER_PAGE"
        val body = when (val fetched = fetchText(releasesUrl, GITHUB_JSON_ACCEPT, maxReleasesBytes, allowedApiHosts)) {
            is FetchTextResult.Ok -> fetched.body
            is FetchTextResult.Failed -> return@withContext UpdateCheckResult.Failed(fetched.reason)
        }
        val releases = parseReleases(body) ?: return@withContext UpdateCheckResult.Failed(UpdateFailure.INVALID_RESPONSE)
        val candidates = releases
            .filter(::isEligibleRelease)
            .take(MAX_MANIFEST_CANDIDATES)
        selectBestCandidate(candidates, currentVersionCode, deviceSdk)
    }

    private suspend fun selectBestCandidate(
        candidates: List<GitHubRelease>,
        currentVersionCode: Int,
        deviceSdk: Int,
    ): UpdateCheckResult {
        var best: AvailableUpdate? = null
        var firstFailure: UpdateFailure? = null
        for (release in candidates) {
            currentCoroutineContext().ensureActive()
            when (val outcome = loadCandidate(release, currentVersionCode, deviceSdk)) {
                is CandidateOutcome.Match -> {
                    if (best == null || outcome.update.versionCode > best.versionCode) best = outcome.update
                }
                CandidateOutcome.NotApplicable -> Unit
                is CandidateOutcome.Failed -> {
                    // Stop the scan on a throttle, including when an earlier
                    // manifest failed for another reason.
                    if (outcome.reason == UpdateFailure.RATE_LIMITED) {
                        return UpdateCheckResult.Failed(outcome.reason)
                    }
                    if (firstFailure == null) firstFailure = outcome.reason
                }
            }
        }
        return when {
            best != null -> UpdateCheckResult.Available(best)
            firstFailure != null -> UpdateCheckResult.Failed(firstFailure)
            else -> UpdateCheckResult.UpToDate
        }
    }

    /**
     * Streams [update]'s APK into [destination], reporting byte progress via [onProgress].
     * A cancellation watcher calls `call.cancel()` immediately when the coroutine is
     * cancelled so a stalled connect or body read unblocks promptly, and deletes
     * [destination] on cancellation or error.
     */
    suspend fun downloadApk(
        update: AvailableUpdate,
        destination: File,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
    ): File = coroutineScope {
        validateDownloadTarget(update)
        withContext(io) {
            destination.parentFile?.mkdirs()
            if (destination.exists()) destination.delete()
        }
        val request = Request.Builder()
            .url(update.apkUrl)
            .header("User-Agent", userAgent)
            .get()
            .build()
        val call = client.newCall(request)
        var finished = false
        val cancelWatcher = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                if (!finished) call.cancel()
            }
        }
        try {
            withContext(io) { executeDownloadCall(call, update, destination, onProgress) }
            finished = true
            destination
        } catch (cancelled: CancellationException) {
            call.cancel()
            destination.delete()
            throw cancelled
        } catch (error: IOException) {
            destination.delete()
            currentCoroutineContext().ensureActive()
            throw error
        } finally {
            finished = true
            cancelWatcher.cancel()
        }
    }

    private fun validateDownloadTarget(update: AvailableUpdate) {
        if (!isAllowedUrl(update.apkUrl, allowedAssetHosts)) throw IOException("Rejected untrusted or non-HTTPS APK URL")
        if (update.apkSize > maxApkBytes) throw IOException("APK exceeds size limit")
    }

    private suspend fun executeDownloadCall(
        call: okhttp3.Call,
        update: AvailableUpdate,
        destination: File,
        onProgress: (Long, Long) -> Unit,
    ) {
        call.execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val body = response.body
            val contentLength = body.contentLength()
            if (contentLength > maxApkBytes) throw IOException("APK exceeds size limit")
            val total = contentLength.takeIf { it > 0L } ?: update.apkSize
            copyBody(body.byteStream(), destination, total, onProgress)
        }
    }

    private suspend fun copyBody(
        input: InputStream,
        destination: File,
        total: Long,
        onProgress: (Long, Long) -> Unit,
    ) {
        val buffer = ByteArray(DOWNLOAD_BUFFER_BYTES)
        var downloaded = 0L
        var lastReported = 0L
        onProgress(0L, total)
        input.use { stream ->
            destination.outputStream().use { out ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val read = stream.read(buffer)
                    if (read < 0) break
                    downloaded += read
                    if (downloaded > maxApkBytes) throw IOException("APK exceeds size limit")
                    out.write(buffer, 0, read)
                    if (downloaded - lastReported >= PROGRESS_STEP_BYTES || (total > 0L && downloaded >= total)) {
                        lastReported = downloaded
                        onProgress(downloaded, total)
                    }
                }
            }
        }
        onProgress(downloaded, total)
    }

    private fun loadCandidate(
        release: GitHubRelease,
        currentVersionCode: Int,
        deviceSdk: Int,
    ): CandidateOutcome {
        val manifestAsset = release.assets.firstOrNull { it.name == MANIFEST_ASSET_NAME }
            ?: return CandidateOutcome.NotApplicable
        if (manifestAsset.size > maxManifestBytes) {
            return CandidateOutcome.Failed(UpdateFailure.INVALID_RESPONSE)
        }
        return when (val fetched = fetchText(manifestAsset.browserDownloadUrl, "application/json", maxManifestBytes, allowedAssetHosts)) {
            is FetchTextResult.Failed -> CandidateOutcome.Failed(fetched.reason)
            is FetchTextResult.Ok -> {
                val manifest = parseManifest(fetched.body)
                if (manifest == null) {
                    CandidateOutcome.Failed(UpdateFailure.INVALID_RESPONSE)
                } else {
                    evaluateManifest(release, manifest, currentVersionCode, deviceSdk)
                }
            }
        }
    }

    private fun evaluateManifest(
        release: GitHubRelease,
        manifest: ReleaseManifest,
        currentVersionCode: Int,
        deviceSdk: Int,
    ): CandidateOutcome {
        val outcome: CandidateOutcome
        if (!isValidManifest(manifest)) {
            outcome = CandidateOutcome.Failed(UpdateFailure.INVALID_RESPONSE)
        } else if (manifest.versionCode <= currentVersionCode || manifest.minSdk > deviceSdk) {
            outcome = CandidateOutcome.NotApplicable
        } else {
            val apkAsset = release.assets.firstOrNull { it.name == manifest.apk }
            val validAsset = apkAsset != null && isAllowedUrl(apkAsset.browserDownloadUrl, allowedAssetHosts)
            outcome = if (!validAsset) {
                CandidateOutcome.Failed(UpdateFailure.INVALID_RESPONSE)
            } else {
                CandidateOutcome.Match(
                    AvailableUpdate(
                        tagName = release.tagName,
                        versionCode = manifest.versionCode,
                        versionName = manifest.versionName.trim(),
                        minSdk = manifest.minSdk,
                        apkName = manifest.apk,
                        apkUrl = apkAsset.browserDownloadUrl,
                        apkSize = apkAsset.size,
                        sha256 = manifest.sha256.lowercase(),
                        releaseNotes = sanitizeReleaseNotes(release.body),
                    ),
                )
            }
        }
        return outcome
    }

    private fun fetchText(
        url: String,
        accept: String,
        maxBytes: Int,
        allowedHosts: Set<String>,
    ): FetchTextResult {
        if (!isAllowedUrl(url, allowedHosts)) return FetchTextResult.Failed(UpdateFailure.INVALID_RESPONSE)
        val request = Request.Builder()
            .url(url)
            .header("Accept", accept)
            .header("User-Agent", userAgent)
            .get()
            .build()
        return try {
            client.newCall(request).execute().use { response ->
                when {
                    response.isSuccessful -> readBoundedResponse(response, maxBytes)
                    response.code == HTTP_FORBIDDEN || response.code == HTTP_TOO_MANY_REQUESTS ->
                        FetchTextResult.Failed(UpdateFailure.RATE_LIMITED)
                    response.code == HTTP_NOT_FOUND -> FetchTextResult.Failed(UpdateFailure.NOT_FOUND)
                    else -> FetchTextResult.Failed(UpdateFailure.INVALID_RESPONSE)
                }
            }
        } catch (_: IOException) {
            FetchTextResult.Failed(UpdateFailure.NETWORK)
        }
    }

    private fun readBoundedResponse(response: Response, maxBytes: Int): FetchTextResult {
        val contentLength = response.body.contentLength()
        if (contentLength > maxBytes) return FetchTextResult.Failed(UpdateFailure.INVALID_RESPONSE)
        val text = readBoundedUtf8(response.body.byteStream(), maxBytes)
        return if (text != null) FetchTextResult.Ok(text) else FetchTextResult.Failed(UpdateFailure.INVALID_RESPONSE)
    }

    private fun isAllowedUrl(url: String, allowedHosts: Set<String>): Boolean {
        val parsed = url.toHttpUrlOrNull() ?: return false
        val schemeOk = if (requireHttps) parsed.isHttps else (parsed.scheme == "http" || parsed.scheme == "https")
        val hostOk = allowedHosts.isEmpty() || parsed.host.lowercase() in allowedHosts
        return schemeOk && hostOk
    }

    private sealed interface FetchTextResult {
        data class Ok(val body: String) : FetchTextResult

        data class Failed(val reason: UpdateFailure) : FetchTextResult
    }

    private sealed interface CandidateOutcome {
        data class Match(val update: AvailableUpdate) : CandidateOutcome

        data object NotApplicable : CandidateOutcome

        data class Failed(val reason: UpdateFailure) : CandidateOutcome
    }

    companion object {
        const val GITHUB_API_BASE_URL = "https://api.github.com"
        const val TAG_PREFIX = "android-v"
        const val MANIFEST_ASSET_NAME = "release.json"
        const val MAX_RELEASE_NOTES_CHARS = 2_000
        const val MAX_RELEASES_BODY_BYTES = 2 * 1024 * 1024
        const val MAX_MANIFEST_BODY_BYTES = 64 * 1024
        const val DEFAULT_MAX_APK_BYTES = 256L * 1024L * 1024L

        /**
         * Hosts permitted for GitHub release assets: `github.com` hosts the initial
         * `browser_download_url`, which redirects to `release-assets.githubusercontent.com`
         * (verified against public GitHub release assets) or `objects.githubusercontent.com`.
         */
        val ALLOWED_ASSET_HOSTS: Set<String> = setOf(
            "github.com",
            "objects.githubusercontent.com",
            "release-assets.githubusercontent.com",
        )
        val ALLOWED_API_HOSTS: Set<String> = setOf("api.github.com")

        private const val GITHUB_JSON_ACCEPT = "application/vnd.github+json"
        private const val HTTP_TOO_MANY_REQUESTS = 429
        private const val RELEASES_PER_PAGE = 100
        private const val MAX_MANIFEST_CANDIDATES = 5
        private const val DOWNLOAD_BUFFER_BYTES = 8 * 1024
        private const val PROGRESS_STEP_BYTES = 64 * 1024L
        private const val RAW_NOTES_MULTIPLIER = 4

        private val json = Json { ignoreUnknownKeys = true }

        internal fun defaultApiHosts(apiBaseUrl: String): Set<String> {
            val host = apiBaseUrl.toHttpUrlOrNull()?.host?.lowercase() ?: return ALLOWED_API_HOSTS
            return setOf(host)
        }

        internal fun defaultAssetHosts(apiBaseUrl: String): Set<String> {
            val host = apiBaseUrl.toHttpUrlOrNull()?.host?.lowercase() ?: return ALLOWED_ASSET_HOSTS
            return if (host == "api.github.com") ALLOWED_ASSET_HOSTS else setOf(host)
        }

        internal fun readBoundedUtf8(input: InputStream, maxBytes: Int): String? {
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(DOWNLOAD_BUFFER_BYTES)
            var total = 0
            input.use { stream ->
                while (true) {
                    val read = stream.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > maxBytes) return null
                    out.write(buffer, 0, read)
                }
            }
            return out.toByteArray().decodeToString()
        }

        internal fun isEligibleRelease(release: GitHubRelease): Boolean =
            !release.draft &&
                !release.prerelease &&
                release.tagName.startsWith(TAG_PREFIX) &&
                release.assets.any { it.name == MANIFEST_ASSET_NAME && it.browserDownloadUrl.isNotBlank() }

        internal fun parseReleases(body: String): List<GitHubRelease>? = try {
            json.decodeFromString<List<GitHubRelease>>(body)
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }

        internal fun parseManifest(body: String): ReleaseManifest? = try {
            json.decodeFromString<ReleaseManifest>(body)
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }

        internal fun isValidManifest(manifest: ReleaseManifest): Boolean =
            manifest.versionCode > 0 &&
                manifest.versionName.isNotBlank() &&
                manifest.minSdk > 0 &&
                manifest.apk.isNotBlank() &&
                !manifest.apk.contains('/') &&
                !manifest.apk.contains('\\') &&
                !manifest.apk.contains("..") &&
                AppPattern.SHA256_HEX.regex.matches(manifest.sha256)

        /**
         * Reduces GitHub release notes to plain, bounded text. Raw input is bounded
         * before regex processing to avoid pathological input cost, HTML tags are
         * stripped, and markdown links are flattened to plain labels.
         */
        fun sanitizeReleaseNotes(raw: String?, maxChars: Int = MAX_RELEASE_NOTES_CHARS): String {
            if (raw.isNullOrBlank()) return ""
            val rawCap = maxChars * RAW_NOTES_MULTIPLIER
            val truncatedRaw = raw.length > rawCap
            val bounded = if (truncatedRaw) raw.take(rawCap) else raw
            val normalized = bounded
                .replace("\r\n", "\n")
                .replace('\r', '\n')
                .let { AppPattern.MARKDOWN_LINK.regex.replace(it) { match -> match.groupValues[1] } }
                .let { AppPattern.HTML_TAG.regex.replace(it, "") }
                .trim()
            return if (!truncatedRaw && normalized.length <= maxChars) {
                normalized
            } else {
                normalized.take(maxChars).trimEnd() + "…"
            }
        }
    }
}
