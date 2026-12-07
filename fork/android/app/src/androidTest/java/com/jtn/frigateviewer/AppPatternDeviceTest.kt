package com.jtn.frigateviewer

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AppPatternDeviceTest {
    @Test
    fun everyProductionPatternCompilesOnAndroid() {
        for (pattern in AppPattern.entries) {
            assertEquals(pattern.name, pattern.source, pattern.regex.pattern)
        }
    }
}
