package com.jtn.frigateviewer.update

import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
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
                client = createUpdateHttpClient(),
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

            // Only the releases listing and the single eligible android-v0.10.0 manifest were requested.
            assertEquals(2, recordedRequests.size)
            assertEquals("/repos/jtn0123/frigate/releases?per_page=30", recordedRequests[0].target)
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
                client = createUpdateHttpClient(),
                repo = "jtn0123/frigate",
                apiBaseUrl = server.url("/").toString(),
            )

            // Already at versionCode 14 -> up to date.
            assertEquals(UpdateCheckResult.UpToDate, client.checkForUpdate(currentVersionCode = 14, deviceSdk = 34))
            // Already newer than 14 -> up to date.
            assertEquals(UpdateCheckResult.UpToDate, client.checkForUpdate(currentVersionCode = 15, deviceSdk = 34))
            // Device SDK 30 < minSdk 31 -> ignored / up to date.
            assertEquals(UpdateCheckResult.UpToDate, client.checkForUpdate(currentVersionCode = 13, deviceSdk = 30))
            // Device SDK 31 == minSdk 31 and versionCode 14 > 13 -> available.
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
    fun mapsHttpErrorsAndMalformedResponses() = runTest {
        MockWebServer().use { server ->
            server.enqueue(MockResponse.Builder().code(403).body("rate limited").build())
            server.enqueue(MockResponse.Builder().code(404).body("not found").build())
            server.enqueue(MockResponse.Builder().code(500).body("server error").build())
            server.enqueue(MockResponse.Builder().code(200).body("not json").build())
            server.start()

            val client = UpdateClient(createUpdateHttpClient(), "jtn0123/frigate", server.url("/").toString())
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
    fun sanitizesAndCapsReleaseNotes() {
        assertEquals("", UpdateClient.sanitizeReleaseNotes(null))
        assertEquals("", UpdateClient.sanitizeReleaseNotes("   "))
        assertEquals(
            "Fixed bug in Viewer\nLine two",
            UpdateClient.sanitizeReleaseNotes("Fixed <b>bug</b> in [Viewer](https://example.test)\r\nLine two"),
        )
        val longText = "a".repeat(200)
        val capped = UpdateClient.sanitizeReleaseNotes(longText, maxChars = 50)
        assertEquals(51, capped.length)
        assertTrue(capped.endsWith("…"))
    }

    @Test
    fun downloadsApkReportsProgressAndCleansUpOnErrorOrCancellation() = runTest {
        val payload = ByteArray(128 * 1024) { (it % 251).toByte() }
        MockWebServer().use { server ->
            server.enqueue(MockResponse.Builder().code(200).body(Buffer().write(payload)).build())
            server.enqueue(MockResponse.Builder().code(502).body("bad gateway").build())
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

            // Failed download deletes partial file.
            val failedDest = File(temp.root, "updates/failed.apk")
            try {
                client.downloadApk(update, failedDest) { _, _ -> }
                fail("Expected IOException")
            } catch (_: IOException) {
                assertFalse(failedDest.exists())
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
            apkUrl = "http://insecure.example/app.apk",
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
}
