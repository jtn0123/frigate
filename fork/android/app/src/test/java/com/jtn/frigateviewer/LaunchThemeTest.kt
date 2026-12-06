package com.jtn.frigateviewer

import android.content.Context
import android.content.res.Configuration
import android.util.TypedValue
import androidx.compose.ui.graphics.toArgb
import androidx.test.core.app.ApplicationProvider
import com.jtn.frigateviewer.ui.AppTheme
import com.jtn.frigateviewer.ui.colorScheme
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class LaunchThemeTest {
    @Test
    @Config(sdk = [32])
    fun splashAndFirstSurfaceMatchForEveryPaletteInBothSystemModes() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        for (mode in listOf(Configuration.UI_MODE_NIGHT_NO, Configuration.UI_MODE_NIGHT_YES)) {
            val context = app.createConfigurationContext(Configuration().apply { uiMode = mode })
            for (palette in AppTheme.entries) {
                val theme = context.resources.newTheme().apply { applyStyle(palette.launchStyle, true) }
                val splash = TypedValue()
                check(theme.resolveAttribute(android.R.attr.windowSplashScreenBackground, splash, true))
                assertEquals(palette.id, colorScheme(palette.colors).surface.toArgb(), splash.data)
            }
        }
    }

    @Test
    @Config(sdk = [30])
    fun legacyWindowWaitsForTheThemedActivity() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val theme = app.resources.newTheme().apply { applyStyle(R.style.Theme_FrigateViewer_Launch, true) }
        val previewDisabled = TypedValue()
        check(theme.resolveAttribute(android.R.attr.windowDisablePreview, previewDisabled, true))
        assertEquals(true, previewDisabled.data != 0)
    }
}
