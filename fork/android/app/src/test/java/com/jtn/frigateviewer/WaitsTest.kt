package com.jtn.frigateviewer

import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class WaitsTest {
    @Test
    fun aMainLooperEmissionCanSatisfyTheWait() {
        val state = MutableStateFlow(false)
        Handler(Looper.getMainLooper()).post { state.value = true }
        assertEquals(true, state.awaitValue("posted change", between = { runMainLooper() }) { it })
    }

    @Test
    fun aMissingEmissionNamesTheConditionAndDeadline() {
        val error = assertThrows(AssertionError::class.java) {
            MutableStateFlow(false).awaitValue("saved token", timeoutMs = 25) { it }
        }
        assertEquals("Timed out after 25 ms waiting for saved token", error.message)
    }
}
