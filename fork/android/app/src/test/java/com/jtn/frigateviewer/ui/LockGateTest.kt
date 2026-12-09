package com.jtn.frigateviewer.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.window.PopupPositionProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The app lock covers the screens without closing them, and holds them paused meanwhile. */
@RunWith(RobolectricTestRunner::class)
class LockGateTest {
    @get:Rule val compose = createComposeRule()

    private var locked by mutableStateOf(true)
    private var taps = 0
    private var lifecycle: Lifecycle? = null

    /** A screen with state of its own, a full-size button, and the lifecycle it is given. */
    private fun show() {
        compose.setContent {
            LockGate(isLocked = { locked }, lock = { Text("Locked") }) {
                lifecycle = LocalLifecycleOwner.current.lifecycle
                var count by remember { mutableIntStateOf(0) }
                Box(Modifier.fillMaxSize()) {
                    Button(
                        onClick = {
                            taps++
                            count++
                        },
                        Modifier.fillMaxSize(),
                    ) { Text("Count $count") }
                }
            }
        }
    }

    @Test
    fun whileLockedTheScreensBeneathCannotBeReadOrTouched() {
        show()

        compose.onNodeWithText("Locked").assertExists()
        compose.onNodeWithText("Count 0").assertDoesNotExist()
        compose.onRoot().performTouchInput { click(center) }
        compose.runOnIdle { assertEquals(0, taps) }
    }

    @Test
    fun whileLockedTheScreensAreHeldStoppedAndResumeOnUnlock() {
        show()
        compose.runOnIdle { assertEquals(Lifecycle.State.CREATED, lifecycle?.currentState) }

        locked = false

        compose.runOnIdle { assertEquals(Lifecycle.State.RESUMED, lifecycle?.currentState) }
        compose.onNodeWithText("Locked").assertDoesNotExist()
    }

    @Test
    fun unlockingKeepsWhatTheScreensHeld() {
        locked = false
        show()
        compose.onNodeWithText("Count 0").performClick()
        compose.onNodeWithText("Count 1").assertExists()

        locked = true
        compose.onNodeWithText("Count 1").assertDoesNotExist()
        compose.runOnIdle { assertEquals(Lifecycle.State.CREATED, lifecycle?.currentState) }
        locked = false

        compose.onNodeWithText("Count 1").assertExists()
        compose.runOnIdle { assertEquals(Lifecycle.State.RESUMED, lifecycle?.currentState) }
    }

