package com.jtn.frigateviewer.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.core.graphics.scale
import kotlin.math.min

/**
 * Power-of-two [BitmapFactory.Options.inSampleSize] to decode a
 * [sourceWidth] x [sourceHeight] image without exceeding [maxWidth] x [maxHeight].
 */
internal fun bitmapSampleSize(sourceWidth: Int, sourceHeight: Int, maxWidth: Int, maxHeight: Int): Int {
    require(sourceWidth > 0 && sourceHeight > 0 && maxWidth > 0 && maxHeight > 0)
    val ratio = min(1.0, min(maxWidth.toDouble() / sourceWidth, maxHeight.toDouble() / sourceHeight))
    val divisor = min(Int.MAX_VALUE.toDouble(), 1.0 / ratio).toInt().coerceAtLeast(1)
    return Integer.highestOneBit(divisor)
}

/**
 * Inspect the image header before allocating pixels, decode with a matching
 * power-of-two sample size, and scale down when the sampled size still exceeds
 * [maxWidth] x [maxHeight].
 */
internal fun decodeBoundedBitmap(
    bytes: ByteArray,
    maxWidth: Int,
    maxHeight: Int,
    requireJpeg: Boolean = false,
): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    val invalidType = requireJpeg && bounds.outMimeType != "image/jpeg"
    if (invalidType || bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    val ratio = min(1.0, min(maxWidth.toDouble() / bounds.outWidth, maxHeight.toDouble() / bounds.outHeight))
    val width = (bounds.outWidth * ratio).toInt().coerceAtLeast(1)
    val height = (bounds.outHeight * ratio).toInt().coerceAtLeast(1)
    val options = BitmapFactory.Options().apply {
        inPreferredConfig = Bitmap.Config.RGB_565
        inSampleSize = bitmapSampleSize(bounds.outWidth, bounds.outHeight, maxWidth, maxHeight)
    }
    val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
    val scaled = if (decoded.width == width && decoded.height == height) decoded else decoded.scale(width, height)
    if (scaled !== decoded) decoded.recycle()
    return scaled
}
