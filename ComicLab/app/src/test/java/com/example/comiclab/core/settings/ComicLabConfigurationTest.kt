package com.example.comiclab.core.settings

import com.example.comiclab.AppSettings
import com.example.comiclab.core.settings.ComicLabAppSettings
import com.example.comiclab.core.settings.ComicLabConfiguration
import com.example.comiclab.core.settings.ComicLabConfigurationJson
import com.example.comiclab.core.settings.ComicLabConfigurationMerger
import com.example.comiclab.core.settings.ComicLabEbookProgress
import com.example.comiclab.core.settings.ComicLabFavoriteComic
import com.example.comiclab.core.settings.ComicLabFavoritePath
import com.example.comiclab.core.settings.ComicLabHistoryEntry
import com.example.comiclab.core.settings.ComicLabMangaProgress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ComicLabConfigurationTest {

    @Test
    fun ebookCoordinateVersionsSurviveExportAndOldExportsKeepLegacyCoordinates() {
        val legacy = ComicLabConfigurationJson.decode(
            """{"schemaVersion":1,"exportedAt":0,"ebookReadingProgress":[{"path":"/book.epub","chapterIndex":1,"scrollFraction":0.75}]}"""
        ).configuration.ebookReadingProgress.single()
        assertEquals(1, legacy.coordinateVersion)
        val configuration = ComicLabConfiguration(
            exportedAt = 0,
            ebookReadingProgress = listOf(legacy, legacy.copy(path = "/new.epub", coordinateVersion = 2))
        )
        assertEquals(configuration, ComicLabConfigurationJson.decode(ComicLabConfigurationJson.encode(configuration)).configuration)
    }

    @Test
    fun jsonRoundTripPreservesAllConfigurationSections() {
        val configuration = sampleConfiguration()

        val decoded = ComicLabConfigurationJson.decode(
            ComicLabConfigurationJson.encode(configuration)
        )

        assertEquals(configuration, decoded.configuration)
        assertEquals(0, decoded.skippedEntries)
    }

    @Test
    fun jsonDecodeSkipsMalformedEntriesAndKeepsValidEntries() {
        val decoded = ComicLabConfigurationJson.decode(
            """
            {
              "schemaVersion": 1,
              "exportedAt": 10,
              "favoriteComics": [
                {"path":"/valid.cbz","addedAt":1,"fileSize":2,"modifiedAt":3},
                {"path":"","addedAt":1,"fileSize":2,"modifiedAt":3}
              ],
              "favoritePaths": [],
              "readingHistory": [],
              "bookcasePaths": [],
              "mangaReadingProgress": [],
              "ebookReadingProgress": [],
              "appSettings": {}
            }
            """.trimIndent()
        )

        assertEquals(
            listOf(
                ComicLabFavoriteComic(
                    path = "/valid.cbz",
                    addedAt = 1L,
                    fileSize = 2L,
                    modifiedAt = 3L
                )
            ),
            decoded.configuration.favoriteComics
        )
        assertEquals(1, decoded.skippedEntries)
    }

    @Test
    fun mergerUnionsCollectionsAndImportedSettingsOverrideCurrentValues() {
        val current = sampleConfiguration().copy(
            favoritePaths = listOf(ComicLabFavoritePath("/current", 1L)),
            appSettings = ComicLabAppSettings(
                readingDirection = AppSettings.READING_DIRECTION_TOP_TO_BOTTOM,
                doublePageReadingEnabled = true,
                volumeKeyPageTurn = false
            )
        )
        val imported = sampleConfiguration().copy(
            favoritePaths = listOf(
                ComicLabFavoritePath("/current", 9L),
                ComicLabFavoritePath("/imported", 10L)
            ),
            appSettings = ComicLabAppSettings(
                readingDirection = AppSettings.READING_DIRECTION_RIGHT_TO_LEFT,
                doublePageReadingEnabled = false,
                volumeKeyPageTurn = true
            )
        )

        val merged = ComicLabConfigurationMerger.merge(current, imported)

        assertEquals(
            listOf("/current", "/imported"),
            merged.favoritePaths.map { it.path }
        )
        assertEquals(
            AppSettings.READING_DIRECTION_RIGHT_TO_LEFT,
            merged.appSettings.readingDirection
        )
        assertFalse(merged.appSettings.doublePageReadingEnabled == true)
        assertTrue(merged.appSettings.volumeKeyPageTurn == true)
    }

    @Test(expected = IllegalArgumentException::class)
    fun jsonDecodeRejectsUnsupportedSchemaVersion() {
        ComicLabConfigurationJson.decode("{\"schemaVersion\": 99}")
    }

    private fun sampleConfiguration(): ComicLabConfiguration {
        return ComicLabConfiguration(
            schemaVersion = ComicLabConfigurationJson.CURRENT_SCHEMA_VERSION,
            exportedAt = 123L,
            favoriteComics = listOf(
                ComicLabFavoriteComic("/comic.cbz", 1L, 2L, 3L)
            ),
            favoritePaths = listOf(
                ComicLabFavoritePath("/library", 4L)
            ),
            readingHistory = listOf(
                ComicLabHistoryEntry("/history.cbz", 5L, 6L, 7L)
            ),
            bookcasePaths = listOf("/bookcase"),
            mangaReadingProgress = listOf(
                ComicLabMangaProgress("/comic.cbz", 8, 9, totalCount = 24),
                ComicLabMangaProgress("/spread.cbz", 2, 0, coveredPosition = 3)
            ),
            ebookReadingProgress = listOf(
                ComicLabEbookProgress("/book.epub", 2, 0.5f, chapterCount = 10)
            ),
            appSettings = ComicLabAppSettings(
                darkModeEnabled = true,
                languageTag = "zh-CN",
                readingDirection = AppSettings.READING_DIRECTION_LEFT_TO_RIGHT,
                doublePageReadingEnabled = true,
                doublePageCoverSingle = true,
                volumeKeyPageTurn = true,
                autoHideSystemBars = false,
                keepScreenOnWhileReading = true,
                startMarkerErrorTags = "中;汉",
                showFileReadingProgress = true,
                customReaderBrightnessEnabled = true,
                customReaderBrightness = 180
            )
        )
    }
}
