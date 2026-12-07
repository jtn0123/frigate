package com.jtn.frigateviewer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import coil3.ImageLoader
import com.github.takahirom.roborazzi.captureRoboImage
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.ReviewData
import com.jtn.frigateviewer.data.ReviewItem
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.Session
import com.jtn.frigateviewer.data.Severity
import com.jtn.frigateviewer.data.buildHttpClient
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** With the phone's text made larger, figures and rows make room for it rather than cutting it off. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w360dp-h800dp-xxhdpi")
class TextScaleTest {
    @get:Rule val compose = createComposeRule()

    /** [content] themed as in the app, with text at [fontScale] times its size. */
    private fun show(fontScale: Float, content: @Composable () -> Unit) = compose.setContent {
        CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
            FrigateTheme { content() }
        }
    }

    /** A camera's three figures, as its screen shows them. */
    private fun showStats(fontScale: Float) = show(fontScale) {
        StatRow(Modifier.fillMaxWidth()) {
            Stat("Alerts", "12", Color.Red) {}
            Stat("Detections", "140", Color.Yellow) {}
            Stat("Last activity", "None", Color.White)
        }
    }

    private fun layout(text: String): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(text, useUnmergedTree = true).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
        return results.single()
    }

    /**
     * Whether all of [text] shows: no line runs past the width it is given, and none
     * falls below its height. A text that wraps its content is laid out at the width
     * it may take and then measured to its longest line, so `hasVisualOverflow` does
     * not tell.
     */
    private fun fits(text: String): Boolean {
        val layout = layout(text)
        return !layout.didOverflowHeight && (0 until layout.lineCount).all { layout.getLineRight(it) <= layout.size.width }
    }

    /** Where [text] starts down the screen. */
    private fun top(text: String) = compose.onNodeWithText(text, useUnmergedTree = true).getUnclippedBoundsInRoot().top

    @Test
    fun figuresSitSideBySideAtTheUsualSize() {
        showStats(fontScale = 1f)

        assertEquals("One row", 1, listOf("Alerts", "Detections", "Last activity").map(::top).distinct().size)
        listOf("Alerts", "Detections", "Last activity", "None").forEach { assertTrue("$it is cut off", fits(it)) }
        // Each as tall as the others, whatever its label.
        val alerts = compose.onNode(clickLabel("Show Alerts")).getUnclippedBoundsInRoot()
        val detections = compose.onNode(clickLabel("Show Detections")).getUnclippedBoundsInRoot()
        assertEquals(alerts.bottom - alerts.top, detections.bottom - detections.top)
        assertEquals(alerts.right - alerts.left, detections.right - detections.left)
    }

    @Test
    fun figuresStackWhenTwiceTheSizeWouldCutThemOff() {
        showStats(fontScale = 2f)

        listOf("Alerts", "Detections", "Last activity", "12", "140", "None").forEach { text ->
            assertTrue("$text is cut off", fits(text))
            assertEquals("$text breaks no word", 1, layout(text).lineCount)
        }
        val tops = listOf("Alerts", "Detections", "Last activity").map(::top)
        assertTrue("One above another: $tops", tops.zipWithNext().all { (above, below) -> below > above })
    }

    private fun clickLabel(label: String) = SemanticsMatcher("clicks to $label") {
        it.config.getOrNull(SemanticsActions.OnClick)?.label == label
    }

    private val session = Session(ServerSettings(baseUrl = "http://nvr.lan:5000/"), onTokenRenewed = {})
    private val imageLoader = ImageLoader(ApplicationProvider.getApplicationContext())

    private val item = ReviewItem(
        id = "1",
        camera = "driveway",
        startTime = 1_700_000_000.0,
        endTime = 1_700_000_042.0,
        severity = "alert",
        thumbPath = "/media/frigate/clips/review/thumb-driveway-1.webp",
        data = ReviewData(objects = listOf("person"), zones = listOf("front_yard")),
    )

    private fun showRow(fontScale: Float) = show(fontScale) {
        ReviewRow(item, "Driveway", session, imageLoader, onClick = {})
    }

    private val row = SemanticsMatcher("the review row") { SemanticsActions.OnClick in it.config }

    @Test
    fun aReviewRowKeepsItsHeightAtTheUsualSize() {
        showRow(fontScale = 1f)
        // The 68dp picture and 8dp of padding above and below.
        compose.onNode(row).assertHeightIsEqualTo(84.dp)
    }

    @Test
    fun aReviewRowGrowsWithLargeText() {
        var needed = 0.dp
        show(fontScale = 2f) {
            // Its two lines of text as tall as they are drawn, the 4dp between them and the padding.
            val measurer = rememberTextMeasurer()
            val typography = MaterialTheme.typography
            val title = measurer.measure("Person", typography.bodyLarge).size.height
            val where = measurer.measure("Driveway", typography.bodyMedium).size.height
            val lines = title + where
            needed = with(LocalDensity.current) { lines.toDp() } + 4.dp + 16.dp
            ReviewRow(item, "Driveway", session, imageLoader, onClick = {})
        }

        assertTrue("Taller than the picture: $needed", needed > 84.dp)
        compose.onNode(row).assertHeightIsAtLeast(needed)
        compose.onNodeWithContentDescription("Person alert", substring = true).assertExists()
    }

    @Test
    fun aNarrowRowOfFiguresStillStacks() {
        show(fontScale = 1f) {
            StatRow(Modifier.width(150.dp)) {
                Stat("Alerts", "12", Color.Red)
                Stat("Detections", "140", Color.Yellow)
            }
        }
        assertTrue(top("Detections") > top("Alerts"))
    }

    private fun assertSeveritySegmentReadable(label: String) {
        val segment = compose.onNodeWithText(label)
        segment.assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        val textLayout = layout(label)
        assertFalse("$label has visual overflow", textLayout.hasVisualOverflow)
        assertTrue("$label is cut off", fits(label))
        (0 until textLayout.lineCount).forEach { line ->
            assertFalse("$label is ellipsized on line $line", textLayout.isLineEllipsized(line))
        }
        val segmentBounds = segment.getUnclippedBoundsInRoot()
        val textBounds = compose.onNodeWithText(label, useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertTrue("$label left clipped: $textBounds inside $segmentBounds", textBounds.left >= segmentBounds.left)
        assertTrue("$label right clipped: $textBounds inside $segmentBounds", textBounds.right <= segmentBounds.right)
        assertTrue("$label top clipped: $textBounds inside $segmentBounds", textBounds.top >= segmentBounds.top)
        assertTrue("$label bottom clipped: $textBounds inside $segmentBounds", textBounds.bottom <= segmentBounds.bottom)
    }

    private fun assertSeverityRadioSemantics(labels: List<String>, selectedLabel: String) {
        val radioRole = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)
        val group = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.SelectableGroup)).fetchSemanticsNode()
        val actualOrder = group.children.map { child ->
            child.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }.orEmpty()
        }
        assertEquals("Segments keep Alerts, Detections, All reading order regardless of selection", labels, actualOrder)
        labels.forEach { label ->
            val segment = compose.onNodeWithText(label)
            segment.assert(radioRole).assertHasClickAction()
            if (label == selectedLabel) segment.assertIsSelected() else segment.assertIsNotSelected()
            // Each segment is one merged radio-button node with no traversal-group wrapper.
            val node = segment.fetchSemanticsNode()
            assertEquals("$label role", Role.RadioButton, node.config.getOrNull(SemanticsProperties.Role))
            assertEquals("$label selected state", label == selectedLabel, node.config.getOrNull(SemanticsProperties.Selected))
            assertNull("$label has no traversal-group flag", node.config.getOrNull(SemanticsProperties.IsTraversalGroup))
            assertTrue("$label merges its text into the radio node", node.children.isEmpty())
            val unmerged = compose.onNodeWithText(label, useUnmergedTree = true).fetchSemanticsNode()
            assertNull("$label unmerged node has no traversal-group flag", unmerged.config.getOrNull(SemanticsProperties.IsTraversalGroup))
        }
    }

    @Test
    fun severityFiltersFitWithLargeCountsAtTheUsualSize() {
        show(fontScale = 1f) {
            var selected by remember { mutableStateOf(Severity.ALL) }
            SeverityFilterRow(
                selected = selected,
                counts = ReviewCounts(alerts = 22, detections = 999, all = 1021, unreviewed = 22),
                capped = true,
                onSelect = { selected = it },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            )
        }

        val labels = listOf("Alerts 22+", "Detections 999+", "All 1021+")
        labels.forEach { label ->
            assertSeveritySegmentReadable(label)
            assertEquals("$label stays on one line", 1, layout(label).lineCount)
        }
        assertSeverityRadioSemantics(labels, selectedLabel = "All 1021+")

        val segmentBounds = labels.map { compose.onNodeWithText(it).getUnclippedBoundsInRoot() }
        assertEquals("One horizontal row", 1, segmentBounds.map { it.top }.distinct().size)
        assertTrue("Left to right", segmentBounds.zipWithNext().all { (left, right) -> right.left >= left.right - 2.dp })

        compose.onNodeWithText("Detections 999+").performClick()
        assertSeverityRadioSemantics(labels, selectedLabel = "Detections 999+")

        compose.onNodeWithText("Alerts 22+").performClick()
        assertSeverityRadioSemantics(labels, selectedLabel = "Alerts 22+")
    }

    @Test
    fun severityFiltersWrapOntoTwoLinesBeforeStacking() {
        show(fontScale = 1.5f) {
            SeverityFilterRow(
                selected = Severity.DETECTION,
                counts = ReviewCounts(alerts = 123, detections = 456, all = 579, unreviewed = 123),
                capped = false,
                onSelect = {},
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            )
        }

        val labels = listOf("Alerts 123", "Detections 456", "All 579")
        labels.forEach { assertSeveritySegmentReadable(it) }
        val detectionsLayout = layout("Detections 456")
        assertEquals("Wraps between label and count", 2, detectionsLayout.lineCount)
        assertEquals(
            "Detections",
            "Detections 456".substring(detectionsLayout.getLineStart(0), detectionsLayout.getLineEnd(0, visibleEnd = true)),
        )
        assertEquals(
            "456",
            "Detections 456".substring(detectionsLayout.getLineStart(1), detectionsLayout.getLineEnd(1, visibleEnd = true)),
        )
        val segmentBounds = labels.map { compose.onNodeWithText(it).getUnclippedBoundsInRoot() }
        assertEquals("Still one horizontal row", 1, segmentBounds.map { it.top }.distinct().size)
        assertEquals("Equal segment heights", 1, segmentBounds.map { it.bottom - it.top }.distinct().size)
    }

    @Test
    fun severityFiltersStayReadableAtTwiceTheTextSize() {
        show(fontScale = 2f) {
            SeverityFilterRow(
                selected = Severity.DETECTION,
                counts = ReviewCounts(alerts = 99, detections = 999, all = 1098, unreviewed = 99),
                capped = true,
                onSelect = {},
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            )
        }

        val labels = listOf("Alerts 99+", "Detections 999+", "All 1098+")
        labels.forEach { label ->
            assertSeveritySegmentReadable(label)
            val textLayout = layout(label)
            val parts = label.split(' ')
            assertEquals("$label splits between name and count", parts.size, textLayout.lineCount)
            parts.forEachIndexed { line, expected ->
                assertEquals(
                    expected,
                    label.substring(textLayout.getLineStart(line), textLayout.getLineEnd(line, visibleEnd = true)),
                )
            }
        }
        val segmentBounds = labels.map { compose.onNodeWithText(it).getUnclippedBoundsInRoot() }
        assertEquals("One horizontal row", 1, segmentBounds.map { it.top }.distinct().size)
        assertEquals("Equal segment heights", 1, segmentBounds.map { it.bottom - it.top }.distinct().size)
        assertTrue("Left to right", segmentBounds.zipWithNext().all { (left, right) -> right.left >= left.right - 2.dp })
    }

    @Test
    fun severityFiltersStackWhenNarrowAtTwiceTheTextSize() {
        show(fontScale = 2f) {
            SeverityFilterRow(
                selected = Severity.DETECTION,
                counts = ReviewCounts(alerts = 999, detections = 9999, all = 10998, unreviewed = 999),
                capped = true,
                onSelect = {},
                modifier = Modifier.width(280.dp),
            )
        }

        val labels = listOf("Alerts 999+", "Detections 9999+", "All 10998+")
        labels.forEach { label ->
            assertSeveritySegmentReadable(label)
            assertEquals("$label stays on one line", 1, layout(label).lineCount)
        }
        assertSeverityRadioSemantics(labels, selectedLabel = "Detections 9999+")
        val segmentBounds = labels.map { compose.onNodeWithText(it).getUnclippedBoundsInRoot() }
        assertTrue(
            "Stacked top to bottom without clipping: $segmentBounds",
            segmentBounds.zipWithNext().all { (above, below) -> below.top >= above.bottom - 2.dp },
        )
    }

    @Test
    fun severityFiltersWithoutCountsStayReadableAtTwiceTheTextSize() {
        show(fontScale = 2f) {
            SeverityFilterRow(
                selected = Severity.ALERT,
                counts = null,
                capped = false,
                onSelect = {},
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            )
        }

        val labels = listOf("Alerts", "Detections", "All")
        labels.forEach { label ->
            assertSeveritySegmentReadable(label)
            assertEquals("$label stays on one line", 1, layout(label).lineCount)
        }
        assertSeverityRadioSemantics(labels, selectedLabel = "Alerts")
    }

    @Test
    fun reviewSeverityFiltersLargeText() {
        show(fontScale = 2f) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .background(Palette.Chrome)
                    .testTag("severity filters")
                    .padding(vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                SeverityFilterRow(
                    selected = Severity.DETECTION,
                    counts = ReviewCounts(alerts = 22, detections = 999, all = 1021, unreviewed = 22),
                    capped = true,
                    onSelect = {},
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                )
                SeverityFilterRow(
                    selected = Severity.ALL,
                    counts = null,
                    capped = false,
                    onSelect = {},
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                )
                SeverityFilterRow(
                    selected = Severity.DETECTION,
                    counts = ReviewCounts(alerts = 999, detections = 9999, all = 10998, unreviewed = 999),
                    capped = true,
                    onSelect = {},
                    modifier = Modifier.padding(horizontal = 16.dp).width(280.dp),
                )
            }
        }
        compose.onNodeWithTag("severity filters").captureRoboImage(roborazziOptions = ScreenshotTest.options)
    }

    @Test
    fun reviewHeaderOtherCamerasFitsWithoutEllipsisAt360dpAndLargeText() {
        val status = "Last 24 hours · 33 alerts on other cameras"
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            val store = ReviewStore(scope) {}
            val api = FrigateApi(buildHttpClient(null, pin = null), "http://nvr.lan:5000/")
            val today = LocalDate.of(2024, 3, 8)
            val zone = ZoneId.systemDefault()
            var fontScale by mutableStateOf(1f)
            show(fontScale = 1f) {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                    ReviewDayPicker(store, api, today, zone, status)
                }
            }

            // At 360dp font scale 1.0, wraps cleanly without truncation or ellipsis.
            val normalLayout = layout(status)
            assertFalse("Header has visual overflow at font 1.0", normalLayout.hasVisualOverflow)
            assertTrue("Header text fits at font 1.0", fits(status))
            (0 until normalLayout.lineCount).forEach { line ->
                assertFalse("Line $line ellipsized at font 1.0", normalLayout.isLineEllipsized(line))
            }
            assertTrue("Fits within two lines at 360dp font 1.0", normalLayout.lineCount <= 2)

            // At 360dp font scale 2.0, still readable with no ellipsis or clipping.
            compose.runOnIdle { fontScale = 2f }
            compose.waitForIdle()
            val largeLayout = layout(status)
            assertFalse("Header has visual overflow at font 2.0", largeLayout.hasVisualOverflow)
            assertTrue("Header text fits at font 2.0", fits(status))
            (0 until largeLayout.lineCount).forEach { line ->
                assertFalse("Line $line ellipsized at font 2.0", largeLayout.isLineEllipsized(line))
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun reviewHeaderOtherCameras() {
        val status = "Last 24 hours · 33 alerts on other cameras"
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            val store = ReviewStore(scope) {}
            val api = FrigateApi(buildHttpClient(null, pin = null), "http://nvr.lan:5000/")
            val today = LocalDate.of(2024, 3, 8)
            val zone = ZoneId.systemDefault()
            show(fontScale = 1f) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .background(Palette.Chrome)
                        .testTag("review header")
                        .padding(vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    ReviewDayPicker(store, api, today, zone, status)
                    CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                        ReviewDayPicker(store, api, today, zone, status)
                    }
                }
            }
            compose.onNodeWithTag("review header").captureRoboImage(roborazziOptions = ScreenshotTest.options)
        } finally {
            scope.cancel()
        }
    }

    @Test
    @Config(qualifiers = "w411dp-h891dp-xxhdpi")
    fun reviewHeaderOtherCamerasAtPhoneWidthLargeText() {
        val status = "Last 24 hours · 43 alerts on other cameras"
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            val store = ReviewStore(scope) {}
            val api = FrigateApi(buildHttpClient(null, pin = null), "http://nvr.lan:5000/")
            val today = LocalDate.of(2024, 3, 8)
            val zone = ZoneId.systemDefault()
            show(fontScale = 2f) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .background(Palette.Chrome)
                        .testTag("review header 411dp")
                        .padding(vertical = 8.dp),
                ) {
                    ReviewDayPicker(store, api, today, zone, status)
                }
            }
            val textLayout = layout(status)
            assertFalse("Header has visual overflow at 411dp font 2.0", textLayout.hasVisualOverflow)
            assertTrue("Header text fits at 411dp font 2.0", fits(status))
            (0 until textLayout.lineCount).forEach { line ->
                assertFalse("Line $line ellipsized at 411dp font 2.0", textLayout.isLineEllipsized(line))
            }
            val buttonBounds = compose.onNodeWithText(status).getUnclippedBoundsInRoot()
            val textBounds = compose.onNodeWithText(status, useUnmergedTree = true).getUnclippedBoundsInRoot()
            assertTrue(
                "Header text stays inset from button right edge: $textBounds inside $buttonBounds",
                textBounds.right <= buttonBounds.right - 7.dp,
            )
            compose.onNodeWithTag("review header 411dp").captureRoboImage(roborazziOptions = ScreenshotTest.options)
        } finally {
            scope.cancel()
        }
    }
}
