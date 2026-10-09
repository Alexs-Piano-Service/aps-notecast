package com.alexanderpeppe.pianobeam.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File
import kotlin.math.max

private const val MAX_ARTWORK_PIXELS = 4L * 1024 * 1024
private const val MAX_ARTWORK_EDGE = 4096

/** Decode folder images at display size, with a hard limit on bitmap memory. */
internal fun decodeArtworkBitmap(file: File, targetWidth: Int, targetHeight: Int): Bitmap? {
    return try {
        if (!file.isFile) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val options = BitmapFactory.Options().apply {
            inSampleSize = artworkSampleSize(bounds.outWidth, bounds.outHeight, targetWidth, targetHeight)
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inScaled = false
        }
        BitmapFactory.decodeFile(file.absolutePath, options)
    } catch (_: Exception) {
        null
    } catch (_: OutOfMemoryError) {
        // Album artwork is optional; a large or malformed image must not stop playback.
        null
    }
}

internal fun artworkSampleSize(width: Int, height: Int, targetWidth: Int, targetHeight: Int): Int {
    if (width <= 0 || height <= 0) return 1
    val fitRatio = max(
        width.toDouble() / targetWidth.coerceAtLeast(1),
        height.toDouble() / targetHeight.coerceAtLeast(1)
    )
    var sample = 1
    while (sample <= Int.MAX_VALUE / 2 && sample * 2.0 <= fitRatio) {
        sample *= 2
    }
    while (sample <= Int.MAX_VALUE / 2) {
        // Round up so the bound also covers decoders that round fractional dimensions up.
        val decodedWidth = (width.toLong() + sample - 1) / sample
        val decodedHeight = (height.toLong() + sample - 1) / sample
        if (decodedWidth * decodedHeight <= MAX_ARTWORK_PIXELS &&
            max(decodedWidth, decodedHeight) <= MAX_ARTWORK_EDGE
        ) {
            break
        }
        sample *= 2
    }
    return sample
}
