package com.example.comiclab.ui.browser.panels

import android.content.ContextWrapper
import android.content.SharedPreferences
import android.widget.ProgressBar
import com.example.comiclab.core.store.EbookProgressStore
import com.example.comiclab.core.store.FavoriteComicStore
import com.example.comiclab.core.store.ReadingHistoryStore
import com.example.comiclab.core.store.ReaderProgressStore
import com.example.comiclab.ebook.EbookProgress
import com.example.comiclab.ebook.EbookReaderProgressMapper
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], shadows = [com.example.comiclab.ShadowManageExternalStorage::class])
class PanelComicProgressRobolectricTest {
    @Test fun openPanelsRefreshAfterDelayedProgressWriteAndStopListeningWhenClosed() {
        val context = RuntimeEnvironment.getApplication()
        val file = File.createTempFile("panel-refresh", ".cbz", context.cacheDir)
        val item = FavoriteComicStore.Item(file, 1, file.length(), file.lastModified())
        val historyItem = ReadingHistoryStore.Item(file, 1, file.length(), file.lastModified())
        val favorite = FavoriteComicAdapter(context, mutableListOf(item), {}, {}, {})
        val history = ReadingHistoryAdapter(context, mutableListOf(historyItem), {}, {}, {})
        var favoriteChanges = 0
        var historyChanges = 0
        favorite.registerAdapterDataObserver(object : androidx.recyclerview.widget.RecyclerView.AdapterDataObserver() {
            override fun onChanged() { favoriteChanges++ }
        })
        history.registerAdapterDataObserver(object : androidx.recyclerview.widget.RecyclerView.AdapterDataObserver() {
            override fun onChanged() { historyChanges++ }
        })
        try {
            ReaderProgressStore.prepareSave(context, file, 2, 0).commit()
            shadowOf(android.os.Looper.getMainLooper()).idle()
            assertTrue("favorite panel should refresh", favoriteChanges > 0)
            assertTrue("history panel should refresh", historyChanges > 0)
            favorite.close()
            history.close()
            val previous = favoriteChanges to historyChanges
            ReaderProgressStore.prepareSave(context, file, 3, 0).commit()
            shadowOf(android.os.Looper.getMainLooper()).idle()
            assertEquals(previous, favoriteChanges to historyChanges)
        } finally {
            favorite.close()
            history.close()
            ReaderProgressStore.clearSavedReadingProgress(context, file)
            file.delete()
        }
    }

