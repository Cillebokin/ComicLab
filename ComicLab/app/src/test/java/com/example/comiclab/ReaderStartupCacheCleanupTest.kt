package com.example.comiclab

import android.app.Application
import android.app.Instrumentation
import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class ReaderStartupCacheCleanupTest {
    @Test
    fun coldStartRemovesPreviousReaderFilesWithoutOpeningAReader() {
        val context = RuntimeEnvironment.getApplication()
        val comicRoot = File(context.cacheDir, "prepared_reader").apply { mkdirs() }
        val ebookRoot = File(context.cacheDir, "ebook-documents").apply { mkdirs() }
        val oldComic = File(comicRoot, "ab12_1700000000000_1").apply { mkdir() }
        File(oldComic, "page.jpg").writeText("extracted page")
        val oldEbook = File(ebookRoot, "reader-123.html").apply { writeText("reader shell") }
        val oldChapter = File(ebookRoot, "reader-123-chapter-0.html").apply { writeText("chapter text") }
        val unrelatedComic = File(comicRoot, "other/keep.txt").apply {
            parentFile?.mkdirs()
            writeText("keep comic")
        }
        val unrelatedEbook = File(ebookRoot, "other.html").apply { writeText("keep ebook") }
        val unrelatedCache = File(context.cacheDir, "reader-123.html").apply { writeText("keep other cache") }

        Instrumentation.newApplication(ComicLabApplication::class.java, context).onCreate()

        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while ((oldComic.exists() || oldEbook.exists() || oldChapter.exists()) && System.nanoTime() < deadline) {
            Thread.sleep(10)
        }
        assertFalse("The previous process's extracted pages survived application startup", oldComic.exists())
        assertFalse("The previous process's ebook shell survived application startup", oldEbook.exists())
        assertFalse("The previous process's ebook chapter survived application startup", oldChapter.exists())
        assertEquals("keep comic", unrelatedComic.readText())
        assertEquals("keep ebook", unrelatedEbook.readText())
        assertEquals("keep other cache", unrelatedCache.readText())
    }
}
