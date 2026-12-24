package com.example.comiclab.ui.reader.manga

import com.example.comiclab.ui.browser.DirectorySortOrder
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NextMangaTest {
    @Test fun followsDirectorySortAndSkipsNonComics() {
        val dir = Files.createTempDirectory("next-manga").toFile()
        try {
            val first = dir.resolve("01.cbz").apply { writeText("a") }
            dir.resolve("02.txt").writeText("b")
            val next = dir.resolve("03.pdf").apply { writeText("ccc") }
            dir.resolve("04.cbz").mkdir()
            assertEquals(next, findNextManga(first, DirectorySortOrder.NAME_ASC))
            assertEquals(first, findNextManga(next, DirectorySortOrder.NAME_DESC))
            assertNull(findNextManga(next, DirectorySortOrder.NAME_ASC))
        } finally { dir.deleteRecursively() }
    }

    @Test fun respectsSizeAndTimeOrderAndDoesNotUseHiddenFiles() {
        val dir = Files.createTempDirectory("next-manga-order").toFile()
        try {
            val small = dir.resolve("small.cbz").apply { writeText("x"); setLastModified(1000L) }
            val medium = dir.resolve("medium.cbz").apply { writeText("xx"); setLastModified(2000L) }
            val large = dir.resolve("large.pdf").apply { writeText("xxx"); setLastModified(3000L) }
            dir.resolve(".hidden.cbz").writeText("xxxx")
            assertEquals(medium, findNextManga(small, DirectorySortOrder.SIZE_ASC))
            assertEquals(medium, findNextManga(large, DirectorySortOrder.SIZE_DESC))
            assertEquals(medium, findNextManga(small, DirectorySortOrder.MODIFIED_ASC))
            assertEquals(medium, findNextManga(large, DirectorySortOrder.MODIFIED_DESC))
            assertNull(findNextManga(large, DirectorySortOrder.SIZE_ASC))
        } finally { dir.deleteRecursively() }
    }

    @Test fun respectsNaturalAscendingAndDescendingOrder() {
        val dir = Files.createTempDirectory("next-manga-natural").toFile()
        try {
            val ch1 = dir.resolve("ch1.cbz").apply { writeText("1") }
            val ch2 = dir.resolve("ch2.cbz").apply { writeText("2") }
            val ch10 = dir.resolve("ch10.cbz").apply { writeText("10") }
            assertEquals(ch2, findNextManga(ch1, DirectorySortOrder.NATURAL_ASC))
            assertEquals(ch10, findNextManga(ch2, DirectorySortOrder.NATURAL_ASC))
            assertNull(findNextManga(ch10, DirectorySortOrder.NATURAL_ASC))
            assertEquals(ch2, findNextManga(ch10, DirectorySortOrder.NATURAL_DESC))
            assertEquals(ch1, findNextManga(ch2, DirectorySortOrder.NATURAL_DESC))
            assertNull(findNextManga(ch1, DirectorySortOrder.NATURAL_DESC))

            val fullwidth2 = dir.resolve("第２话.cbz").apply { writeText("fw2") }
            val fullwidth10 = dir.resolve("第10话.cbz").apply { writeText("hw10") }
            val fullwidth100 = dir.resolve("第１００话.cbz").apply { writeText("fw100") }
            assertEquals(fullwidth10, findNextManga(fullwidth2, DirectorySortOrder.NATURAL_ASC))
            assertEquals(fullwidth100, findNextManga(fullwidth10, DirectorySortOrder.NATURAL_ASC))
            assertEquals(fullwidth10, findNextManga(fullwidth100, DirectorySortOrder.NATURAL_DESC))
            assertEquals(fullwidth2, findNextManga(fullwidth10, DirectorySortOrder.NATURAL_DESC))
        } finally { dir.deleteRecursively() }
    }
}
