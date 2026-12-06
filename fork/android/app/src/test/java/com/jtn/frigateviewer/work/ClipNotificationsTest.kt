package com.jtn.frigateviewer.work

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.jtn.frigateviewer.data.ClipRequest
import com.jtn.frigateviewer.data.Failure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/** Clip notifications keep camera and clip names off the lock screen with generic public versions. */
@RunWith(RobolectricTestRunner::class)
class ClipNotificationsTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val notifications by lazy { ClipNotifications(context) }
    private val manager by lazy { context.getSystemService(NotificationManager::class.java) }
    private val request =
        ClipRequest("r1", "driveway", 1_699_999_995, 1_700_000_025, "Driveway 2023-11-14 22.13.20", cameraLabel = "Driveway")

    @Before
    fun allowNotifications() {
        shadowOf(context as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun assertPrivateWithGenericPublicVersion(notification: Notification, expectedPublicTitle: String) {
        assertEquals(Notification.VISIBILITY_PRIVATE, notification.visibility)
        val title = notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString()
        org.junit.Assert.assertTrue(title.startsWith("Driveway · ") && title.endsWith(" · 0:30"))
        val publicVersion = notification.publicVersion
        assertNotNull("Expected a generic public version for the lock screen", publicVersion)
        assertEquals(expectedPublicTitle, publicVersion.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString())
        assertNull(publicVersion.extras.getCharSequence(Notification.EXTRA_TEXT))
    }

    @Test
    fun progressNotificationsHideClipNameOnLockScreen() {
        val preparing = notifications.progress(request, downloading = false).notification
        val downloading = notifications.progress(request, downloading = true).notification

        assertPrivateWithGenericPublicVersion(preparing, "Saving clip")
        assertPrivateWithGenericPublicVersion(downloading, "Saving clip")
    }

    @Test
    fun savedNotificationHidesClipNameOnLockScreen() {
        notifications.saved(request, "content://media/external/video/media/7")

        val posted = shadowOf(manager).allNotifications.single()
        assertPrivateWithGenericPublicVersion(posted, "Clip saved")
    }

    @Test
    fun failedNotificationHidesClipNameAndReasonOnLockScreen() {
        notifications.failed(request, Failure.Other("No recordings found"))

        val posted = shadowOf(manager).allNotifications.single()
        assertPrivateWithGenericPublicVersion(posted, "Clip failed")
    }
}
