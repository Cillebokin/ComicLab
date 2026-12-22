package com.example.comiclab.ui.browser.panels

import android.view.View
import android.widget.TextView
import com.example.comiclab.R
import com.example.comiclab.core.store.ReadingHistoryStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], shadows = [com.example.comiclab.ShadowManageExternalStorage::class])
class ReadingHistoryAdapterRobolectricTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val context = RuntimeEnvironment.getApplication()

    @Before
    fun clearHistory() {
        ReadingHistoryStore.clear(context)
    }

    @After
    fun clearHistoryAfterTest() {
        ReadingHistoryStore.clear(context)
        com.example.comiclab.core.store.PrivacyStore.privacyDirectories(context)
            .forEach { com.example.comiclab.core.store.PrivacyStore.removePrivacyDirectory(context, File(it)) }
        com.example.comiclab.core.nas.NasShareArchiveDownloader.cacheDirectory(context.cacheDir).deleteRecursively()
        com.example.comiclab.ui.privacy.PrivacySessionManager.lock()
        com.example.comiclab.ShadowManageExternalStorage.allowed = true
    }

    @Test
    fun bindsDateComicNameAndPathAndClickReportsSelectedItemWithoutChangingStore() {
        val firstComic = comicFile("first.cbz")
        val selectedComic = comicFile("selected.cbz")
        ReadingHistoryStore.record(context, firstComic)
        ReadingHistoryStore.record(context, selectedComic)
        val storedItemsBeforeClick = ReadingHistoryStore.items(context)
        val clickedItems = mutableListOf<ReadingHistoryStore.Item>()
        var emptyChanged: Boolean? = null
        val adapter = ReadingHistoryAdapter(
            context = context,
            items = storedItemsBeforeClick.toMutableList(),
            onItemClick = clickedItems::add,
            onJumpToPath = {},
            onItemsEmptyChanged = { emptyChanged = it }
        )

        try {
            assertEquals(3, adapter.itemCount)
            withVisibleRecyclerViewHolder(adapter, 0) { holder ->
                val dateText = holder.itemView.findViewById<TextView>(R.id.tvReadingHistoryDate)
                assertEquals(context.getString(R.string.today), dateText.text.toString())
            }
            withVisibleRecyclerViewHolder(adapter, 2) { holder ->
                val itemView = holder.itemView
                assertEquals(
                    firstComic.name,
                    itemView.findViewById<TextView>(R.id.tvReadingHistoryName).text.toString()
                )
                assertEquals(
                    temporaryFolder.root.absolutePath,
                    itemView.findViewById<TextView>(R.id.tvReadingHistoryPath).text.toString()
                )
                assertTrue(itemView.findViewById<View>(R.id.layoutReadingHistoryForeground).performClick())
            }

            assertEquals(listOf(storedItemsBeforeClick[1]), clickedItems)
            assertEquals(storedItemsBeforeClick, ReadingHistoryStore.items(context))

            val emptyAdapter = ReadingHistoryAdapter(context, mutableListOf(), {}, {}, { emptyChanged = it })
            try {
                assertEquals(0, emptyAdapter.itemCount)
                emptyAdapter.clearItems()
                assertEquals(true, emptyChanged)
            } finally {
                emptyAdapter.close()
            }
        } finally {
            adapter.close()
        }
    }

    private fun comicFile(name: String): File = temporaryFolder.newFile(name).apply {
        writeBytes(byteArrayOf(0x50, 0x4b, 0x03, 0x04))
    }

    @Test
    fun ordinaryMissingNasCacheFormatsZhEnAndResetsRecycledRow() {
        val storageRoot = temporaryFolder.newFolder("storage_missing_hist")
        org.robolectric.shadows.ShadowEnvironment.setExternalStorageDirectory(storageRoot.toPath())
        val normalComic = File(storageRoot, "regular.cbz").apply { writeTinyCbz(this) }
        val share = com.example.comiclab.core.nas.NasShareProfile("s1", "NAS", "127.0.0.1", "comics", "u", false)
        val missingEntry = com.example.comiclab.core.nas.NasDirectoryEntry("missing-nas.cbz", "sub/missing-nas.cbz", false, 64L, 1_700_000_000_000L)
        val missingFile = createMissingNasCache(share, missingEntry)
        val timedItem = ReadingHistoryStore.Item(missingFile, System.currentTimeMillis(), 64L, 1_700_000_000_000L)
        val timelessItem = ReadingHistoryStore.Item(missingFile, 0L, 64L, 1_700_000_000_000L)
        val regularItem = ReadingHistoryStore.Item(normalComic, System.currentTimeMillis() - 10_000L, normalComic.length(), normalComic.lastModified())

        assertTrue(com.example.comiclab.core.store.ReaderProgressStore.prepareSave(context, normalComic, 1, 0, totalCount = 5).commit())
        val themedHost = org.robolectric.Robolectric.buildActivity(android.app.Activity::class.java).setup()
        val themedActivity = themedHost.get()

        for ((locale, expectedRedownload) in listOf(
            java.util.Locale.SIMPLIFIED_CHINESE to "需重新下载",
            java.util.Locale.ENGLISH to "Redownload required"
        )) {
            val config = android.content.res.Configuration(context.resources.configuration).apply { setLocale(locale) }
            val localized = android.view.ContextThemeWrapper(
                context.createConfigurationContext(config),
                themedActivity.theme
            )
            val parent = androidx.recyclerview.widget.RecyclerView(localized).apply {
                layoutManager = androidx.recyclerview.widget.LinearLayoutManager(localized)
            }
            val adapter = ReadingHistoryAdapter(
                context = localized,
                items = mutableListOf(timedItem, regularItem),
                onItemClick = {},
                onJumpToPath = {},
                onItemsEmptyChanged = {},
                ordinaryOnly = true
            )
            val timelessAdapter = ReadingHistoryAdapter(
                context = localized,
                items = mutableListOf(timelessItem),
                onItemClick = {},
                onJumpToPath = {},
                onItemsEmptyChanged = {},
                ordinaryOnly = true
            )
            try {
                val holder = adapter.createViewHolder(parent, 1)
                adapter.bindViewHolder(holder, 1) // timed missing NAS row
                val nameView = holder.itemView.findViewById<TextView>(R.id.tvReadingHistoryName)
                val pathView = holder.itemView.findViewById<TextView>(R.id.tvReadingHistoryPath)
                val contentView = holder.itemView.findViewById<View>(R.id.layoutReadingHistoryForeground)
                val coverView = holder.itemView.findViewById<android.widget.ImageView>(R.id.imgReadingHistoryCover)
                val progressView = holder.itemView.findViewById<android.widget.ProgressBar>(R.id.progressPanelReading)
                val timedSubtitle = "${localized.getString(R.string.source_nas)} · ${localized.getString(R.string.today)} · $expectedRedownload"
                assertEquals(missingFile.name, nameView.text.toString())
                assertEquals(timedSubtitle, pathView.text.toString())
                assertEquals(
                    localized.getString(R.string.home_a11y_book_summary, missingFile.name, timedSubtitle),
                    contentView.contentDescription.toString()
                )
                assertEquals(View.GONE, progressView.visibility)
                assertEquals(0, progressView.progress)
                org.junit.Assert.assertNull(coverView.tag)
                assertEquals(
                    R.drawable.bg_file_cover_placeholder,
                    org.robolectric.Shadows.shadowOf(coverView.background).createdFromResId
                )

                // Recycle the same ViewHolder onto regular item (index 2 after shared DateHeader) -> restores progress & backdrop.
                adapter.bindViewHolder(holder, 2)
                assertEquals(normalComic.name, nameView.text.toString())
                assertEquals(storageRoot.absolutePath, pathView.text.toString())
                org.junit.Assert.assertNull(contentView.contentDescription)
                assertEquals(View.VISIBLE, progressView.visibility)
                assertEquals(2, progressView.progress)
                assertEquals(
                    R.color.comiclab_thumbnail_backdrop,
                    org.robolectric.Shadows.shadowOf(coverView.background).createdFromResId
                )

                // Recycle back to missing item -> progress returns to GONE and resets fields.
                adapter.bindViewHolder(holder, 1)
                assertEquals(View.GONE, progressView.visibility)
                assertEquals(0, progressView.progress)
                assertEquals(1, progressView.max)
                org.junit.Assert.assertNull(progressView.contentDescription)

                // Timeless missing NAS omits date segment.
                val timelessHolder = timelessAdapter.createViewHolder(parent, 1)
                timelessAdapter.bindViewHolder(timelessHolder, 1)
                val timelessSub = timelessHolder.itemView.findViewById<TextView>(R.id.tvReadingHistoryPath).text.toString()
                assertEquals("${localized.getString(R.string.source_nas)} · $expectedRedownload", timelessSub)
            } finally {
                adapter.close()
                timelessAdapter.close()
            }
        }
        com.example.comiclab.core.store.ReaderProgressStore.clearSavedReadingProgress(context, normalComic)
        themedHost.pause().stop().destroy()
    }

    @Test
    fun ordinaryEbooksUseTypeIconsAndInvalidatedRowsClearState() {
        val storageRoot = temporaryFolder.newFolder("storage_ebook_inv")
        org.robolectric.shadows.ShadowEnvironment.setExternalStorageDirectory(storageRoot.toPath())
        val shelf = File(storageRoot, "shelf").apply { check(mkdir()) }
        val txtFile = File(shelf, "novel.txt").apply { writeText("hello") }
        val epubFile = File(shelf, "book.epub").apply { writeBytes(byteArrayOf(0x50, 0x4b, 0x03, 0x04)) }
        val cbzFile = File(shelf, "manga.cbz").apply { writeTinyCbz(this) }
        val now = System.currentTimeMillis()
        val items = mutableListOf(
            ReadingHistoryStore.Item(txtFile, now, txtFile.length(), txtFile.lastModified()),
            ReadingHistoryStore.Item(epubFile, now - 1000L, epubFile.length(), epubFile.lastModified()),
            ReadingHistoryStore.Item(cbzFile, now - 2000L, cbzFile.length(), cbzFile.lastModified())
        )
        var invalidatedCount = 0
        val adapter = ReadingHistoryAdapter(
            context = context,
            items = items,
            onItemClick = {},
            onJumpToPath = {},
            onItemsEmptyChanged = {},
            ordinaryOnly = true,
            onOrdinaryInvalidated = { invalidatedCount++ }
        )
        val themedHost = org.robolectric.Robolectric.buildActivity(android.app.Activity::class.java).setup()
        val themedActivity = themedHost.get()
        try {
            val parent = androidx.recyclerview.widget.RecyclerView(themedActivity).apply {
                layoutManager = androidx.recyclerview.widget.LinearLayoutManager(themedActivity)
            }
            val txtHolder = adapter.createViewHolder(parent, 1)
            adapter.bindViewHolder(txtHolder, 1)
            val txtCover = txtHolder.itemView.findViewById<android.widget.ImageView>(R.id.imgReadingHistoryCover)
            org.junit.Assert.assertNull(txtCover.tag)
            assertEquals(R.drawable.file_txt_streamline_core, org.robolectric.Shadows.shadowOf(txtCover.drawable).createdFromResId)
            assertEquals(themedActivity.getString(R.string.ebook_cover), txtCover.contentDescription.toString())
            assertEquals(R.drawable.bg_file_cover_placeholder, org.robolectric.Shadows.shadowOf(txtCover.background).createdFromResId)

            val epubHolder = adapter.createViewHolder(parent, 1)
            adapter.bindViewHolder(epubHolder, 2)
            val epubCover = epubHolder.itemView.findViewById<android.widget.ImageView>(R.id.imgReadingHistoryCover)
            org.junit.Assert.assertNull(epubCover.tag)
            assertEquals(R.drawable.ic_lucide_file, org.robolectric.Shadows.shadowOf(epubCover.drawable).createdFromResId)
            assertEquals(themedActivity.getString(R.string.ebook_cover), epubCover.contentDescription.toString())

            val cbzHolder = adapter.createViewHolder(parent, 1)
            adapter.bindViewHolder(cbzHolder, 3)

            // Mark shelf private and replace cbz content -> rebind clears everything & notifies once.
            assertTrue(com.example.comiclab.core.store.PrivacyStore.addPrivacyDirectory(context, shelf))
            cbzFile.writeBytes(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9))
            adapter.bindViewHolder(cbzHolder, 3)
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

            assertEquals("", cbzHolder.itemView.findViewById<TextView>(R.id.tvReadingHistoryName).text.toString())
            assertEquals("", cbzHolder.itemView.findViewById<TextView>(R.id.tvReadingHistoryPath).text.toString())
            org.junit.Assert.assertNull(cbzHolder.itemView.findViewById<android.widget.ImageView>(R.id.imgReadingHistoryCover).drawable)
            org.junit.Assert.assertNull(cbzHolder.itemView.findViewById<android.widget.ImageView>(R.id.imgReadingHistoryCover).tag)
            assertEquals(View.GONE, cbzHolder.itemView.findViewById<android.widget.ProgressBar>(R.id.progressPanelReading).visibility)
            org.junit.Assert.assertFalse(cbzHolder.itemView.findViewById<View>(R.id.layoutReadingHistoryForeground).isClickable)
            assertEquals(View.GONE, cbzHolder.itemView.findViewById<View>(R.id.btnReadingHistoryItemOptions).visibility)
            assertEquals(1, invalidatedCount)
        } finally {
            adapter.close()
            themedHost.pause().stop().destroy()
        }
    }

    @Test
    fun ordinaryDeleteRemovesNonLastItemSafelyAndHandlesFailure() {
        val storageRoot = temporaryFolder.newFolder("storage_del_hist")
        org.robolectric.shadows.ShadowEnvironment.setExternalStorageDirectory(storageRoot.toPath())
        val ordinaryDir = File(storageRoot, "pub").apply { check(mkdir()) }
        val hiddenDir = File(storageRoot, "priv").apply { check(mkdir()) }
        val bookA = File(ordinaryDir, "a.cbz").apply { writeTinyCbz(this) }
        val bookB = File(ordinaryDir, "b.cbz").apply { writeTinyCbz(this) }
        val privBook = File(hiddenDir, "secret.cbz").apply { writeTinyCbz(this) }
        assertTrue(com.example.comiclab.core.store.PrivacyStore.addPrivacyDirectory(context, hiddenDir))

        ReadingHistoryStore.record(context, bookA)
        ReadingHistoryStore.record(context, bookB)
        ReadingHistoryStore.record(context, privBook)
        val snapshot = ReadingHistoryStore.items(context).filter { it.file != privBook }.toMutableList()
        val emptyStates = mutableListOf<Boolean>()
        var deleteFailed = 0
        val adapter = ReadingHistoryAdapter(
            context = context,
            items = snapshot,
            onItemClick = {},
            onJumpToPath = {},
            onItemsEmptyChanged = { emptyStates.add(it) },
            ordinaryOnly = true,
            onOrdinaryDeleteFailed = { deleteFailed++ }
        )
        try {
            // Non-last item delete succeeds, notifies with false, preserves the remaining ordinary item and privBook.
            val nonLast = snapshot.first()
            val expectedRemaining = snapshot[1].file
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(
                adapter,
                "removeItem",
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(ReadingHistoryStore.Item::class.java, nonLast)
            )
            assertEquals(listOf(false), emptyStates)
            assertEquals(setOf(expectedRemaining.absolutePath, privBook.absolutePath), ReadingHistoryStore.items(context).map { it.file.absolutePath }.toSet())
            assertEquals(0, deleteFailed)

            // Replace remaining ordinary item on disk, then try removing -> refuses & invokes onOrdinaryDeleteFailed.
            val remaining = snapshot.single()
            expectedRemaining.writeBytes(byteArrayOf(9, 9, 9, 9, 9, 9, 9))
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(
                adapter,
                "removeItem",
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(ReadingHistoryStore.Item::class.java, remaining)
            )
            assertEquals(1, deleteFailed)
            assertEquals(1, snapshot.size)
            assertTrue(ReadingHistoryStore.items(context).any { it.file == expectedRemaining })
        } finally {
            adapter.close()
        }
    }

    private fun writeTinyCbz(file: File) {
        java.util.zip.ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(java.util.zip.ZipEntry("001.png"))
            zip.write(byteArrayOf(1, 2, 3, 4))
            zip.closeEntry()
        }
    }

    private fun createMissingNasCache(
        share: com.example.comiclab.core.nas.NasShareProfile,
        entry: com.example.comiclab.core.nas.NasDirectoryEntry
    ): File {
        val cacheRoot = com.example.comiclab.core.nas.NasShareArchiveDownloader.cacheDirectory(context.cacheDir)
        val cached = com.example.comiclab.core.nas.NasShareArchiveDownloader.cacheFile(cacheRoot, share, entry)
        cached.parentFile?.mkdirs()
        writeTinyCbz(cached)
        com.example.comiclab.core.nas.NasCachedArchiveStore.prepareForReading(context, cached, share, entry, downloaded = true)
        assertTrue(cached.delete())
        assertTrue(com.example.comiclab.core.nas.NasCachedArchiveStore.isMissingCacheFile(context, cached))
        return cached
    }
}
