package com.jtn.frigateviewer.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.VideocamOff
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onRoot
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import com.jtn.frigateviewer.R
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h891dp-xxhdpi")
class TimelineScreenshotTest {
    @get:Rule val compose = createComposeRule()

    private val options = RoborazziOptions(
        compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0.005f),
    )

    @Test
    fun timelineGap() {
        compose.setContent {
            FrigateTheme {
                Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f)) {
                    TimelineVideoMessage(
                        icon = Icons.Outlined.VideocamOff,
                        iconTint = Color.White.copy(alpha = 0.72f),
                        message = stringResource(R.string.timeline_no_recording_at_time),
                        actionLabel = stringResource(R.string.timeline_go_to_last),
                        onAction = {},
                    )
                }
            }
        }
        compose.onRoot().captureRoboImage(roborazziOptions = options)
    }

    @Test
    fun timelineUnreachable() {
        compose.setContent {
            FrigateTheme {
                Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f)) {
                    VodError(
                        error = uiText(R.string.status_cant_reach),
                        onRetry = {},
                        modifier = Modifier.fillMaxSize(),
                        icon = Icons.Outlined.CloudOff,
                    )
                }
            }
        }
        compose.onRoot().captureRoboImage(roborazziOptions = options)
    }
}