    @Test
    fun anOpenAlertDialogIsHiddenAndUnclickableWhileLockedAndReturnsOnUnlock() {
        locked = false
        var confirmed = 0
        compose.setContent {
            LockGate(isLocked = { locked }, lock = { Text("Locked") }) {
                LockAwareAlertDialog(
                    onDismissRequest = {},
                    title = { Text("Delete clip?") },
                    confirmButton = {
                        TextButton(onClick = { confirmed++ }) { Text("Delete") }
                    },
                )
            }
        }
        compose.onNodeWithText("Delete clip?").assertExists()
        compose.onNodeWithText("Delete").assertExists()

        locked = true
        compose.onNodeWithText("Locked").assertExists()
        compose.onNodeWithText("Delete clip?").assertDoesNotExist()
        compose.onNodeWithText("Delete").assertDoesNotExist()
        compose.onRoot().performTouchInput { click(center) }
        compose.runOnIdle { assertEquals(0, confirmed) }

        locked = false
        compose.onNodeWithText("Delete clip?").assertExists()
        compose.onNodeWithText("Delete").performClick()
        compose.runOnIdle { assertEquals(1, confirmed) }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Test
    fun anOpenBottomSheetIsHiddenAndUnclickableWhileLockedAndReturnsOnUnlock() {
        locked = false
        var actionTaps = 0
        compose.setContent {
            LockGate(isLocked = { locked }, lock = { Text("Locked") }) {
                LockAwareModalBottomSheet(onDismissRequest = {}, skipPartiallyExpanded = true) {
                    Button(onClick = { actionTaps++ }) { Text("Sheet action") }
                }
            }
        }
        compose.onNodeWithText("Sheet action").assertExists()

        locked = true
        compose.onNodeWithText("Locked").assertExists()
        compose.onNodeWithText("Sheet action").assertDoesNotExist()
        compose.onRoot().performTouchInput { click(center) }
        compose.runOnIdle { assertEquals(0, actionTaps) }

        locked = false
        compose.onNodeWithText("Sheet action").assertExists()
        compose.onNodeWithText("Sheet action").performClick()
        compose.runOnIdle { assertEquals(1, actionTaps) }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Test
    fun openDialogsDatePickersAndPopupsAreHiddenWhileLockedAndReturnOnUnlock() {
        locked = false
        var dialogTaps = 0
        var pickerTaps = 0
        var popupTaps = 0
        var kind by mutableStateOf("dialog")
        val origin = object : PopupPositionProvider {
            override fun calculatePosition(
                anchorBounds: IntRect,
                windowSize: IntSize,
                layoutDirection: LayoutDirection,
                popupContentSize: IntSize,
            ): IntOffset = IntOffset.Zero
        }
        compose.setContent {
            LockGate(isLocked = { locked }, lock = { Text("Locked") }) {
                when (kind) {
                    "dialog" -> LockAwareDialog(onDismissRequest = {}) {
                        Button(onClick = { dialogTaps++ }) { Text("Dialog action") }
                    }
                    "picker" -> LockAwareDatePickerDialog(
                        onDismissRequest = {},
                        confirmButton = { TextButton(onClick = { pickerTaps++ }) { Text("Pick date") } },
                    ) { Text("Picker body") }
                    "popup" -> LockAwarePopup(popupPositionProvider = origin, onDismissRequest = {}) {
                        Button(onClick = { popupTaps++ }) { Text("Popup action") }
                    }
                }
            }
        }

        // Plain Dialog
        compose.onNodeWithText("Dialog action").assertExists()
        locked = true
        compose.onNodeWithText("Dialog action").assertDoesNotExist()
        locked = false
        compose.onNodeWithText("Dialog action").performClick()
        compose.runOnIdle { assertEquals(1, dialogTaps) }

        // DatePickerDialog
        kind = "picker"
        compose.onNodeWithText("Pick date").assertExists()
        locked = true
        compose.onNodeWithText("Pick date").assertDoesNotExist()
        compose.onNodeWithText("Picker body").assertDoesNotExist()
        locked = false
        compose.onNodeWithText("Pick date").performClick()
        compose.runOnIdle { assertEquals(1, pickerTaps) }

        // Popup
        kind = "popup"
        compose.onNodeWithText("Popup action").assertExists()
        locked = true
        compose.onNodeWithText("Popup action").assertDoesNotExist()
        locked = false
        compose.onNodeWithText("Popup action").performClick()
        compose.runOnIdle { assertEquals(1, popupTaps) }
    }

    @Test
    fun anInnerUnlockedGateDoesNotUncoverPopupsBehindALockedOuterGate() {
        var outerLocked by mutableStateOf(true)
        var innerLocked by mutableStateOf(false)
        var confirmed = 0
        compose.setContent {
            LockGate(isLocked = { outerLocked }, lock = { Text("Outer locked") }) {
                LockGate(isLocked = { innerLocked }, lock = { Text("Inner locked") }) {
                    LockAwareAlertDialog(
                        onDismissRequest = {},
                        title = { Text("Nested dialog") },
                        confirmButton = { TextButton(onClick = { confirmed++ }) { Text("Confirm nested") } },
                    )
                }
            }
        }

        // Outer is locked, inner is unlocked: dialog must stay hidden.
        compose.onNodeWithText("Outer locked").assertExists()
        compose.onNodeWithText("Nested dialog").assertDoesNotExist()
        compose.onNodeWithText("Confirm nested").assertDoesNotExist()
        assertEquals(0, confirmed)

        // Unlock outer while inner is unlocked: dialog appears.
        outerLocked = false
        compose.onNodeWithText("Nested dialog").assertExists()

        // Lock inner while outer is unlocked: dialog hides again.
        innerLocked = true
        compose.onNodeWithText("Inner locked").assertExists()
        compose.onNodeWithText("Nested dialog").assertDoesNotExist()

        // Unlock inner: dialog returns and works.
        innerLocked = false
        compose.onNodeWithText("Confirm nested").performClick()
        compose.runOnIdle { assertEquals(1, confirmed) }
    }

    @Test
    fun everyWindowCreatingPopupInAppUsesLockAwareWrappers() {
        val forbidden = listOf(
            "androidx.compose.material3.AlertDialog",
            "androidx.compose.material3.BasicAlertDialog",
            "androidx.compose.material3.DatePickerDialog",
            "androidx.compose.material3.DropdownMenu",
            "androidx.compose.material3.ModalBottomSheet",
            "androidx.compose.ui.window.Dialog",
            "androidx.compose.ui.window.Popup",
        )
        val importPattern = Regex("""^\s*import\s+([A-Za-z0-9_.]+)""")
        val violations = mutableListOf<String>()
        val sourceRoot = File("src/main/java")
        assertTrue("src/main/java must exist", sourceRoot.isDirectory)
        sourceRoot.walkTopDown().filter { it.isFile && it.extension == "kt" && it.name != "LockAwarePopups.kt" }.forEach { file ->
            file.readLines().forEachIndexed { index, line ->
                val imported = importPattern.find(line)?.groupValues?.get(1)
                if (imported != null && imported in forbidden) {
                    violations += "${file.path}:${index + 1} imports $imported"
                }
                forbidden.forEach { fqn ->
                    if (line.contains("$fqn(")) {
                        violations += "${file.path}:${index + 1} calls $fqn directly"
                    }
                }
            }
        }
        assertEquals("Use LockAware* wrappers in LockAwarePopups.kt instead of raw Compose windows", emptyList<String>(), violations)
    }
}
