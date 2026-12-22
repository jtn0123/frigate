package com.jtn.frigateviewer.update

import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UpdateHttpTest {
    @get:Rule val temp = TemporaryFolder()

    private fun loadReleasesFixture(baseUrl: String): String =
        requireNotNull(javaClass.getResourceAsStream("/update/github_releases.json"))
            .bufferedReader()
            .use { it.readText() }
            .replace("__BASE__", baseUrl.trimEnd('/'))

    private fun httpsFixture(): Pair<HandshakeCertificates, OkHttpClient> {
        val localhost = InetAddress.getByName("127.0.0.1").canonicalHostName
        val serverCert = HeldCertificate.Builder()
            .addSubjectAlternativeName("localhost")
            .addSubjectAlternativeName("127.0.0.1")
            .addSubjectAlternativeName(localhost)
            .build()
        val serverCertificates = HandshakeCertificates.Builder()
            .heldCertificate(serverCert)
            .build()
        val clientCertificates = HandshakeCertificates.Builder()
            .addTrustedCertificate(serverCert.certificate)
            .build()
        val client = createUpdateHttpClient().newBuilder()
            .sslSocketFactory(clientCertificates.sslSocketFactory(), clientCertificates.trustManager)
            .build()
        return serverCertificates to client
    }

    @Test
    fun parsesFixtureAndIgnoresServerDraftPrereleaseAndNoManifestReleases() = runTest {
        val sha = "a".repeat(64)
        val manifest = """{"versionCode":14,"versionName":"0.10.0","apk":"frigate-viewer-0.10.0.apk","sha256":"$sha","minSdk":29}"""
        val recordedRequests = mutableListOf<RecordedRequest>()

        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    recordedRequests += request
                    return when (request.url.encodedPath) {
                        "/repos/jtn0123/frigate/releases" -> MockResponse.Builder()
                            .code(200)
                            .body(loadReleasesFixture(server.url("/").toString()))
                            .build()
                        "/assets/android-0.10.0-release.json" -> MockResponse.Builder()
                            .code(200)
                            .body(manifest)
                            .build()
                        else -> MockResponse.Builder().code(404).body("not found").build()
                    }
                }
            }
            server.start()

            val client = UpdateClient(
                baseClient = createUpdateHttpClient(),
                repo = "jtn0123/frigate",
                apiBaseUrl = server.url("/").toString(),
            )
            val result = client.checkForUpdate(currentVersionCode = 13, deviceSdk = 34)

            assertTrue("Expected Available, got $result", result is UpdateCheckResult.Available)
            val update = (result as UpdateCheckResult.Available).update
            assertEquals("android-v0.10.0", update.tagName)
            assertEquals(14, update.versionCode)
            assertEquals("0.10.0", update.versionName)
            assertEquals(29, update.minSdk)
            assertEquals("frigate-viewer-0.10.0.apk", update.apkName)
            assertEquals(sha, update.sha256)
            assertEquals(1024L, update.apkSize)
            assertEquals("Changes in 0.10.0:\n- In-app update check from GitHub\n- Playback polish", update.releaseNotes)

            assertEquals(2, recordedRequests.size)
            assertEquals("/repos/jtn0123/frigate/releases?per_page=100", recordedRequests[0].target)
            recordedRequests.forEach { req ->
                assertNull("Must not send cookies", req.headers["Cookie"])
                assertNull("Must not send Authorization", req.headers["Authorization"])
                assertNull("Must not send Frigate CSRF header", req.headers["X-CSRF-TOKEN"])
            }
        }
    }

    @Test
    fun versionComparisonAndMinSdkGate() = runTest {
        val sha = "b".repeat(64)
        val manifest = """{"versionCode":14,"versionName":"0.10.0","apk":"frigate-viewer-0.10.0.apk","sha256":"$sha","minSdk":31}"""

        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
                    "/repos/jtn0123/frigate/releases" -> MockResponse.Builder()
                        .code(200)
                        .body(loadReleasesFixture(server.url("/").toString()))
                        .build()
                    "/assets/android-0.10.0-release.json" -> MockResponse.Builder().code(200).body(manifest).build()
                    else -> MockResponse.Builder().code(404).build()
                }
            }
            server.start()
            val client = UpdateClient(
                baseClient = createUpdateHttpClient(),
                repo = "jtn0123/frigate",
                apiBaseUrl = server.url("/").toString(),
            )

            assertEquals(UpdateCheckResult.UpToDate, client.checkForUpdate(currentVersionCode = 14, deviceSdk = 34))
            assertEquals(UpdateCheckResult.UpToDate, client.checkForUpdate(currentVersionCode = 15, deviceSdk = 34))
            assertEquals(UpdateCheckResult.UpToDate, client.checkForUpdate(currentVersionCode = 13, deviceSdk = 30))
            assertTrue(client.checkForUpdate(currentVersionCode = 13, deviceSdk = 31) is UpdateCheckResult.Available)
        }
    }

    @Test
    fun picksHighestCompatibleVersionWhenMultipleAndroidReleasesExist() = runTest {
        val sha14 = "c".repeat(64)
        val sha15 = "d".repeat(64)
        MockWebServer().use { server ->
            server.start()
            val base = server.url("/").toString().trimEnd('/')
            val releasesJson = """
                [
                  {
                    "tag_name": "android-v0.11.0",
                    "draft": false,
                    "prerelease": false,
                    "body": "Needs API 35",
                    "assets": [
                      {"name": "release.json", "browser_download_url": "$base/m15.json", "size": 100},
                      {"name": "app-15.apk", "browser_download_url": "$base/app-15.apk", "size": 500}
                    ]
                  },
                  {
                    "tag_name": "android-v0.10.0",
                    "draft": false,
                    "prerelease": false,
                    "body": "Works on API 29",
                    "assets": [
                      {"name": "release.json", "browser_download_url": "$base/m14.json", "size": 100},
                      {"name": "app-14.apk", "browser_download_url": "$base/app-14.apk", "size": 400}
                    ]
                  }
                ]
            """.trimIndent()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
                    "/repos/jtn0123/frigate/releases" -> MockResponse.Builder().code(200).body(releasesJson).build()
                    "/m15.json" -> MockResponse.Builder().code(200)
                        .body("""{"versionCode":15,"versionName":"0.11.0","apk":"app-15.apk","sha256":"$sha15","minSdk":35}""")
                        .build()
                    "/m14.json" -> MockResponse.Builder().code(200)
                        .body("""{"versionCode":14,"versionName":"0.10.0","apk":"app-14.apk","sha256":"$sha14","minSdk":29}""")
                        .build()
                    else -> MockResponse.Builder().code(404).build()
                }
            }
            val client = UpdateClient(createUpdateHttpClient(), "jtn0123/frigate", server.url("/").toString())

            val onSdk34 = client.checkForUpdate(13, deviceSdk = 34) as UpdateCheckResult.Available
            assertEquals(14, onSdk34.update.versionCode)

            val onSdk35 = client.checkForUpdate(13, deviceSdk = 35) as UpdateCheckResult.Available
            assertEquals(15, onSdk35.update.versionCode)
        }
    }

    @Test
    fun failedManifestFetchReturnsFailedNotUpToDate() = runTest {
        MockWebServer().use { server ->
            server.start()
            val base = server.url("/").toString().trimEnd('/')
            val releasesJson = """
                [
                  {
                    "tag_name": "android-v0.10.0",
                    "draft": false,
                    "prerelease": false,
                    "body": "Notes",
                    "assets": [
                      {"name": "release.json", "browser_download_url": "$base/release.json", "size": 120},
                      {"name": "app.apk", "browser_download_url": "$base/app.apk", "size": 500}
                    ]
                  }
                ]
            """.trimIndent()
            val entry = releasesJson.removePrefix("[").removeSuffix("]")
            val twoReleases = "[$entry,${entry.replace("0.10.0", "0.9.0")}]"
            server.enqueue(MockResponse.Builder().code(200).body(twoReleases).build())
            server.enqueue(MockResponse.Builder().code(403).body("rate limited").build())
            server.enqueue(MockResponse.Builder().code(200).body(releasesJson).build())
            server.enqueue(MockResponse.Builder().code(500).body("server error").build())

            val client = UpdateClient(createUpdateHttpClient(), "jtn0123/frigate", server.url("/").toString())
            assertEquals(UpdateCheckResult.Failed(UpdateFailure.RATE_LIMITED), client.checkForUpdate(13, 34))
            assertEquals(2, server.requestCount)
            assertEquals(UpdateCheckResult.Failed(UpdateFailure.INVALID_RESPONSE), client.checkForUpdate(13, 34))
        }
    }

    @Test
    fun capsReleaseListAndManifestBodySizes() = runTest {
        val sha = "a".repeat(64)
        MockWebServer().use { server ->
            server.start()
            val base = server.url("/").toString().trimEnd('/')
            // 1. Release list body larger than maxReleasesBytes.
            server.enqueue(MockResponse.Builder().code(200).body("[${" ".repeat(300)}]").build())
            // 2. Manifest rejected via declared asset.size > maxManifestBytes.
            val oversizedDeclared = """
                [
                  {
                    "tag_name": "android-v0.10.0",
                    "draft": false,
                    "prerelease": false,
                    "assets": [
                      {"name": "release.json", "browser_download_url": "$base/m.json", "size": 5000},
                      {"name": "app.apk", "browser_download_url": "$base/app.apk", "size": 500}
                    ]
                  }
                ]
            """.trimIndent()
            server.enqueue(MockResponse.Builder().code(200).body(oversizedDeclared).build())
            // 3. Manifest declared small but streamed body exceeds maxManifestBytes.
            val liedSize = """
                [
                  {
                    "tag_name": "android-v0.10.0",
                    "draft": false,
                    "prerelease": false,
                    "assets": [
                      {"name": "release.json", "browser_download_url": "$base/m.json", "size": 50},
                      {"name": "app.apk", "browser_download_url": "$base/app.apk", "size": 500}
                    ]
                  }
                ]
            """.trimIndent()
            server.enqueue(MockResponse.Builder().code(200).body(liedSize).build())
            val hugeManifest = """{"versionCode":14,"versionName":"0.10.0","apk":"app.apk","sha256":"$sha","minSdk":29,"pad":"${"x".repeat(
                500,
            )}"}"""
            server.enqueue(MockResponse.Builder().code(200).body(hugeManifest).build())

            val client = UpdateClient(
                baseClient = createUpdateHttpClient(),
                repo = "jtn0123/frigate",
                apiBaseUrl = server.url("/").toString(),
                maxReleasesBytes = 256,
                maxManifestBytes = 256,
            )
            assertEquals(UpdateCheckResult.Failed(UpdateFailure.INVALID_RESPONSE), client.checkForUpdate(13, 34))

            val clientForManifest = UpdateClient(
                baseClient = createUpdateHttpClient(),
                repo = "jtn0123/frigate",
                apiBaseUrl = server.url("/").toString(),
                maxManifestBytes = 256,
            )
            assertEquals(UpdateCheckResult.Failed(UpdateFailure.INVALID_RESPONSE), clientForManifest.checkForUpdate(13, 34))
            assertEquals(UpdateCheckResult.Failed(UpdateFailure.INVALID_RESPONSE), clientForManifest.checkForUpdate(13, 34))
        }
    }

    @Test
    fun httpsModeRejectsHttpUrlsAndUntrustedHostsForManifestAndApk() = runTest {
        val (serverCerts, httpsClient) = httpsFixture()
        val sha = "e".repeat(64)
        val manifest = """{"versionCode":14,"versionName":"0.10.0","apk":"app.apk","sha256":"$sha","minSdk":29}"""

        MockWebServer().use { server ->
            server.useHttps(serverCerts.sslSocketFactory())
            server.start()
            val httpsBase = server.url("/").toString().trimEnd('/')
            val httpBase = httpsBase.replaceFirst("https://", "http://")

            fun releasesBody(manifestUrl: String, apkUrl: String) = """
                [
                  {
                    "tag_name": "android-v0.10.0",
                    "draft": false,
                    "prerelease": false,
                    "assets": [
                      {"name": "release.json", "browser_download_url": "$manifestUrl", "size": 100},
                      {"name": "app.apk", "browser_download_url": "$apkUrl", "size": 500}
                    ]
                  }
                ]
            """.trimIndent()

            // 1. HTTP manifest URL rejected under HTTPS API base.
            server.enqueue(MockResponse.Builder().code(200).body(releasesBody("$httpBase/m.json", "$httpsBase/app.apk")).build())
            // 2. Untrusted manifest host rejected.
            server.enqueue(
                MockResponse.Builder().code(200).body(releasesBody("https://evil.example/m.json", "$httpsBase/app.apk")).build(),
            )
            // 3. HTTP APK URL rejected under HTTPS API base.
            server.enqueue(MockResponse.Builder().code(200).body(releasesBody("$httpsBase/m.json", "$httpBase/app.apk")).build())
            server.enqueue(MockResponse.Builder().code(200).body(manifest).build())
            // 4. Untrusted APK host rejected.
            server.enqueue(
                MockResponse.Builder().code(200).body(releasesBody("$httpsBase/m.json", "https://evil.example/app.apk")).build(),
            )
            server.enqueue(MockResponse.Builder().code(200).body(manifest).build())
            // 5. Trusted HTTPS manifest and APK URLs accepted.
            server.enqueue(MockResponse.Builder().code(200).body(releasesBody("$httpsBase/m.json", "$httpsBase/app.apk")).build())
            server.enqueue(MockResponse.Builder().code(200).body(manifest).build())

            val client = UpdateClient(httpsClient, "jtn0123/frigate", httpsBase)
            assertEquals(UpdateCheckResult.Failed(UpdateFailure.INVALID_RESPONSE), client.checkForUpdate(13, 34))
            assertEquals(UpdateCheckResult.Failed(UpdateFailure.INVALID_RESPONSE), client.checkForUpdate(13, 34))
            assertEquals(UpdateCheckResult.Failed(UpdateFailure.INVALID_RESPONSE), client.checkForUpdate(13, 34))
            assertEquals(UpdateCheckResult.Failed(UpdateFailure.INVALID_RESPONSE), client.checkForUpdate(13, 34))
            assertTrue(client.checkForUpdate(13, 34) is UpdateCheckResult.Available)
        }
    }

    private suspend fun assertDownloadRejected(
        client: UpdateClient,
        update: AvailableUpdate,
        dest: File,
        label: String,
    ) {
        try {
            client.downloadApk(update, dest) { _, _ -> }
            fail("Expected IOException for $label")
        } catch (_: IOException) {
            assertFalse("$label must not leave file on disk", dest.exists())
        }
    }

    @Test
    fun rejectsHttpsToHttpRedirectAndUntrustedRedirectHost() = runTest {
        val (serverCerts, httpsClient) = httpsFixture()
        val payload = "signed-apk".toByteArray()

        MockWebServer().use { httpTarget ->
            httpTarget.enqueue(MockResponse.Builder().code(200).body(Buffer().write(payload)).build())
            httpTarget.start()

            // A second reachable HTTPS server with a valid cert on a different host ("127.0.0.1" vs "localhost"):
            // without UpdateHostGuard this redirect would succeed with 200 OK.
            MockWebServer().use { untrustedHttpsTarget ->
                untrustedHttpsTarget.useHttps(serverCerts.sslSocketFactory())
                untrustedHttpsTarget.enqueue(MockResponse.Builder().code(200).body(Buffer().write(payload)).build())
                untrustedHttpsTarget.start()

                MockWebServer().use { httpsServer ->
                    httpsServer.useHttps(serverCerts.sslSocketFactory())
                    httpsServer.start()
                    val primaryHost = httpsServer.url("/").host.lowercase()
                    val altHost = if (primaryHost == "localhost") "127.0.0.1" else "localhost"
                    val untrustedRedirectUrl = "https://$altHost:${untrustedHttpsTarget.port}/app.apk"

                    httpsServer.enqueue(
                        MockResponse.Builder().code(302).addHeader("Location", httpTarget.url("/downgrade.apk").toString()).build(),
                    )
                    httpsServer.enqueue(
                        MockResponse.Builder().code(302).addHeader("Location", untrustedRedirectUrl).build(),
                    )
                    httpsServer.enqueue(MockResponse.Builder().code(302).addHeader("Location", "/final.apk").build())
                    httpsServer.enqueue(MockResponse.Builder().code(200).body(Buffer().write(payload)).build())

                    val client = UpdateClient(httpsClient, "jtn0123/frigate", httpsServer.url("/").toString())
                    val update = AvailableUpdate(
                        tagName = "android-v0.10.0",
                        versionCode = 14,
                        versionName = "0.10.0",
                        minSdk = 29,
                        apkName = "app.apk",
                        apkUrl = httpsServer.url("/start.apk").toString(),
                        apkSize = payload.size.toLong(),
                        sha256 = sha256Hex(payload),
                        releaseNotes = "",
                    )

                    assertDownloadRejected(client, update, File(temp.root, "downgrade.apk"), "HTTPS->HTTP redirect")
                    assertEquals("HTTP redirect target must never be contacted", 0, httpTarget.requestCount)

                    assertDownloadRejected(client, update, File(temp.root, "untrusted-host.apk"), "untrusted redirect host")
                    assertEquals("Untrusted HTTPS redirect host must never receive a request", 0, untrustedHttpsTarget.requestCount)

                    val dest3 = File(temp.root, "allowed-redirect.apk")
                    client.downloadApk(update, dest3) { _, _ -> }
                    assertTrue(dest3.isFile)
                    assertEquals(payload.size.toLong(), dest3.length())
                }
            }
        }
    }

    @Test
    fun defaultAssetHostsPinGithubDomainsInProduction() {
        assertEquals(
            setOf("github.com", "objects.githubusercontent.com", "release-assets.githubusercontent.com"),
            UpdateClient.defaultAssetHosts("https://api.github.com"),
        )
        assertEquals(setOf("127.0.0.1"), UpdateClient.defaultAssetHosts("http://127.0.0.1:8080"))
    }

    @Test
    fun mapsHttpErrorsAndMalformedResponses() = runTest {
        MockWebServer().use { server ->
            server.enqueue(MockResponse.Builder().code(403).body("rate limited").build())
            server.enqueue(MockResponse.Builder().code(429).body("too many requests").build())
            server.enqueue(MockResponse.Builder().code(404).body("not found").build())
            server.enqueue(MockResponse.Builder().code(500).body("server error").build())
            server.enqueue(MockResponse.Builder().code(200).body("not json").build())
            server.start()

            val client = UpdateClient(createUpdateHttpClient(), "jtn0123/frigate", server.url("/").toString())
            assertEquals(UpdateCheckResult.Failed(UpdateFailure.RATE_LIMITED), client.checkForUpdate(13, 34))
            assertEquals(UpdateCheckResult.Failed(UpdateFailure.RATE_LIMITED), client.checkForUpdate(13, 34))
            assertEquals(UpdateCheckResult.Failed(UpdateFailure.NOT_FOUND), client.checkForUpdate(13, 34))
            assertEquals(UpdateCheckResult.Failed(UpdateFailure.INVALID_RESPONSE), client.checkForUpdate(13, 34))
            assertEquals(UpdateCheckResult.Failed(UpdateFailure.INVALID_RESPONSE), client.checkForUpdate(13, 34))
        }
    }

    @Test
    fun rejectsMalformedManifestAndUnsafeApkNames() {
        val validSha = "0123456789abcdef".repeat(4)
        assertTrue(UpdateClient.isValidManifest(ReleaseManifest(14, "0.10.0", "app.apk", validSha, 29)))
        assertFalse(UpdateClient.isValidManifest(ReleaseManifest(0, "0.10.0", "app.apk", validSha, 29)))
        assertFalse(UpdateClient.isValidManifest(ReleaseManifest(14, "", "app.apk", validSha, 29)))
        assertFalse(UpdateClient.isValidManifest(ReleaseManifest(14, "0.10.0", "../evil.apk", validSha, 29)))
        assertFalse(UpdateClient.isValidManifest(ReleaseManifest(14, "0.10.0", "sub/app.apk", validSha, 29)))
        assertFalse(UpdateClient.isValidManifest(ReleaseManifest(14, "0.10.0", "app.apk", "short", 29)))
        assertFalse(UpdateClient.isValidManifest(ReleaseManifest(14, "0.10.0", "app.apk", "z".repeat(64), 29)))
        assertFalse(UpdateClient.isValidManifest(ReleaseManifest(14, "0.10.0", "app.apk", validSha, 0)))
    }

    @Test
    fun sanitizesAndCapsReleaseNotesBeforeRegexEvaluation() {
        assertEquals("", UpdateClient.sanitizeReleaseNotes(null))
        assertEquals("", UpdateClient.sanitizeReleaseNotes("   "))
        assertEquals(
            "Fixed bug in Viewer\nLine two",
            UpdateClient.sanitizeReleaseNotes("Fixed <b>bug</b> in [Viewer](https://example.test)\r\nLine two"),
        )
        val longText = "[".repeat(10_000)
        val capped = UpdateClient.sanitizeReleaseNotes(longText, maxChars = 50)
        assertEquals(51, capped.length)
        assertTrue(capped.endsWith("…"))
    }

    @Test
    fun downloadsApkReportsProgressAndRejectsOversizedApk() = runTest {
        val payload = ByteArray(128 * 1024) { (it % 251).toByte() }
        MockWebServer().use { server ->
            server.enqueue(MockResponse.Builder().code(200).body(Buffer().write(payload)).build())
            server.enqueue(MockResponse.Builder().code(502).body("bad gateway").build())
            // Oversized by Content-Length.
            server.enqueue(MockResponse.Builder().code(200).body(Buffer().write(ByteArray(2048))).build())
            // Oversized by streamed chunked body (no Content-Length).
            server.enqueue(MockResponse.Builder().code(200).chunkedBody(Buffer().write(ByteArray(2048)), 256).build())
            server.start()

            val client = UpdateClient(createUpdateHttpClient(), "jtn0123/frigate", server.url("/").toString())
            val update = AvailableUpdate(
                tagName = "android-v0.10.0",
                versionCode = 14,
                versionName = "0.10.0",
                minSdk = 29,
                apkName = "frigate-viewer-0.10.0.apk",
                apkUrl = server.url("/apk").toString(),
                apkSize = payload.size.toLong(),
                sha256 = sha256Hex(payload),
                releaseNotes = "",
            )
            val destination = File(temp.root, "updates/14-app.apk")
            val progress = mutableListOf<Pair<Long, Long>>()
            client.downloadApk(update, destination) { downloaded, total ->
                progress += downloaded to total
            }

            assertTrue(destination.isFile)
            assertEquals(payload.size.toLong(), destination.length())
            assertEquals(payload.size.toLong(), progress.last().first)

            val failedDest = File(temp.root, "updates/failed.apk")
            try {
                client.downloadApk(update, failedDest) { _, _ -> }
                fail("Expected IOException")
            } catch (_: IOException) {
                assertFalse(failedDest.exists())
            }

            // Cap at 1024 bytes and test both header and streamed enforcement.
            val cappedClient = UpdateClient(
                baseClient = createUpdateHttpClient(),
                repo = "jtn0123/frigate",
                apiBaseUrl = server.url("/").toString(),
                maxApkBytes = 1024L,
            )
            val smallClaim = update.copy(apkSize = 512L)
            for (name in listOf("oversized-header.apk", "oversized-stream.apk")) {
                val dest = File(temp.root, "updates/$name")
                try {
                    cappedClient.downloadApk(smallClaim, dest) { _, _ -> }
                    fail("Expected IOException for $name")
                } catch (_: IOException) {
                    assertFalse("$name must be deleted on size cap", dest.exists())
                }
            }
        }
    }

    @Test
    fun rejectsNonHttpsApkUrlWhenApiBaseIsHttps() = runTest {
        val client = UpdateClient(createUpdateHttpClient(), "jtn0123/frigate", "https://api.github.com")
        val update = AvailableUpdate(
            tagName = "android-v0.10.0",
            versionCode = 14,
            versionName = "0.10.0",
            minSdk = 29,
            apkName = "app.apk",
            apkUrl = "http://github.com/jtn0123/frigate/releases/download/android-v0.10.0/app.apk",
            apkSize = 100L,
            sha256 = "a".repeat(64),
            releaseNotes = "",
        )
        try {
            client.downloadApk(update, File(temp.root, "insecure.apk")) { _, _ -> }
            fail("Expected IOException for HTTP APK URL")
        } catch (_: IOException) {
            assertFalse(File(temp.root, "insecure.apk").exists())
        }
    }

    @Test
    fun cancellingDownloadDeletesPartialFile() = runTest {
        val payload = ByteArray(256 * 1024) { 1 }
        MockWebServer().use { server ->
            server.enqueue(MockResponse.Builder().code(200).body(Buffer().write(payload)).build())
            server.start()
            val client = UpdateClient(createUpdateHttpClient(), "jtn0123/frigate", server.url("/").toString())
            val update = AvailableUpdate(
                tagName = "android-v0.10.0",
                versionCode = 14,
                versionName = "0.10.0",
                minSdk = 29,
                apkName = "app.apk",
                apkUrl = server.url("/apk").toString(),
                apkSize = payload.size.toLong(),
                sha256 = sha256Hex(payload),
                releaseNotes = "",
            )
            val dest = File(temp.root, "cancelled.apk")
            var cancelled = false
            val job = launch {
                try {
                    client.downloadApk(update, dest) { downloaded, _ ->
                        if (downloaded > 0L) throw CancellationException("user canceled")
                    }
                } catch (_: CancellationException) {
                    cancelled = true
                }
            }
            job.join()
            assertTrue(cancelled)
            assertFalse("Cancelled download must delete partial file", dest.exists())
        }
    }

    @Test
    fun cancellingStalledDownloadUnblocksPromptlyAndDeletesPartialFile() = runTest {
        // First 64 KiB chunk arrives immediately and triggers onProgress; the second 64 KiB stalls for 30 s.
        val chunkSize = 64 * 1024
        val payload = ByteArray(chunkSize * 2) { 0x42 }
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse.Builder()
                    .code(200)
                    .body(Buffer().write(payload))
                    .throttleBody(bytesPerPeriod = chunkSize.toLong(), period = 30L, unit = TimeUnit.SECONDS)
                    .build(),
            )
            server.start()

            val client = UpdateClient(createUpdateHttpClient(), "jtn0123/frigate", server.url("/").toString())
            val update = AvailableUpdate(
                tagName = "android-v0.10.0",
                versionCode = 14,
                versionName = "0.10.0",
                minSdk = 29,
                apkName = "app.apk",
                apkUrl = server.url("/stalled.apk").toString(),
                apkSize = payload.size.toLong(),
                sha256 = sha256Hex(payload),
                releaseNotes = "",
            )
            val dest = File(temp.root, "stalled.apk")
            val firstChunkArrived = CompletableDeferred<Unit>()
            var sawCancellation = false
            val job = launch(Dispatchers.Default) {
                try {
                    client.downloadApk(update, dest) { downloaded, _ ->
                        if (downloaded > 0L) firstChunkArrived.complete(Unit)
                    }
                } catch (_: CancellationException) {
                    sawCancellation = true
                }
            }

            firstChunkArrived.await()
            val cancelStartNs = System.nanoTime()
            job.cancel()
            job.join()
            val cancelElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - cancelStartNs)

            assertTrue("Stalled download must finish with CancellationException", sawCancellation)
            assertTrue("Cancelling stalled read took ${cancelElapsedMs}ms (expected << 30s timeout)", cancelElapsedMs < 5_000L)
            assertFalse("Cancelled stalled download must delete partial file", dest.exists())
        }
    }
}
