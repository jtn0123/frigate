package com.jtn.frigateviewer.ui

import android.app.Activity
import android.view.WindowManager
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** With the app lock on, screenshots, screen recording and Recents show no camera frames, before and after Android 13. */
@RunWith(RobolectricTestRunner::class)
class RecentsTest {
    private fun secure(activity: Activity) = activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0

    @Test
    @Config(sdk = [32, 34])
    fun theWindowIsSecureOnlyWhileRequireUnlockIsEnabled() {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val activity = controller.get()
            activity.protectScreenCapture(true)
            assertEquals(true, secure(activity))
            activity.protectScreenCapture(false)
            assertEquals(false, secure(activity))
        }
    }
}
