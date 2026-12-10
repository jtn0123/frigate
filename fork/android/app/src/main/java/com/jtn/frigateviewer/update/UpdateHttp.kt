package com.jtn.frigateviewer.update

import com.jtn.frigateviewer.AppPattern
import com.jtn.frigateviewer.BuildConfig
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection.HTTP_FORBIDDEN
import java.net.HttpURLConnection.HTTP_NOT_FOUND
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okhttp3.CookieJar
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Builds a dedicated OkHttp client for GitHub release checks and APK downloads.
 *
 * It never shares Frigate's session pool, cookies, CSRF/auth headers, custom
 * certificate pins, or WireGuard tunnel logic, and relies solely on default
 * system TLS trust.
 */
fun createUpdateHttpClient(): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(HTTP_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    .readTimeout(HTTP_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    .cookieJar(CookieJar.NO_COOKIES)
    .followRedirects(true)
    .followSslRedirects(true)
    .build()

private const val HTTP_CONNECT_TIMEOUT_SECONDS = 15L
private const val HTTP_READ_TIMEOUT_SECONDS = 30L

/**
 * Fetches Android releases from GitHub and downloads APK assets using a separate
 * system-trust HTTP client.
 */
class UpdateClient(
    private val client: OkHttpClient = createUpdateHttpClient(),
    private val repo: String = BuildConfig.UPDATE_GITHUB_REPO,
    private val apiBaseUrl: String = GITHUB_API_BASE_URL,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val userAgent: String = "FrigateViewer-Android/${BuildConfig.VERSION_NAME}",
) {
    private val requireHttps: Boolean = apiBaseUrl.startsWith("https://", ignoreCase = true)

    suspend fun checkForUpdate(currentVersionCode: Int, deviceSdk: Int): UpdateCheckResult = withContext(io) {
        val releasesUrl = "${apiBaseUrl.trimEnd('/')}/repos/$repo/releases?per_page=$RELEASES_PER_PAGE"
        val body = when (val fetched = fetchText(releasesUrl, accept = GITHUB_JSON_ACCEPT)) {
            is FetchTextResult.Ok -> fetched.body
            is FetchTextResult.Failed -> return@withContext UpdateCheckResult.Failed(fetched.reason)
        }
        val releases = parseReleases(body) ?: return@withContext UpdateCheckResult.Failed(UpdateFailure.INVALID_RESPONSE)
        val candidates = releases
            .filter(::isEligibleRelease)
            .take(MAX_MANIFEST_CANDIDATES)
        var best: AvailableUpdate? = null
        for (release in candidates) {
            currentCoroutineContext().ensureActive()
            val candidate = loadCandidate(release, currentVersionCode, deviceSdk)
            if (candidate != null && (best == null || candidate.versionCode > best.versionCode)) {
                best = candidate
            }
        }
        if (best != null) UpdateCheckResult.Available(best) else UpdateCheckResult.UpToDate
    }

    /**
     * Streams [update]'s APK into [destination], reporting byte progress via [onProgress].
     * Deletes [destination] on cancellation or error.
     */
    suspend fun downloadApk(
        update: AvailableUpdate,
        destination: File,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
    ): File = withContext(io) {
        if (!isAllowedUrl(update.apkUrl)) throw IOException("Rejected non-HTTPS APK URL")
        destination.parentFile?.mkdirs()
        if (destination.exists()) destination.delete()
        val request = Request.Builder()
            .url(update.apkUrl)
            .header("User-Agent", userAgent)
            .get()
            .build()
        val call = client.newCall(request)
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                val body = response.body
                val total = body.contentLength().takeIf { it > 0L } ?: update.apkSize
                if (total > MAX_APK_BYTES) throw IOException("APK exceeds size limit")
                copyBody(body.byteStream(), destination, total, onProgress)
            }
            destination
        } catch (cancelled: CancellationException) {
            call.cancel()
            destination.delete()
            throw cancelled
        } catch (error: IOException) {
            destination.delete()
            throw error
        }
    }

    private suspend fun copyBody(
        input: java.io.InputStream,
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
                    if (downloaded > MAX_APK_BYTES) throw IOException("APK exceeds size limit")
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
    ): AvailableUpdate? {
        val manifestAsset = release.assets.firstOrNull { it.name == MANIFEST_ASSET_NAME }
        val manifestText = manifestAsset?.let { fetchText(it.browserDownloadUrl, accept = "application/json") as? FetchTextResult.Ok }?.body
        val manifest = manifestText?.let(::parseManifest)
        return manifest?.let { buildCandidate(release, it, currentVersionCode, deviceSdk) }
    }

    private fun buildCandidate(
        release: GitHubRelease,
        manifest: ReleaseManifest,
        currentVersionCode: Int,
        deviceSdk: Int,
    ): AvailableUpdate? {
        val compatible = isValidManifest(manifest) && manifest.versionCode > currentVersionCode && manifest.minSdk <= deviceSdk
        val apkAsset = if (compatible) release.assets.firstOrNull { it.name == manifest.apk } else null
        return apkAsset?.takeIf { isAllowedUrl(it.browserDownloadUrl) }?.let { asset ->
            AvailableUpdate(
                tagName = release.tagName,
                versionCode = manifest.versionCode,
                versionName = manifest.versionName.trim(),
                minSdk = manifest.minSdk,
                apkName = manifest.apk,
                apkUrl = asset.browserDownloadUrl,
                apkSize = asset.size,
                sha256 = manifest.sha256.lowercase(),
                releaseNotes = sanitizeReleaseNotes(release.body),
            )
        }
    }

    private fun fetchText(url: String, accept: String): FetchTextResult {
        if (!isAllowedUrl(url)) return FetchTextResult.Failed(UpdateFailure.INVALID_RESPONSE)
        val request = Request.Builder()
            .url(url)
            .header("Accept", accept)
            .header("User-Agent", userAgent)
            .get()
            .build()
        return try {
            client.newCall(request).execute().use { response ->
                when {
                    response.isSuccessful -> FetchTextResult.Ok(response.body.string())
                    response.code == HTTP_FORBIDDEN -> FetchTextResult.Failed(UpdateFailure.RATE_LIMITED)
                    response.code == HTTP_NOT_FOUND -> FetchTextResult.Failed(UpdateFailure.NOT_FOUND)
                    else -> FetchTextResult.Failed(UpdateFailure.INVALID_RESPONSE)
                }
            }
        } catch (_: IOException) {
            FetchTextResult.Failed(UpdateFailure.NETWORK)
        }
    }

    private fun isAllowedUrl(url: String): Boolean {
        val parsed = url.toHttpUrlOrNull() ?: return false
        return if (requireHttps) parsed.isHttps else (parsed.scheme == "http" || parsed.scheme == "https")
    }

    private sealed interface FetchTextResult {
        data class Ok(val body: String) : FetchTextResult

        data class Failed(val reason: UpdateFailure) : FetchTextResult
    }

    companion object {
        const val GITHUB_API_BASE_URL = "https://api.github.com"
        const val TAG_PREFIX = "android-v"
        const val MANIFEST_ASSET_NAME = "release.json"
        const val MAX_RELEASE_NOTES_CHARS = 2_000
        private const val GITHUB_JSON_ACCEPT = "application/vnd.github+json"
        private const val RELEASES_PER_PAGE = 30
        private const val MAX_MANIFEST_CANDIDATES = 5
        private const val DOWNLOAD_BUFFER_BYTES = 8 * 1024
        private const val PROGRESS_STEP_BYTES = 64 * 1024L
        private const val MAX_APK_BYTES = 256L * 1024L * 1024L

        private val json = Json { ignoreUnknownKeys = true }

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
         * Reduces GitHub release notes to plain, bounded text. HTML tags are stripped
         * and markdown links are flattened to their visible label so untrusted notes
         * are never rendered as clickable links or markup.
         */
        fun sanitizeReleaseNotes(raw: String?, maxChars: Int = MAX_RELEASE_NOTES_CHARS): String {
            if (raw.isNullOrBlank()) return ""
            val normalized = raw
                .replace("\r\n", "\n")
                .replace('\r', '\n')
                .let { AppPattern.MARKDOWN_LINK.regex.replace(it) { match -> match.groupValues[1] } }
                .let { AppPattern.HTML_TAG.regex.replace(it, "") }
                .trim()
            return if (normalized.length <= maxChars) {
                normalized
            } else {
                normalized.take(maxChars).trimEnd() + "…"
            }
        }
    }
}
