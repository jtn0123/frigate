package com.jtn.frigateviewer.ui

import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import com.jtn.frigateviewer.data.Remote
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import mockwebserver3.junit4.MockWebServerRule
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class CameraStatusTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val server = MockWebServerRule()

    @get:Rule val temp = TemporaryFolder()
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val config = """{"cameras":{"front":{"friendly_name":"Front"}},"go2rtc":{"streams":{}}}"""

    @After
    fun tearDown() = scope.cancel()

    @Test
    fun pullingKeepsTheGridWhileConfigIsSlowAndWhenItFails() {
        val configs = AtomicInteger()
        val reviews = AtomicInteger()
        val release = CountDownLatch(1)
        val vm = compose.showApp(server.server, temp.root, scope) { request ->
            when (request.url.encodedPath) {
                "/api/config" -> when (configs.incrementAndGet()) {
                    2 -> {
                        check(release.await(10, TimeUnit.SECONDS))
                        json("{}", 503)
                    }
                    3 -> json("{}", 403)
                    else -> json(config)
                }
                "/api/review" -> {
                    reviews.incrementAndGet()
                    json("[]")
                }
                else -> null
            }
        }
        try {
            compose.onNode(hasScrollAction()).performTouchInput { swipeDown() }
            compose.awaitMain { reviews.get() >= 2 && !vm.refreshingReviews && vm.cameraStatus.refreshing }
            compose.onNode(hasContentDescription("Front", substring = true)).assertExists()
        } finally {
            release.countDown()
        }
        compose.awaitText("Camera list update failed", substring = true)
        assertNotNull(compose.runOnIdle { vm.cameraByName("front") })
        compose.onNodeWithText("Retry").performClick()
        compose.awaitMain { vm.cameras is Remote.Failed }
        compose.onNode(hasContentDescription("Front", substring = true)).assertDoesNotExist()
    }

    @Test
    fun aFastCameraRefreshKeepsItsTilesWhileTheReviewRefreshStillWaits() {
        val configs = AtomicInteger()
        val reviews = AtomicInteger()
        val release = CountDownLatch(1)
        val vm = compose.showApp(server.server, temp.root, scope) { request ->
            when (request.url.encodedPath) {
                "/api/config" -> {
                    configs.incrementAndGet()
                    json(config)
                }
                "/api/review" -> if (reviews.incrementAndGet() == 2) {
                    check(release.await(10, TimeUnit.SECONDS))
                    json("{}", 503)
                } else {
                    json("[]")
                }
                else -> null
            }
        }
        try {
            compose.onNode(hasScrollAction()).performTouchInput { swipeDown() }
            compose.awaitMain { configs.get() == 2 && !vm.cameraStatus.refreshing && vm.refreshingReviews }
            compose.onNode(hasContentDescription("Front", substring = true)).assertExists()
            compose.onNodeWithText("Checking activity…").assertExists()
        } finally {
            release.countDown()
        }
        compose.awaitText("Activity update failed", substring = true)
        compose.onNode(hasContentDescription("Front", substring = true)).assertExists()
        compose.onNodeWithText("Retry").performClick()
        compose.awaitMain { reviews.get() == 3 && vm.reviewStore.activityNotice == null }
    }

    @Test
    fun slowAndFailedActivityNeverSaysQuietAndRetryRecovers() {
        val reviews = AtomicInteger()
        val release = CountDownLatch(1)
        val vm = compose.showApp(server.server, temp.root, scope) { request ->
            when (request.url.encodedPath) {
                "/api/config" -> json(config)
                "/api/review" -> when (reviews.incrementAndGet()) {
                    1 -> json("{}", 503)
                    2 -> {
                        check(release.await(10, TimeUnit.SECONDS))
                        json("[]")
                    }
                    else -> json("{}", 500)
                }
                else -> null
            }
        }
        compose.onNode(hasContentDescription("Activity unavailable", substring = true)).performClick()
        compose.onNodeWithText("All quiet").assertDoesNotExist()
        compose.onNodeWithText("0").assertDoesNotExist()
        try {
            compose.onNodeWithText("Retry").performClick()
            compose.awaitText("Checking activity…")
            compose.onNodeWithText("All quiet").assertDoesNotExist()
            compose.onNodeWithText("0").assertDoesNotExist()
        } finally {
            release.countDown()
        }
        compose.awaitMain { vm.reviewStore.activityNotice == null }
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("All quiet"))
        compose.onNodeWithText("All quiet").assertExists()
        compose.runOnIdle { vm.refreshReviews() }
        compose.awaitText("Activity update failed", substring = true)
        compose.onNodeWithText("All quiet").assertDoesNotExist()
        compose.onNodeWithText("0").assertDoesNotExist()
    }
}
