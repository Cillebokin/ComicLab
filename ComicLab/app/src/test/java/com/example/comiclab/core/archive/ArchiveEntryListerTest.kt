package com.example.comiclab.core.archive

import com.example.comiclab.ComicArchive
import java.io.File
import java.nio.charset.Charset
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ArchiveEntryListerTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    private fun zip(vararg names: String, charset: Charset = Charsets.UTF_8): File {
        val file = File(temporaryFolder.root, "pages-${temporaryFolder.root.listFiles()!!.size}.cbz")
        ZipOutputStream(file.outputStream(), charset).use { output ->
            for (name in names) {
                output.putNextEntry(ZipEntry(name))
                if (!name.endsWith("/")) output.write(byteArrayOf(1))
                output.closeEntry()
            }
        }
        return file
    }

    private fun imageEntries(file: File): List<String> = ComicArchive.imageEntries(file).also { result ->
        if (file.extension in listOf("zip", "cbz")) {
            assertEquals(result, ArchiveEntryLister.imageEntries(
                file,
                sevenZipImages = { error("ZIP listing must not open SevenZip") },
                pdfImages = { error("ZIP listing must not open PDF") }
            ))
        }
    }

    @Test fun extractedPureHelpersPreserveFilteringAndNaturalOrder() {
        assertEquals(listOf(".hidden.JPG", "a2.jpg", "a10.jpg"),
            ArchiveEntryLister.imageEntryNames(sequenceOf("a10.jpg", "note.txt", "a2.jpg", ".hidden.JPG")))
        assertEquals(listOf("a2.txt", "a10.jpg"),
            ArchiveEntryLister.fileEntryNames(sequenceOf("a10.jpg", "a2.txt")))
        for (name in listOf("a.JPG", "a.jpeg", "a.png", "a.webp", "a.gif", "a.bmp")) {
            assertTrue(ArchiveEntryLister.isImageEntryName(name))
        }
        for (name in listOf("a", "a.txt", "a.jpg/", "pdf_page_0")) {
            assertFalse(ArchiveEntryLister.isImageEntryName(name))
        }
    }

    @Test fun hiddenImagesIncludedDirectoriesAndOtherFilesExcluded() {
        val file = zip("dir.jpg/", "notes.txt", "page.GIF", ".hidden.PNG", "nested/page.jpeg", "page.bmp", "page.webp", "page.jpg")
        assertEquals(listOf(".hidden.PNG", "nested/page.jpeg", "page.bmp", "page.GIF", "page.jpg", "page.webp"), imageEntries(file))
        assertEquals(".hidden.PNG", ComicArchive.firstImageEntryIfFirstFileIsImage(file))
    }

    @Test fun macOsMetadataDoesNotCountAsPagesOrBlockTheFirstImage() {
        val file = zip(
            "page10.png",
            "page2.png",
            "__MACOSX/folder/thumbnail.png",
            "folder/._page2.png",
            "._page2.png",
            ".DS_Store"
        )

        assertEquals(listOf("page2.png", "page10.png"), imageEntries(file))
        assertEquals("page2.png", ComicArchive.firstImageEntryIfFirstFileIsImage(file))
        assertEquals("page2.png", ComicArchive.firstImageEntryIfFirstFileIsImage(zip(".DS_Store", "page2.png")))
        assertNull(ComicArchive.firstImageEntryIfFirstFileIsImage(zip(".DS_Store", "a.txt", "page2.png")))
    }

    @Test fun sharedNameSortersIgnoreNestedMetadataButKeepOtherHiddenImages() {
        val names = listOf(
            "nested\\__MACOSX\\preview.PNG",
            "nested\\._shadow.png",
            ".__MACOSX/page1.png",
            "nested/__macosx/preview.PNG",
            "folder/.hidden.PNG",
            "folder/.ds_store",
            "a2.txt",
            "a10.jpg"
        )

        assertEquals(
            listOf(".__MACOSX/page1.png", "a10.jpg", "folder/.hidden.PNG"),
            ArchiveEntryLister.imageEntryNames(names.asSequence())
        )
        assertEquals(
            listOf(".__MACOSX/page1.png", "a2.txt", "a10.jpg", "folder/.hidden.PNG"),
            ArchiveEntryLister.fileEntryNames(names.asSequence())
        )
    }

    @Test fun gbkAndUtf8EntryNamesUseTheSamePageOrderAndCover() {
        val first = "漫画/第2页.png"
        val last = "漫画/第10页.png"
        for (charset in listOf(Charset.forName("GBK"), Charsets.UTF_8)) {
            val archive = zip(last, first, "漫画/._第2页.png", charset = charset)
            assertEquals(charset.name(), listOf(first, last), imageEntries(archive))
            assertEquals(charset.name(), first, ComicArchive.firstImageEntryIfFirstFileIsImage(archive))
        }
    }

    @Test fun gbkFallbackTriggersWhenUtf8DecoderReplacesMalformedBytesWithoutThrowing() {
        val gbkArchive = zip("漫画/第10页.png", "漫画/第2页.png", charset = Charset.forName("GBK"))
        val replacementStandIn = zip(
            "\uFFFD\uFFFD/\uFFFD2\uFFFD.png",
            "\uFFFD\uFFFD/\uFFFD10\uFFFD.png",
            charset = Charsets.UTF_8
        )
        var replacementClosed = false
        val opened = openComicZip(gbkArchive) {
            object : java.util.zip.ZipFile(replacementStandIn, Charsets.UTF_8) {
                override fun close() {
                    replacementClosed = true
                    super.close()
                }
            }
        }
        opened.use { zipFile ->
            assertTrue("UTF-8 ZipFile with replacement chars should be closed before fallback", replacementClosed)
            assertEquals(
                listOf("漫画/第2页.png", "漫画/第10页.png"),
                ArchiveEntryLister.imageEntryNames(zipFile.entries().asSequence().map { it.name })
            )
            assertNotNull(zipFile.getEntry("漫画/第2页.png"))
        }
    }

    @Test fun firstNaturallySortedFileMustBeImage() {
        assertNull(ComicArchive.firstImageEntryIfFirstFileIsImage(zip("0.txt", "1.jpg", "000/")))
        assertEquals("2.jpg", ComicArchive.firstImageEntryIfFirstFileIsImage(zip("10.txt", "2.jpg", "1/")))
    }

    @Test fun pdfTokensAreAcceptedOnlyByFirstFileCheck() {
        for (token in listOf("pdf_page_0", "pdf_page_+1", "pdf_page_-0", "pdf_page_2147483647")) {
            val file = zip(token)
            assertEquals(emptyList<String>(), imageEntries(file))
            assertEquals(token, ComicArchive.firstImageEntryIfFirstFileIsImage(file))
        }
        for (token in listOf("pdf_page_-1", "pdf_page_2147483648", "pdf_page_a", "PDF_PAGE_0")) {
            assertNull(ComicArchive.firstImageEntryIfFirstFileIsImage(zip(token)))
        }
    }

    @Test fun naturalSortPreservesHugeNumbersLeadingZerosCaseAndNestedPaths() {
        val file = zip("p999999999999999999999.jpg", "p1000000000000000000000.jpg", "p10.jpg", "p2.jpg", "p02.jpg", "p002.jpg", "p000.jpg", "p0.jpg", "a/10.jpg", "a/2.jpg", "b.jpg", "B.jpg")
        assertEquals(listOf("a/2.jpg", "a/10.jpg", "B.jpg", "b.jpg", "p0.jpg", "p000.jpg", "p002.jpg", "p02.jpg", "p2.jpg", "p10.jpg", "p999999999999999999999.jpg", "p1000000000000000000000.jpg"), imageEntries(file))
    }

    @Test fun naturalSortHandlesFullWidthUnicodeDigitsAndStrictTotalOrder() {
        val file = zip("１０.jpg", "２.jpg", "１.jpg", "１００.jpg")
        assertEquals(listOf("１.jpg", "２.jpg", "１０.jpg", "１００.jpg"), imageEntries(file))

        val mixed = listOf(
            "A.jpg", "10.jpg", "９.jpg", "1.jpg", "２.jpg", "２０.jpg",
            "01.jpg", "001.jpg", "０１.jpg", "第2话.jpg", "第10话.jpg", "第１００话.jpg",
            "٣.jpg", "٠٢.jpg", "-1.jpg", ".1.jpg", "p999999999999999999999.jpg", "p１０００００００００００００００００００００.jpg"
        )
        val sorted = ArchiveEntryLister.imageEntryNames(mixed.asSequence())
        assertEquals(
            listOf(
                "-1.jpg", ".1.jpg", "001.jpg", "01.jpg", "1.jpg", "０１.jpg",
                "٠٢.jpg", "２.jpg", "٣.jpg", "９.jpg", "10.jpg", "２０.jpg",
                "A.jpg", "p999999999999999999999.jpg", "p１０００００００００００００００００００００.jpg",
                "第2话.jpg", "第10话.jpg", "第１００话.jpg"
            ),
            sorted
        )

        val cmp = ArchiveEntryLister.naturalEntryNameComparator
        val random = java.util.Random(20261224L)
        val pool = buildList {
            addAll(mixed)
            addAll(listOf("９", "10", "A", "a", "0", "０", "00", "００", "09", "０９", "9", "９.cbz", "10.cbz", "A.cbz", "a_2", "A_１０", "vol-02", "vol-２"))
        }
        repeat(5_000) {
            val a = pool[random.nextInt(pool.size)]
            val b = pool[random.nextInt(pool.size)]
            val c = pool[random.nextInt(pool.size)]
            assertEquals(0, cmp.compare(a, a))
            assertEquals(Integer.signum(cmp.compare(a, b)), -Integer.signum(cmp.compare(b, a)))
            if (cmp.compare(a, b) <= 0 && cmp.compare(b, c) <= 0) {
                assertTrue("Transitivity violated for ($a, $b, $c)", cmp.compare(a, c) <= 0)
            }
        }
    }

    @Test fun emptyZipHasNoImagesOrFirstFile() {
        val file = zip()
        assertEquals(emptyList<String>(), imageEntries(file))
        assertNull(ComicArchive.firstImageEntryIfFirstFileIsImage(file))
    }

    @Test fun damagedAndUnsupportedArchivesReturnEmptyOrNull() {
        for (extension in listOf("zip", "cbz", "rar", "cbr", "7z", "cb7", "pdf", "tar", "gz", "txt")) {
            val file = temporaryFolder.newFile("damaged.$extension").apply { writeText("invalid archive") }
            assertEquals(extension, emptyList<String>(), imageEntries(file))
            assertNull(extension, ComicArchive.firstImageEntryIfFirstFileIsImage(file))
        }
        val missing = File(temporaryFolder.root, "missing.zip")
        val directory = temporaryFolder.newFolder("directory.cbz")
        for (file in listOf(missing, directory)) {
            assertEquals(emptyList<String>(), imageEntries(file))
            assertNull(ComicArchive.firstImageEntryIfFirstFileIsImage(file))
        }
    }
}
