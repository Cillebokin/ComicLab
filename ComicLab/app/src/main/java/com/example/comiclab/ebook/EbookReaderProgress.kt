package com.example.comiclab.ebook

import kotlin.math.roundToInt

data class EbookReadingProgressDisplay(
    val sliderProgress: Int,
    val sliderMax: Int,
    val displayPercent: Int,
    val isCompleted: Boolean
)

object EbookReaderProgressMapper {

    const val SLIDER_MAX = 1_000

    fun toSlider(progress: EbookProgress?, chapterCount: Int): Int {
        if (chapterCount <= 0) {
            return 0
        }

        val safeProgress = clampToBook(progress ?: EbookProgress(0, 0f), chapterCount)
        val bookPosition = (safeProgress.chapterIndex + safeProgress.scrollFraction) / chapterCount
        return (bookPosition * SLIDER_MAX).roundToInt().coerceIn(0, SLIDER_MAX)
    }

    fun isCompleted(progress: EbookProgress?, chapterCount: Int): Boolean {
        if (chapterCount <= 0 || progress == null) {
            return false
        }

        val safeProgress = clampToBook(progress, chapterCount)
        return safeProgress.chapterIndex == chapterCount - 1 && safeProgress.scrollFraction >= 1f
    }

    fun displayPercent(progress: EbookProgress?, chapterCount: Int): Int {
        if (chapterCount <= 0 || progress == null) {
            return 0
        }

        val safeProgress = clampToBook(progress, chapterCount)
        if (isCompleted(safeProgress, chapterCount)) {
            return 100
        }

        val bookFraction = (
            (safeProgress.chapterIndex + safeProgress.scrollFraction) / chapterCount.toDouble()
            ).coerceIn(0.0, 1.0)
        return (bookFraction * 100.0).roundToInt().coerceIn(0, 99)
    }

    fun toDisplayProgress(progress: EbookProgress?, chapterCount: Int): EbookReadingProgressDisplay {
        if (chapterCount <= 0 || progress == null) {
            return EbookReadingProgressDisplay(
                sliderProgress = 0,
                sliderMax = SLIDER_MAX,
                displayPercent = 0,
                isCompleted = false
            )
        }

        val safeProgress = clampToBook(progress, chapterCount)
        val completed = isCompleted(safeProgress, chapterCount)
        val slider = toSlider(safeProgress, chapterCount)
        return EbookReadingProgressDisplay(
            sliderProgress = if (completed) SLIDER_MAX else slider.coerceAtMost(SLIDER_MAX - 1),
            sliderMax = SLIDER_MAX,
            displayPercent = displayPercent(safeProgress, chapterCount),
            isCompleted = completed
        )
    }

    fun fromSlider(value: Int, chapterCount: Int): EbookProgress {
        if (chapterCount <= 0) {
            return EbookProgress(0, 0f)
        }

        val normalized = value.coerceIn(0, SLIDER_MAX).toFloat() / SLIDER_MAX
        val bookPosition = normalized * chapterCount
        if (bookPosition >= chapterCount) {
            return EbookProgress(chapterCount - 1, 1f)
        }

        val chapterIndex = bookPosition.toInt().coerceIn(0, chapterCount - 1)
        return EbookProgress(
            chapterIndex = chapterIndex,
            scrollFraction = (bookPosition - chapterIndex).coerceIn(0f, 1f)
        )
    }

    fun clampToBook(progress: EbookProgress, chapterCount: Int): EbookProgress {
        if (chapterCount <= 0) {
            return EbookProgress(0, 0f)
        }

        return progress.copy(
            chapterIndex = progress.chapterIndex.coerceIn(0, chapterCount - 1),
            scrollFraction = progress.scrollFraction.coerceIn(0f, 1f)
        )
    }
}
