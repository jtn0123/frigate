package com.jtn.frigateviewer.data

import org.junit.Assert.assertEquals
import org.junit.Test

/** Power-of-two sample size selection for bounded bitmap decodes. */
class ImageDecodeTest {
    @Test
    fun imagesWithinBoundsDecodeAtFullResolution() {
        assertEquals(1, bitmapSampleSize(640, 360, maxWidth = 960, maxHeight = 360))
        assertEquals(1, bitmapSampleSize(1280, 720, maxWidth = 1920, maxHeight = 720))
        assertEquals(1, bitmapSampleSize(96, 54, maxWidth = 480, maxHeight = 180))
    }

    @Test
    fun oversizedImagesPickAPowerOfTwoSampleSize() {
        assertEquals(8, bitmapSampleSize(4_000, 3_000, maxWidth = 960, maxHeight = 360))
        assertEquals(16, bitmapSampleSize(4_000, 3_000, maxWidth = 480, maxHeight = 180))
        assertEquals(4, bitmapSampleSize(4_000, 3_000, maxWidth = 1920, maxHeight = 720))
        assertEquals(2, bitmapSampleSize(2_400, 360, maxWidth = 960, maxHeight = 360))
        assertEquals(8, bitmapSampleSize(8_192, 200, maxWidth = 960, maxHeight = 360))
        assertEquals(8, bitmapSampleSize(2_160, 3_840, maxWidth = 960, maxHeight = 360))
    }
}
