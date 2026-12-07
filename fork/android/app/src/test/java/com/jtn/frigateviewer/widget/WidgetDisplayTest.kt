package com.jtn.frigateviewer.widget

import android.content.Context
import android.graphics.Bitmap
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.AuthResource
import com.jtn.frigateviewer.data.Failure
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class WidgetDisplayTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun aFreshReaderRestoresBadgeStatusAndActionButRetiredChoicesDoNot() {
        val choices = WidgetChoices(context)
        choices.updateOwner("first-owner")
        val removed = WidgetContent.Failed(Failure.Http(404, null, "Camera: removed"))
        val states =
            listOf(WidgetContent.Cached(4), removed, WidgetContent.Failed(Failure.CertificateRejected), WidgetContent.LoginRedirect)
        for (state in states) {
            choices.displays[1] = state
            assertEquals(state, WidgetChoices(context).displays[1])
        }
        choices.invalidate(1)
        assertNull(choices.displays[1])
        choices.displays[1] = removed
        choices.forget(intArrayOf(1))
        assertNull(choices.displays[1])
        choices.displays[1] = removed
        choices.updateOwner("second-owner")
        assertNull(choices.displays[1])
    }

    @Test
    fun normalRefreshKeepsUpdatedAndFailuresLeadWithTheOriginalPictureTime() {
        val picture = WidgetPicture(Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888), 0, false)
        val choice = WidgetChoice("drive", "Drive")
        fun caption(state: WidgetContent, now: Long = 0) = views(context, 1, choice, state, picture, now = now)
            .apply(context, FrameLayout(context)).findViewById<TextView>(R.id.widget_status).text.toString()
        val healthy = caption(WidgetContent.Ready(picture))
        for (state in listOf(WidgetContent.Requested, WidgetContent.Refreshing)) {
            assertTrue(caption(state).endsWith(healthy))
            assertFalse(caption(state).contains("Last picture"))
        }
        val stamp = healthy.removePrefix("Updated ")
        val failure = caption(WidgetContent.Failed(Failure.Offline))
        assertEquals("$stamp · No connection", failure)
        assertEquals("Camera offline · Yesterday $stamp", caption(WidgetContent.CameraOffline(), now = TimeUnit.DAYS.toMillis(1)))
        val refused = WidgetContent.Failed(Failure.Refused(AuthResource.SNAPSHOT))
        assertEquals("$stamp · ${context.getString(R.string.widget_picture_refused)}", caption(refused))
        assertEquals("Sign in to Frigate · Picture $stamp", caption(WidgetContent.LoginRedirect))
        assertEquals("Camera offline · Picture $stamp", caption(WidgetContent.CameraOffline()))
    }
}
