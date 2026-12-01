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
                assertEquals(MainActivity::class.java.name, intent.component?.className)
                val shortcut = requireNotNull(ShortcutTarget.from(intent))
                nav.push(Overlay.Health)
                assertTrue(shortcut.open(nav, emptyMap(), 500))
                actions += shortcut.action
                assertEquals(Tab.REVIEW, nav.tab)
                assertEquals(if (intent.action?.endsWith("SEARCH") == true) listOf(Overlay.Search) else emptyList(), nav.overlays)
            }
        }
        assertEquals(listOf("com.jtn.frigateviewer.REVIEW", "com.jtn.frigateviewer.SEARCH"), actions)
        assertNull(ShortcutTarget.from(Intent(Intent.ACTION_MAIN)))
    }

    @Test
    fun onlyOneRecentCameraIsPublishedAndAnOldShortcutFallsBackToTheCameraList() {
        val recent = RecentTimeline(context)
        val manager = context.getSystemService(ShortcutManager::class.java)
        val cameras = mapOf("owner-a-first" to "first", "owner-a-second" to "second")
        recent.update("owner-a-first", cameras.keys)
        recent.update("owner-a-second", cameras.keys)
        val target = requireNotNull(ShortcutTarget.from(manager.dynamicShortcuts.single().intent))
        assertTrue(target.open(nav, cameras, now = 500))
        assertEquals(listOf(Overlay.Timeline("second", 200)), nav.overlays)
        assertFalse(target.open(nav, mapOf("owner-b-second" to "second"), now = 500))
        assertEquals(Tab.CAMERAS, nav.tab)
        assertTrue(nav.overlays.isEmpty())
        recent.update(null, setOf("owner-a-first"))
        assertTrue(manager.dynamicShortcuts.isEmpty())
    }
}
