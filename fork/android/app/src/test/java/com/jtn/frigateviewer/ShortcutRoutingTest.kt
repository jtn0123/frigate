package com.jtn.frigateviewer

import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutManager
import android.util.Xml
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import com.jtn.frigateviewer.ui.Navigator
import com.jtn.frigateviewer.ui.Overlay
import com.jtn.frigateviewer.ui.Tab
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.xmlpull.v1.XmlPullParser

@RunWith(RobolectricTestRunner::class)
class ShortcutRoutingTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val nav = Navigator(SavedStateHandle())

    @Test
    fun manifestIntentsOpenReviewAndSearchInTheInstalledBuild() {
        val actions = mutableListOf<String>()
        context.resources.getXml(R.xml.shortcuts).use { xml ->
            while (xml.next() != XmlPullParser.END_DOCUMENT) {
                if (xml.eventType != XmlPullParser.START_TAG || xml.name != "intent") continue
                val intent = Intent.parseIntent(context.resources, xml, Xml.asAttributeSet(xml))
                assertEquals(context.packageName, intent.component?.packageName)
                assertEquals(ShortcutActivity::class.java.name, intent.component?.className)
                val warm = ShortcutActivity.viewerIntent(context, intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK))
                assertEquals(MainActivity::class.java.name, warm.component?.className)
                assertEquals(0, warm.flags and Intent.FLAG_ACTIVITY_CLEAR_TASK)
                assertTrue(warm.flags and Intent.FLAG_ACTIVITY_SINGLE_TOP != 0)
                val shortcut = requireNotNull(ShortcutTarget.from(warm))
                nav.push(Overlay.Health)
                assertTrue(shortcut.open(nav, emptyMap(), 500))
                actions += shortcut.action
                assertEquals(Tab.REVIEW, nav.tab)
                assertEquals(if (intent.action?.endsWith("SEARCH") == true) listOf(Overlay.Search) else emptyList(), nav.overlays)
            }
        }
        assertEquals(listOf("com.jtn.frigateviewer.REVIEW", "com.jtn.frigateviewer.SEARCH"), actions)
        assertNull(ShortcutTarget.from(Intent(Intent.ACTION_MAIN)))
        for (action in actions + "com.jtn.frigateviewer.RECENT_TIMELINE") {
            val history = Intent(action).setIdentifier("old").addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)
            assertNull(ShortcutTarget.from(history))
            assertEquals(Intent.ACTION_MAIN, ShortcutActivity.viewerIntent(context, history).action)
        }
    }

    @Test
    fun aTimelineLookupHasADeadline() = runTest {
        assertFalse(awaitShortcutRefresh(nav, nav.revision) { false })
    }

    @Test
    fun onlyOneRecentCameraIsPublishedAndAnOldShortcutFallsBackToTheCameraList() = runBlocking {
        val recent = RecentTimeline(context)
        val manager = context.getSystemService(ShortcutManager::class.java)
        val cameras = mapOf("owner-a-first" to "first", "owner-a-second" to "second")
        recent.publish("owner-a-first", cameras.keys)
        recent.publish("owner-a-second", cameras.keys)
        val target = requireNotNull(ShortcutTarget.from(manager.dynamicShortcuts.single().intent))
        assertTrue(target.open(nav, cameras, now = 500))
        assertEquals(listOf(Overlay.Timeline("second", 200, rolling = true)), nav.overlays)
        assertFalse(target.open(nav, mapOf("owner-b-second" to "second"), now = 500))
        assertEquals(Tab.CAMERAS, nav.tab)
        assertTrue(nav.overlays.isEmpty())
        recent.publish(null, setOf("owner-a-first"))
        assertTrue(manager.dynamicShortcuts.isEmpty())
    }
}
