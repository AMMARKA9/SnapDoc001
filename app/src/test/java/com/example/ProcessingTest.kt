package com.example

import com.example.model.EnhanceStrength
import com.example.model.QuadCorners
import com.example.processing.BidiText
import com.example.processing.DocumentProcessor
import com.example.processing.ImageFilters
import com.example.processing.TitleFromText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProcessingTest {
    @Test
    fun cornersSurviveSaveAndLoad() {
        assertEquals(QuadCorners.DefaultInset, QuadCorners.decode(QuadCorners.DefaultInset.encode()))
    }

    @Test
    fun arabicIsReversedForPdfAndNumbersAreNot() {
        assertEquals("abc 123", BidiText.toVisualOrder("abc 123"))
        assertEquals("123 باتك", BidiText.toVisualOrder("كتاب 123"))
    }

    @Test
    fun enhancementRemovesAShadow() {
        val w = 300
        val h = 300
        // Grey paper fading into shadow from left to right
        val pixels = IntArray(w * h) { i ->
            val v = 210 - (i % w) / 3
            (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        ImageFilters.naturalEnhance(pixels, w, h, EnhanceStrength.MEDIUM)
        val left = pixels[150 * w + 20] and 0xFF
        val right = pixels[150 * w + 280] and 0xFF
        assertTrue("paper should be even: $left / $right", left > 215 && right > 200)
    }

    @Test
    fun cameraPhotosKeepFullResolution() {
        // A 12MP photo must not be halved below the 2800px working size
        assertEquals(1, DocumentProcessor.sampleSizeFor(4000, 2800))
        assertEquals(2, DocumentProcessor.sampleSizeFor(8160, 2800))
    }

    @Test
    fun documentNameComesFromTheHeading() {
        assertEquals("عقد إيجار سكني", TitleFromText.suggest("--- 12\n  عقد إيجار سكني :\nالطرف الأول"))
        assertEquals(null, TitleFromText.suggest("12 / 3\n%%"))
    }
}