    @Test fun favoriteAndHistoryShowSavedProgressAndUnknownAsEmpty() {
        val context = RuntimeEnvironment.getApplication()
        val file = File.createTempFile("panel-progress", ".cbz", context.cacheDir)
        ZipOutputStream(file.outputStream()).use { zip ->
            repeat(4) { index ->
                zip.putNextEntry(ZipEntry("$index.jpg"))
                zip.write(byteArrayOf(1, 2, 3))
                zip.closeEntry()
            }
        }
        val bad = File.createTempFile("panel-invalid", ".cbz", context.cacheDir)
        ReaderProgressStore.prepareSave(context, file, 1, 0).commit()
        FavoriteComicStore.clear(context)
        ReadingHistoryStore.clear(context)
        FavoriteComicStore.record(context, file)
        ReadingHistoryStore.record(context, file)
        val favorite = FavoriteComicAdapter(context, FavoriteComicStore.items(context).toMutableList(), {}, {}, {})
        val history = ReadingHistoryAdapter(context, ReadingHistoryStore.items(context).toMutableList(), {}, {}, {})
        try {
            fun checkProgress(list: androidx.recyclerview.widget.RecyclerView, position: Int, id: Int, expected: Int = 2) {
                val deadline = System.currentTimeMillis() + 5000
                var bar: ProgressBar? = null
                while (bar?.progress != expected && System.currentTimeMillis() < deadline) {
                    Thread.sleep(20)
                    shadowOf(android.os.Looper.getMainLooper()).idle()
                    list.measure(android.view.View.MeasureSpec.makeMeasureSpec(480, android.view.View.MeasureSpec.EXACTLY),
                        android.view.View.MeasureSpec.makeMeasureSpec(800, android.view.View.MeasureSpec.EXACTLY))
                    list.layout(0, 0, 480, 800)
                    bar = list.findViewHolderForAdapterPosition(position)?.itemView?.findViewById(id)
                }
                assertNotNull(bar)
                assertEquals(4, bar!!.max)
                assertEquals(expected, bar.progress)
            }
            val id = context.resources.getIdentifier("progressPanelReading", "id", context.packageName)
            assertNotEquals("row must have progress bar", 0, id)
            withVisibleRecyclerViewHolder(favorite, 0) {
                val list = it.itemView.parent as androidx.recyclerview.widget.RecyclerView
                checkProgress(list, 0, id)
                ReaderProgressStore.prepareSave(context, file, 3, 0).commit()
                checkProgress(list, 0, id, 4)
            }
            ReaderProgressStore.prepareSave(context, file, 1, 0).commit()
            withVisibleRecyclerViewHolder(history, 1) {
                val list = it.itemView.parent as androidx.recyclerview.widget.RecyclerView
                checkProgress(list, 1, id)
                ReaderProgressStore.prepareSave(context, file, 3, 0).commit()
                checkProgress(list, 1, id, 4)
            }
            ReaderProgressStore.prepareSave(context, file, 3, 0).commit()
            withVisibleRecyclerViewHolder(favorite, 0) {
                val progress = it.itemView.findViewById<ProgressBar>(id)
                assertEquals(4, progress.max)
                assertEquals(4, progress.progress)
            }
            ReaderProgressStore.clearSavedReadingProgress(context, file)
            withVisibleRecyclerViewHolder(favorite, 0) {
                assertEquals(0, it.itemView.findViewById<ProgressBar>(id).progress)
            }
            val badItem = FavoriteComicStore.Item(bad, 1, 0, 0)
            val badAdapter = FavoriteComicAdapter(context, mutableListOf(badItem), {}, {}, {})
            try {
                withVisibleRecyclerViewHolder(badAdapter, 0) {
                    assertEquals(0, it.itemView.findViewById<ProgressBar>(id).progress)
                }
            } finally { badAdapter.close() }
        } finally {
            favorite.close()
            history.close()
            ReaderProgressStore.clearSavedReadingProgress(context, file)
            FavoriteComicStore.clear(context)
            ReadingHistoryStore.clear(context)
            file.delete()
            bad.delete()
        }
    }

    @Test fun favoriteAndHistoryShowPersistedMangaAndEbookProgressImmediately() {
        val context = RuntimeEnvironment.getApplication()
        val comic = File.createTempFile("panel-persisted-total", ".cbz", context.cacheDir).apply { writeBytes(byteArrayOf(1, 2)) }
        val epub = File.createTempFile("panel-ebook", ".epub", context.cacheDir).apply { writeText("epub") }
        ReaderProgressStore.prepareSave(context, comic, 2, 0, totalCount = 10).commit()
        EbookProgressStore.save(context, epub, EbookProgress(1, 0.5f), chapterCount = 4)
        FavoriteComicStore.clear(context)
        ReadingHistoryStore.clear(context)
        FavoriteComicStore.record(context, comic)
        FavoriteComicStore.record(context, epub)
        ReadingHistoryStore.record(context, comic)
        ReadingHistoryStore.record(context, epub)
        val favorite = FavoriteComicAdapter(context, FavoriteComicStore.items(context).toMutableList(), {}, {}, {})
        val history = ReadingHistoryAdapter(context, ReadingHistoryStore.items(context).toMutableList(), {}, {}, {})
        try {
            val id = context.resources.getIdentifier("progressPanelReading", "id", context.packageName)
            withVisibleRecyclerViewHolder(favorite, 0) {
                val bar = it.itemView.findViewById<ProgressBar>(id)
                assertEquals(10, bar.max)
                assertEquals(3, bar.progress)
            }
            withVisibleRecyclerViewHolder(favorite, 1) {
                val bar = it.itemView.findViewById<ProgressBar>(id)
                assertEquals(EbookReaderProgressMapper.SLIDER_MAX, bar.max)
                assertEquals(375, bar.progress)
            }
            withVisibleRecyclerViewHolder(history, 1) {
                val bar = it.itemView.findViewById<ProgressBar>(id)
                assertEquals(EbookReaderProgressMapper.SLIDER_MAX, bar.max)
                assertEquals(375, bar.progress)
            }
            EbookProgressStore.save(context, epub, EbookProgress(3, 0.0f), chapterCount = 4)
            shadowOf(android.os.Looper.getMainLooper()).idle()
            withVisibleRecyclerViewHolder(favorite, 1) {
                val bar = it.itemView.findViewById<ProgressBar>(id)
                assertEquals(750, bar.progress)
            }
        } finally {
            favorite.close()
            history.close()
            ReaderProgressStore.clearSavedReadingProgress(context, comic)
            EbookProgressStore.clear(context, epub)
            FavoriteComicStore.clear(context)
            ReadingHistoryStore.clear(context)
            comic.delete()
            epub.delete()
        }
    }

