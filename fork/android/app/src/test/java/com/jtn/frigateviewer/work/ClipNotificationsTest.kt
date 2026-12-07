package com.jtn.frigateviewer.work

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.jtn.frigateviewer.data.ClipRequest
import com.jtn.frigateviewer.data.Failure
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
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
    private val clock = Clock.fixed(Instant.parse("2025-07-08T12:00:00Z"), ZoneId.systemDefault())
    private val notifications by lazy { ClipNotifications(context, clock) }
    private val manager by lazy { context.getSystemService(NotificationManager::class.java) }
    private val request =
        ClipRequest("r1", "driveway", 1_699_999_995, 1_700_000_025, "Driveway 2023-11-14 22.13.20", cameraLabel = "Driveway")

    @Test
    fun blankExportNameUsesTheCameraLabel() {
        val clip = request.copy(name = " ", existingExportId = "export-id")
        val notification = notifications.progress(clip, false).notification
        val title = notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString()
        org.junit.Assert.assertTrue(title.contains("2023") && title.endsWith(" · Driveway"))
        val later = notifications.progress(clip.copy(start = clip.start + 1), false).notification
        org.junit.Assert.assertNotEquals(title, later.extras.getCharSequence(Notification.EXTRA_TITLE))
    }

    @Before
    fun allowNotifications() {
        shadowOf(context as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun assertPrivateWithGenericPublicVersion(notification: Notification, expectedPublicTitle: String) {
        assertEquals(Notification.VISIBILITY_PRIVATE, notification.visibility)
        val title = notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString()
        org.junit.Assert.assertTrue(title.endsWith(" · 30 s · Driveway"))
        val publicVersion = notification.publicVersion
        assertNotNull("Expected a generic public version for the lock screen", publicVersion)
        assertEquals(expectedPublicTitle, publicVersion.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString())
        assertNull(publicVersion.extras.getCharSequence(Notification.EXTRA_TEXT))
    }

    @Test
    fun aWorkerUsesThePhoneClockAndAnAbsoluteDayEvenForTodaysClip() {
        val at = LocalDate.now(clock).atTime(15, 30).atZone(java.time.ZoneId.systemDefault()).toEpochSecond()
        val clip = request.copy(start = at, end = at + 300)
        val setting = android.provider.Settings.System.TIME_12_24
        val resolver = context.contentResolver
        val previous = android.provider.Settings.System.getString(resolver, setting)
        try {
            listOf("24" to "15:30", "12" to "3:30").forEach { (settingValue, time) ->
                android.provider.Settings.System.putString(resolver, setting, settingValue)
                val title = notifications.progress(clip, false).notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString()
                val day = com.jtn.frigateviewer.ui.clipDay(
                    LocalDate.now(clock),
                    relative = false,
                    clock = clock,
                ).resolve(context.resources)
                org.junit.Assert.assertTrue(title.startsWith("$day $time"))
                org.junit.Assert.assertTrue(title.endsWith(" · 5 min · Driveway"))
            }
        } finally {
            android.provider.Settings.System.putString(resolver, setting, previous)
        }
    }

    @Test
    fun savedServerRangeUsesSecondsAndLengthOnThePrivateNotification() {
        val start = Instant.parse("2026-12-07T00:30:00Z")
        val clip = ClipRequest(
            "item",
            "street",
            start.epochSecond,
            0,
            "street 2026-12-06 16:30:00 2026-12-06 16:31:35",
            "id",
            "Street",
        )
        val phone = Clock.fixed(start, ZoneId.of("America/Los_Angeles"))
        val setting = android.provider.Settings.System.TIME_12_24
        val resolver = context.contentResolver
        val previous = android.provider.Settings.System.getString(resolver, setting)
        try {
            for ((settingValue, hours24) in listOf("24" to true, "12" to false)) {
                android.provider.Settings.System.putString(resolver, setting, settingValue)
                ClipNotifications(context, phone).saved(clip, "content://media/video/1")
                val posted = shadowOf(manager).allNotifications.single()
                val title = posted.extras.getCharSequence(Notification.EXTRA_TITLE).toString()
                val patterns = com.jtn.frigateviewer.ui.timePatterns(hours24)
                val at = start.atZone(phone.zone)
                val day = com.jtn.frigateviewer.ui.clipDay(at.toLocalDate(), patterns, relative = false, clock = phone)
                    .resolve(context.resources)
                val expected = "$day ${at.format(patterns.clock)} · 1 min 35 s · Street"
                assertEquals(expected, title)
                assertEquals("Clip saved", posted.publicVersion.extras.getCharSequence(Notification.EXTRA_TITLE))
            }
        } finally {
            android.provider.Settings.System.putString(resolver, setting, previous)
        }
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
        notifications.failed(request, Failure.Other)

        val posted = shadowOf(manager).allNotifications.single()
        assertPrivateWithGenericPublicVersion(posted, "Clip failed")
    }
}
