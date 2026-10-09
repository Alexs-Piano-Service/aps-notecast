package com.alexanderpeppe.pianobeam.ui

import android.graphics.Bitmap
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ArtworkBitmapLoaderTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun oversizedArtworkHasBoundedDimensionsAndPixelCount() {
        listOf(100_000 to 100_000, Int.MAX_VALUE to 1, 1 to Int.MAX_VALUE, 8192 to 8192).forEach { (width, height) ->
            val sample = artworkSampleSize(width, height, Int.MAX_VALUE, Int.MAX_VALUE)
            val decodedWidth = (width.toLong() + sample - 1) / sample
            val decodedHeight = (height.toLong() + sample - 1) / sample
            assertTrue(decodedWidth <= 4096 && decodedHeight <= 4096)
            assertTrue(decodedWidth * decodedHeight <= 4L * 1024 * 1024)
        }
    }

    @Test
    fun samplingFitsArtworkInsideTheDisplayWithoutUpscaling() {
        assertEquals(4, artworkSampleSize(4000, 2000, 1000, 1000))
        assertEquals(4, artworkSampleSize(2000, 4000, 1000, 1000))
        assertEquals(1, artworkSampleSize(400, 200, 1000, 1000))
    }

    @Test
    fun missingAndCorruptArtworkDoNotThrow() {
        assertNull(decodeArtworkBitmap(File(temporaryFolder.root, "missing.jpg"), 100, 100))
        val corrupt = temporaryFolder.newFile("corrupt.jpg").apply { writeText("not an image") }
        assertNull(decodeArtworkBitmap(corrupt, 100, 100))
    }

    @Test
    fun validArtworkIsDecoded() {
        val file = temporaryFolder.newFile("cover.png")
        val source = Bitmap.createBitmap(80, 40, Bitmap.Config.ARGB_8888)
        file.outputStream().use { source.compress(Bitmap.CompressFormat.PNG, 100, it) }
        source.recycle()
        val decoded = decodeArtworkBitmap(file, 100, 100)
        assertNotNull(decoded)
        assertEquals(80, decoded!!.width)
        assertEquals(40, decoded.height)
        decoded.recycle()
    }
}