    @Test
    fun ordinaryOnlyPanelsReflectDelayedWritesKeepHiddenRowsAndIgnoreAfterClose() {
        val context = RuntimeEnvironment.getApplication()
        val storageRoot = File(context.cacheDir, "ordinary_progress_${System.nanoTime()}").apply { check(mkdirs()) }
        org.robolectric.shadows.ShadowEnvironment.setExternalStorageDirectory(storageRoot.toPath())
        val comic = File(storageRoot, "manga.cbz").apply {
            ZipOutputStream(outputStream()).use { zip ->
                repeat(4) { i ->
                    zip.putNextEntry(ZipEntry("$i.jpg"))
                    zip.write(byteArrayOf(1, 2, 3))
                    zip.closeEntry()
                }
            }
        }
        val epub = File(storageRoot, "novel.epub").apply { writeText("epub") }
        val share = com.example.comiclab.core.nas.NasShareProfile("s1", "NAS", "127.0.0.1", "comics", "u", false)
        val pendingEntry = com.example.comiclab.core.nas.NasDirectoryEntry("pending.cbz", "sub/pending.cbz", false, 64L, 1_700_000_000_000L)
        val missingEntry = com.example.comiclab.core.nas.NasDirectoryEntry("missing.cbz", "sub/missing.cbz", false, 64L, 2_000_000_000_000L)
        val cacheRoot = com.example.comiclab.core.nas.NasShareArchiveDownloader.cacheDirectory(context.cacheDir)
        val pendingNas = com.example.comiclab.core.nas.NasShareArchiveDownloader.cacheFile(cacheRoot, share, pendingEntry).apply {
            parentFile?.mkdirs()
            ZipOutputStream(outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("0.jpg"))
                zip.write(byteArrayOf(1, 2, 3))
                zip.closeEntry()
            }
            com.example.comiclab.core.nas.NasCachedArchiveStore.prepareForReading(context, this, share, pendingEntry, downloaded = true)
        }
        val missingNas = com.example.comiclab.core.nas.NasShareArchiveDownloader.cacheFile(cacheRoot, share, missingEntry).apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(0x50, 0x4b, 0x03, 0x04))
            com.example.comiclab.core.nas.NasCachedArchiveStore.prepareForReading(context, this, share, missingEntry, downloaded = true)
            assertTrue(delete())
        }

        val initialComicModifiedAt = comic.lastModified()
        val initialEpubModifiedAt = epub.lastModified()
        val initialPendingModifiedAt = pendingNas.lastModified()

        FavoriteComicStore.clear(context)
        ReadingHistoryStore.clear(context)
        val now = System.currentTimeMillis()
        val favItems = mutableListOf(
            FavoriteComicStore.Item(comic, now, comic.length(), comic.lastModified()),
            FavoriteComicStore.Item(epub, now, epub.length(), epub.lastModified()),
            FavoriteComicStore.Item(pendingNas, now, pendingNas.length(), pendingNas.lastModified()),
            FavoriteComicStore.Item(missingNas, now, 64L, 2_000_000_000_000L)
        )
        val histItems = mutableListOf(
            ReadingHistoryStore.Item(comic, now, comic.length(), comic.lastModified()),
            ReadingHistoryStore.Item(epub, now, epub.length(), epub.lastModified()),
            ReadingHistoryStore.Item(pendingNas, now, pendingNas.length(), pendingNas.lastModified()),
            ReadingHistoryStore.Item(missingNas, now, 64L, 2_000_000_000_000L)
        )

        var pendingAvailable = false
        val favorite = FavoriteComicAdapter(
            context = context,
            items = favItems,
            onItemClick = {},
            onJumpToPath = {},
            onItemsEmptyChanged = {},
            ordinaryOnly = true,
            isOrdinaryProgressAvailable = { file -> file != pendingNas || pendingAvailable }
        )
        val history = ReadingHistoryAdapter(
            context = context,
            items = histItems,
            onItemClick = {},
            onJumpToPath = {},
            onItemsEmptyChanged = {},
            ordinaryOnly = true,
            isOrdinaryProgressAvailable = { file -> file != pendingNas || pendingAvailable }
        )

        try {
            val id = context.resources.getIdentifier("progressPanelReading", "id", context.packageName)

            fun assertBar(
                list: androidx.recyclerview.widget.RecyclerView,
                pos: Int,
                expectedVis: Int,
                expectedMax: Int,
                expectedProgress: Int
            ) {
                list.measure(
                    android.view.View.MeasureSpec.makeMeasureSpec(480, android.view.View.MeasureSpec.EXACTLY),
                    android.view.View.MeasureSpec.makeMeasureSpec(800, android.view.View.MeasureSpec.EXACTLY)
                )
                list.layout(0, 0, 480, 800)
                val bar = checkNotNull(list.findViewHolderForAdapterPosition(pos)?.itemView?.findViewById<ProgressBar>(id))
                assertEquals(expectedVis, bar.visibility)
                assertEquals(expectedMax, bar.max)
                assertEquals(expectedProgress, bar.progress)
                assertNull(bar.contentDescription)
            }

            withVisibleRecyclerViewHolder(favorite, 0) { holder ->
                val list = holder.itemView.parent as androidx.recyclerview.widget.RecyclerView
                // Unknown progress starts hidden across comic, epub, pendingNas, missingNas.
                for (pos in 0..3) {
                    assertBar(list, pos, android.view.View.GONE, 1, 0)
                }

                // Delayed write for manga (with totalCount) & ebook updates actual rows without changing timestamps.
                ReaderProgressStore.prepareSave(context, comic, 1, 0, totalCount = 4).commit()
                EbookProgressStore.save(context, epub, EbookProgress(2, 0.0f), chapterCount = 4)
                ReaderProgressStore.prepareSave(context, pendingNas, 0, 10, coveredPosition = 0, totalCount = 2).commit()
                shadowOf(android.os.Looper.getMainLooper()).idle()

                assertBar(list, 0, android.view.View.VISIBLE, 4, 2)
                assertBar(list, 1, android.view.View.VISIBLE, EbookReaderProgressMapper.SLIDER_MAX, 500)
                // Pending timestamp & missing NAS cache MUST stay hidden even after delayed progress writes!
                assertBar(list, 2, android.view.View.GONE, 1, 0)
                assertBar(list, 3, android.view.View.GONE, 1, 0)

                assertEquals(initialComicModifiedAt, comic.lastModified())
                assertEquals(initialEpubModifiedAt, epub.lastModified())
                assertEquals(initialPendingModifiedAt, pendingNas.lastModified())

                // Close stops further delayed progress updates on bound views.
                favorite.close()
                ReaderProgressStore.prepareSave(context, comic, 3, 0, totalCount = 4).commit()
                shadowOf(android.os.Looper.getMainLooper()).idle()
                assertBar(list, 0, android.view.View.VISIBLE, 4, 2)
            }

            // ReadingHistoryAdapter (row 0 = DateHeader, rows 1..4 = items) also updates & respects close().
            ReaderProgressStore.prepareSave(context, comic, 0, 0, totalCount = 4).commit()
            withVisibleRecyclerViewHolder(history, 1) { holder ->
                val list = holder.itemView.parent as androidx.recyclerview.widget.RecyclerView
                assertBar(list, 1, android.view.View.GONE, 1, 0)
                assertBar(list, 2, android.view.View.VISIBLE, EbookReaderProgressMapper.SLIDER_MAX, 500)
                assertBar(list, 3, android.view.View.GONE, 1, 0)
                assertBar(list, 4, android.view.View.GONE, 1, 0)

                ReaderProgressStore.prepareSave(context, comic, 2, 0, totalCount = 4).commit()
                EbookProgressStore.save(context, epub, EbookProgress(3, 0.0f), chapterCount = 4)
                shadowOf(android.os.Looper.getMainLooper()).idle()

                assertBar(list, 1, android.view.View.VISIBLE, 4, 3)
                assertBar(list, 2, android.view.View.VISIBLE, EbookReaderProgressMapper.SLIDER_MAX, 750)
                assertBar(list, 3, android.view.View.GONE, 1, 0)
                assertBar(list, 4, android.view.View.GONE, 1, 0)

                history.close()
                ReaderProgressStore.prepareSave(context, comic, 3, 0, totalCount = 4).commit()
                shadowOf(android.os.Looper.getMainLooper()).idle()
                assertBar(list, 1, android.view.View.VISIBLE, 4, 3)
            }
        } finally {
            favorite.close()
            history.close()
            ReaderProgressStore.clearSavedReadingProgress(context, comic)
            ReaderProgressStore.clearSavedReadingProgress(context, pendingNas)
            EbookProgressStore.clear(context, epub)
            FavoriteComicStore.clear(context)
            ReadingHistoryStore.clear(context)
            cacheRoot.deleteRecursively()
            storageRoot.deleteRecursively()
            com.example.comiclab.ShadowManageExternalStorage.allowed = true
        }
    }

    @Test
    fun nasProgressUsesOnlyExactVersionWithoutScanningAllPreferences() {
        val app = RuntimeEnvironment.getApplication()
        var scans = 0
        val context = object : ContextWrapper(app) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                val prefs = super.getSharedPreferences(name, mode)
                if (name != "reader_prefs") return prefs
                return object : SharedPreferences by prefs {
                    override fun getAll(): MutableMap<String, *> {
                        scans++
                        return prefs.all
                    }
                }
            }
        }
        val root = com.example.comiclab.core.nas.NasShareArchiveDownloader.cacheDirectory(app.cacheDir)
        val share = com.example.comiclab.core.nas.NasShareProfile("s1", "NAS", "10.0.0.1", "comics", "u", false)
        val entry = com.example.comiclab.core.nas.NasDirectoryEntry("book.cbz", "book.cbz", false, 1L, 1_700_000_000_000L)
        val file = com.example.comiclab.core.nas.NasShareArchiveDownloader.cacheFile(root, share, entry)
        file.parentFile!!.mkdirs()
        file.writeBytes(byteArrayOf(1))
        try {
            val bar = ProgressBar(app, null, android.R.attr.progressBarStyleHorizontal)
            ReaderProgressStore.prepareSave(app, file, 2, 0, totalCount = 5).commit()
            bindOrdinaryPanelProgressBar(context, file, bar, 5, true)
            assertEquals(3, bar.progress)
            assertTrue(file.setLastModified(file.lastModified() + 5000))
            bindOrdinaryPanelProgressBar(context, file, bar, 5, true)
            assertEquals(android.view.View.GONE, bar.visibility)
            assertEquals(0, scans)
        } finally {
            ReaderProgressStore.clearSavedReadingProgress(app, file)
            file.delete()
        }
    }

    @Test
    fun corruptReaderPrefsOnNasCacheHidesProgressWithoutCrashing() {
        val context = RuntimeEnvironment.getApplication()
        val cacheRoot = com.example.comiclab.core.nas.NasShareArchiveDownloader.cacheDirectory(context.cacheDir)
        val share = com.example.comiclab.core.nas.NasShareProfile("s1", "NAS", "10.0.0.1", "comics", "u", false)
        val entry = com.example.comiclab.core.nas.NasDirectoryEntry("corrupt_nas.cbz", "corrupt_nas.cbz", false, 8L, 1_700_000_000_000L)
        val nasFile = com.example.comiclab.core.nas.NasShareArchiveDownloader.cacheFile(cacheRoot, share, entry).apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8))
        }
        try {
            com.example.comiclab.core.nas.NasCachedArchiveStore.prepareForReading(context, nasFile, share, entry, downloaded = true)
            val readerPrefs = context.getSharedPreferences("reader_prefs", android.content.Context.MODE_PRIVATE)
            val keyPrefix = "${nasFile.absolutePath}:${nasFile.length()}:${nasFile.lastModified()}"
            readerPrefs.edit()
                .putInt("${keyPrefix}:position", 999)
                .putInt("${keyPrefix}:offset", 999)
                .commit()

            val bar = ProgressBar(context)
            bar.visibility = android.view.View.VISIBLE
            bindOrdinaryPanelProgressBar(
                context = context,
                file = nasFile,
                progressBar = bar,
                fallbackMangaTotalCount = 10,
                progressAvailable = true
            )
            assertEquals(android.view.View.GONE, bar.visibility)
        } finally {
            context.getSharedPreferences("reader_prefs", android.content.Context.MODE_PRIVATE).edit().clear().commit()
            context.getSharedPreferences("nas_cached_archive_sources", android.content.Context.MODE_PRIVATE).edit().clear().commit()
            cacheRoot.deleteRecursively()
        }
    }

    @Test
    fun completedProgressUsesGreenTintAndResetsToAccentOnReuseOrHide() {
        val context = RuntimeEnvironment.getApplication()
        val accentColor = context.getColor(com.example.comiclab.R.color.comiclab_accent)
        val completeColor = context.getColor(com.example.comiclab.R.color.comiclab_progress_complete)
        val comic = File.createTempFile("tint-manga", ".cbz", context.cacheDir).apply { writeBytes(byteArrayOf(1, 2)) }
        val ebook = File.createTempFile("tint-ebook", ".epub", context.cacheDir).apply { writeText("ebook") }
        val bar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal)
        try {
            // Partial manga -> accent blue.
            ReaderProgressStore.prepareSave(context, comic, 1, 0, totalCount = 4).commit()
            com.example.comiclab.ui.browser.bindReadingProgressBar(context, comic, bar)
            assertEquals(accentColor, bar.progressTintList?.defaultColor)

            // Completed manga (4/4) -> green.
            ReaderProgressStore.prepareSave(context, comic, 3, 0, totalCount = 4).commit()
            com.example.comiclab.ui.browser.bindReadingProgressBar(context, comic, bar)
            assertEquals(completeColor, bar.progressTintList?.defaultColor)

            // Reused bar bound to partial ebook -> resets to accent blue.
            EbookProgressStore.save(context, ebook, EbookProgress(1, 0.5f), chapterCount = 4)
            com.example.comiclab.ui.browser.bindReadingProgressBar(context, ebook, bar)
            assertEquals(accentColor, bar.progressTintList?.defaultColor)

            // Near-end 3000-chapter ebook at start of last chapter (99.967%) stays blue in both file list and panel.
            EbookProgressStore.save(context, ebook, EbookProgress(2_999, 0f), chapterCount = 3_000)
            com.example.comiclab.ui.browser.bindReadingProgressBar(context, ebook, bar)
            assertEquals(accentColor, bar.progressTintList?.defaultColor)
            assertEquals(999, bar.progress)
            bindOrdinaryPanelProgressBar(context, ebook, bar, fallbackMangaTotalCount = 0, progressAvailable = true)
            assertEquals(android.view.View.VISIBLE, bar.visibility)
            assertEquals(accentColor, bar.progressTintList?.defaultColor)
            assertEquals(999, bar.progress)

            // Completed ebook (100%) via ordinary panel binder -> green.
            EbookProgressStore.save(context, ebook, EbookProgress(3, 1.0f), chapterCount = 4)
            bindOrdinaryPanelProgressBar(context, ebook, bar, fallbackMangaTotalCount = 0, progressAvailable = true)
            assertEquals(android.view.View.VISIBLE, bar.visibility)
            assertEquals(completeColor, bar.progressTintList?.defaultColor)
            assertEquals(1_000, bar.progress)

            // Hidden bar resets tint to accent blue.
            com.example.comiclab.ui.browser.hideFileReadingProgressBar(bar)
            assertEquals(accentColor, bar.progressTintList?.defaultColor)
        } finally {
            ReaderProgressStore.clearSavedReadingProgress(context, comic)
            EbookProgressStore.clear(context, ebook)
            comic.delete()
            ebook.delete()
        }
    }
}
