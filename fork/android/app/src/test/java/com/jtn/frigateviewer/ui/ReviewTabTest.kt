package com.jtn.frigateviewer.ui

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import mockwebserver3.junit4.MockWebServerRule
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The Review tab with one alert: its counts read right for one, and its day header is big enough to tap. */
@RunWith(RobolectricTestRunner::class)
class ReviewTabTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val serverRule = MockWebServerRule()

    @get:Rule val temp = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @After
    fun tearDown() {
        scope.cancel()
    }

    private val alert = """[{"id": "r1", "camera": "cam1", "start_time": ${System.currentTimeMillis() / 1000}, "end_time": null,
        "has_been_reviewed": false, "severity": "alert", "thumb_path": "/media/frigate/clips/review/r1.webp"}]"""

    private fun show() {
        val vm = compose.showApp(serverRule.server, temp.root, scope) { request ->
            when (request.url.encodedPath) {
                "/api/config" -> json("""{"cameras": {"cam1": {}}}""")
                "/api/review" -> json(alert)
                else -> null
            }
        }
        compose.runOnIdle { vm.nav.tab = Tab.REVIEW }
    }

    @Test
    fun oneAlertIsCountedInTheSingular() {
        show()

        compose.onNodeWithText("Today · 1 to review").assertExists()
        compose.onNodeWithText("Alerts 1").assertExists()
        compose.onNodeWithText("Detections 0").assertExists()
        compose.onNodeWithContentDescription("Mark all as reviewed").performClick()
        compose.onNodeWithText("Mark 1 item as reviewed?").assertExists()
    }

    @Test
    fun aDayHeaderIsTallEnoughToTap() {
        show()

        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Expanded")).assertHeightIsAtLeast(48.dp)
    }

    @Test
    fun pickingYesterdayOpensItsRowsAndStepsWithinThatDay() {
        val yesterday = LocalDate.now().minusDays(1)
        val start = yesterday.atStartOfDay(ZoneId.systemDefault()).toEpochSecond()
        fun row(id: String, time: Long, name: String) = """{"id":"$id","camera":"cam1","start_time":$time,"end_time":${time + 5},
            "severity":"alert","thumb_path":"/t.webp","data":{"objects":["person"],"sub_labels":["$name"]}}"""
        val vm = compose.showApp(serverRule.server, temp.root, scope) { request ->
            when (request.url.encodedPath) {
                "/api/review/summary" -> json("""{"$yesterday":{"total_alert":2,"total_detection":4}}""")
                "/api/review" -> if (request.url.queryParameter("before") != null) {
                    json("[${row("newer", start + 80, "Alex")},${row("older", start + 20, "Sam")}]")
                } else {
                    json(alert)
                }
                else -> null
            }
        }
        compose.runOnIdle { vm.nav.tab = Tab.REVIEW }
        compose.onNodeWithContentDescription("Choose day").performClick()
        compose.awaitText("Yesterday · 2")
        compose.onNodeWithText("Yesterday · 2").performClick()
        compose.awaitText("Yesterday · 2 to review")
        compose.onNode(hasContentDescription("Person: Alex", substring = true)).performClick()
        compose.awaitText("Person: Alex")
        compose.onNodeWithText("Older").performClick()
        compose.awaitText("Person: Sam")
        compose.onNodeWithText("Newer").performClick()
        compose.awaitText("Person: Alex")
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithContentDescription("Choose day").performClick()
        compose.onNodeWithText("Choose another date").performClick()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Yesterday · 2").assertExists()
    }
}
