package com.example.comiclab.ebook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EbookReaderProgressMapperTest {

    @Test
    fun toSliderMapsChapterAndScrollPositionAcrossWholeBook() {
        assertEquals(0, EbookReaderProgressMapper.toSlider(EbookProgress(0, 0f), 4))
        assertEquals(375, EbookReaderProgressMapper.toSlider(EbookProgress(1, 0.5f), 4))
        assertEquals(1_000, EbookReaderProgressMapper.toSlider(EbookProgress(3, 1f), 4))
    }

    @Test
    fun toSliderUsesStartForMissingProgressAndEmptyBooks() {
        assertEquals(0, EbookReaderProgressMapper.toSlider(null, 3))
        assertEquals(0, EbookReaderProgressMapper.toSlider(EbookProgress(1, 0.5f), 0))
        assertEquals(0, EbookReaderProgressMapper.toSlider(EbookProgress(1, 0.5f), -2))
    }

    @Test
    fun toSliderClampsProgressToBookBoundaries() {
        assertEquals(0, EbookReaderProgressMapper.toSlider(EbookProgress(-2, -0.5f), 3))
        assertEquals(1_000, EbookReaderProgressMapper.toSlider(EbookProgress(8, 1.5f), 3))
    }

    @Test
    fun fromSliderClampsSliderAndMapsToChapterFraction() {
        assertEquals(EbookProgress(0, 0f), EbookReaderProgressMapper.fromSlider(-5, 4))
        assertEquals(EbookProgress(1, 0.5f), EbookReaderProgressMapper.fromSlider(375, 4))
        assertEquals(EbookProgress(3, 1f), EbookReaderProgressMapper.fromSlider(1_005, 4))
    }

    @Test
    fun fromSliderReturnsOriginForEmptyBooks() {
        assertEquals(EbookProgress(0, 0f), EbookReaderProgressMapper.fromSlider(500, 0))
        assertEquals(EbookProgress(0, 0f), EbookReaderProgressMapper.fromSlider(500, -1))
    }

    @Test
    fun clampToBookClampsBothChapterAndFraction() {
        assertEquals(
            EbookProgress(0, 0f),
            EbookReaderProgressMapper.clampToBook(EbookProgress(-1, -0.25f), 3)
        )
        assertEquals(
            EbookProgress(2, 1f),
            EbookReaderProgressMapper.clampToBook(EbookProgress(8, 1.25f), 3)
        )
        assertEquals(
            EbookProgress(0, 0f),
            EbookReaderProgressMapper.clampToBook(EbookProgress(8, 1.25f), 0)
        )
    }

    @Test
    fun completionAndDisplayPercentNeverRoundUpToHundredBeforeTrueBookEnd() {
        // 100 chapters, last chapter at 60% (99.6%): incomplete, capped at 99%.
        val partial100 = EbookProgress(99, 0.6f)
        assertFalse(EbookReaderProgressMapper.isCompleted(partial100, 100))
        assertEquals(99, EbookReaderProgressMapper.displayPercent(partial100, 100))
        assertEquals(
            EbookReadingProgressDisplay(sliderProgress = 996, sliderMax = 1_000, displayPercent = 99, isCompleted = false),
            EbookReaderProgressMapper.toDisplayProgress(partial100, 100)
        )

        // 3000 chapters, start of last chapter (99.967%): incomplete, capped at 99%, bar < 1000, slider mapping unchanged.
        val startLast3000 = EbookProgress(2_999, 0f)
        assertEquals(1_000, EbookReaderProgressMapper.toSlider(startLast3000, 3_000))
        assertFalse(EbookReaderProgressMapper.isCompleted(startLast3000, 3_000))
        assertEquals(99, EbookReaderProgressMapper.displayPercent(startLast3000, 3_000))
        assertEquals(
            EbookReadingProgressDisplay(sliderProgress = 999, sliderMax = 1_000, displayPercent = 99, isCompleted = false),
            EbookReaderProgressMapper.toDisplayProgress(startLast3000, 3_000)
        )

        // True end of last chapter -> completed, 100%, bar 1000.
        val endLast3000 = EbookProgress(2_999, 1f)
        assertTrue(EbookReaderProgressMapper.isCompleted(endLast3000, 3_000))
        assertEquals(100, EbookReaderProgressMapper.displayPercent(endLast3000, 3_000))
        assertEquals(
            EbookReadingProgressDisplay(sliderProgress = 1_000, sliderMax = 1_000, displayPercent = 100, isCompleted = true),
            EbookReaderProgressMapper.toDisplayProgress(endLast3000, 3_000)
        )
    }
}
