package com.example.comiclab.ui.browser.panels

import com.example.comiclab.R
import com.example.comiclab.core.store.FavoriteComicStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.rules.TemporaryFolder
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], shadows = [com.example.comiclab.ShadowManageExternalStorage::class])
class FavoriteComicAdapterRobolectricTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val context = RuntimeEnvironment.getApplication()

    @Before
    fun clearFavorites() {
        FavoriteComicStore.clear(context)
    }

    @After
    fun clearFavoritesAfterTest() {
        FavoriteComicStore.clear(context)
        com.example.comiclab.core.store.PrivacyStore.privacyDirectories(context)
            .forEach { com.example.comiclab.core.store.PrivacyStore.removePrivacyDirectory(context, File(it)) }
        com.example.comiclab.core.nas.NasShareArchiveDownloader.cacheDirectory(context.cacheDir).deleteRecursively()
        com.example.comiclab.ui.privacy.PrivacySessionManager.lock()
        com.example.comiclab.ShadowManageExternalStorage.allowed = true
    }

    @Test
    fun bindsComicNameAndPathAndClickReportsSelectedItemWithoutChangingStore() {
        val firstComic = comicFile("first.cbz")
        val selectedComic = comicFile("selected.cbz")
        FavoriteComicStore.record(context, firstComic)
        FavoriteComicStore.record(context, selectedComic)
        val storedItemsBeforeClick = FavoriteComicStore.items(context)
        val clickedItems = mutableListOf<FavoriteComicStore.Item>()
        var emptyChanged: Boolean? = null
        val adapter = FavoriteComicAdapter(
            context = context,
            items = storedItemsBeforeClick.toMutableList(),
            onItemClick = clickedItems::add,
            onJumpToPath = {},
            onItemsEmptyChanged = { emptyChanged = it }
        )

        try {
            assertEquals(2, adapter.itemCount)
            withVisibleRecyclerViewHolder(adapter, 1) { holder ->
                assertEquals(selectedComic.name, holder.tvName.text.toString())
                assertEquals(temporaryFolder.root.absolutePath, holder.tvPath.text.toString())
                assertTrue(holder.content.performClick())
            }

            assertEquals(listOf(storedItemsBeforeClick[1]), clickedItems)
            assertEquals(storedItemsBeforeClick, FavoriteComicStore.items(context))

            val emptyAdapter = FavoriteComicAdapter(context, mutableListOf(), {}, {}, { emptyChanged = it })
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
        val storageRoot = temporaryFolder.newFolder("storage_missing_fav")
        org.robolectric.shadows.ShadowEnvironment.setExternalStorageDirectory(storageRoot.toPath())
        val normalComic = File(storageRoot, "regular.cbz").apply { writeTinyCbz(this) }
        val share = com.example.comiclab.core.nas.NasShareProfile("s1", "NAS", "127.0.0.1", "comics", "u", false)
        val missingEntry = com.example.comiclab.core.nas.NasDirectoryEntry("fav-nas.cbz", "sub/fav-nas.cbz", false, 64L, 1_700_000_000_000L)
        val missingFile = createMissingNasCache(share, missingEntry)
        val timedItem = FavoriteComicStore.Item(missingFile, System.currentTimeMillis(), 64L, 1_700_000_000_000L)
        val timelessItem = FavoriteComicStore.Item(missingFile, 0L, 64L, 1_700_000_000_000L)
        val regularItem = FavoriteComicStore.Item(normalComic, System.currentTimeMillis() - 5000L, normalComic.length(), normalComic.lastModified())
        assertTrue(com.example.comiclab.core.store.ReaderProgressStore.prepareSave(context, normalComic, 2, 0, totalCount = 6).commit())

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
            val adapter = FavoriteComicAdapter(
                context = localized,
                items = mutableListOf(timedItem, regularItem),
                onItemClick = {},
                onJumpToPath = {},
                onItemsEmptyChanged = {},
                ordinaryOnly = true
            )
            val timelessAdapter = FavoriteComicAdapter(
                context = localized,
                items = mutableListOf(timelessItem),
                onItemClick = {},
                onJumpToPath = {},
                onItemsEmptyChanged = {},
                ordinaryOnly = true
            )
            try {
                val holder = adapter.createViewHolder(parent, 0)
                adapter.onBindViewHolder(holder, 0)
                val timedSub = "${localized.getString(R.string.source_nas)} · ${localized.getString(R.string.today)} · $expectedRedownload"
                assertEquals(missingFile.name, holder.tvName.text.toString())
                assertEquals(timedSub, holder.tvPath.text.toString())
                assertEquals(
                    localized.getString(R.string.home_a11y_book_summary, missingFile.name, timedSub),
                    holder.content.contentDescription.toString()
                )
                assertEquals(android.view.View.GONE, holder.progress.visibility)
                org.junit.Assert.assertNull(holder.imgCover.tag)
                assertEquals(
                    R.drawable.bg_file_cover_placeholder,
                    org.robolectric.Shadows.shadowOf(holder.imgCover.background).createdFromResId
                )

                adapter.onBindViewHolder(holder, 1)
                assertEquals(normalComic.name, holder.tvName.text.toString())
                assertEquals(storageRoot.absolutePath, holder.tvPath.text.toString())
                org.junit.Assert.assertNull(holder.content.contentDescription)
                assertEquals(android.view.View.VISIBLE, holder.progress.visibility)
                assertEquals(3, holder.progress.progress)
                assertEquals(
                    R.color.comiclab_thumbnail_backdrop,
                    org.robolectric.Shadows.shadowOf(holder.imgCover.background).createdFromResId
                )

                adapter.onBindViewHolder(holder, 0)
                assertEquals(android.view.View.GONE, holder.progress.visibility)
                assertEquals(0, holder.progress.progress)
                assertEquals(1, holder.progress.max)
                org.junit.Assert.assertNull(holder.progress.contentDescription)

                val timelessHolder = timelessAdapter.createViewHolder(parent, 0)
                timelessAdapter.onBindViewHolder(timelessHolder, 0)
                assertEquals("${localized.getString(R.string.source_nas)} · $expectedRedownload", timelessHolder.tvPath.text.toString())
            } finally {
                adapter.close()
                timelessAdapter.close()
            }
        }
        com.example.comiclab.core.store.ReaderProgressStore.clearSavedReadingProgress(context, normalComic)
        themedHost.pause().stop().destroy()
    }

    @Test
    fun ordinaryEbooksInvalidationAndDeleteBehavior() {
        val storageRoot = temporaryFolder.newFolder("storage_fav_ops")
        org.robolectric.shadows.ShadowEnvironment.setExternalStorageDirectory(storageRoot.toPath())
        val pub = File(storageRoot, "pub").apply { check(mkdir()) }
        val priv = File(storageRoot, "priv").apply { check(mkdir()) }
        val txt = File(pub, "story.txt").apply { writeText("txt") }
        val mobi = File(pub, "novel.mobi").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val book = File(pub, "comic.cbz").apply { writeTinyCbz(this) }
        val privBook = File(priv, "hidden.cbz").apply { writeTinyCbz(this) }
        assertTrue(com.example.comiclab.core.store.PrivacyStore.addPrivacyDirectory(context, priv))

        FavoriteComicStore.record(context, txt)
        FavoriteComicStore.record(context, mobi)
        FavoriteComicStore.record(context, book)
        FavoriteComicStore.record(context, privBook)
        val snapshot = FavoriteComicStore.items(context).filter { it.file != privBook }.toMutableList()
        val emptyStates = mutableListOf<Boolean>()
        var invalidated = 0
        var deleteFailed = 0
        val adapter = FavoriteComicAdapter(
            context = context,
            items = snapshot,
            onItemClick = {},
            onJumpToPath = {},
            onItemsEmptyChanged = { emptyStates.add(it) },
            ordinaryOnly = true,
            onOrdinaryInvalidated = { invalidated++ },
            onOrdinaryDeleteFailed = { deleteFailed++ }
        )
        val themedHost = org.robolectric.Robolectric.buildActivity(android.app.Activity::class.java).setup()
        val themedActivity = themedHost.get()
        try {
            val parent = androidx.recyclerview.widget.RecyclerView(themedActivity).apply {
                layoutManager = androidx.recyclerview.widget.LinearLayoutManager(themedActivity)
            }
            val hTxt = adapter.createViewHolder(parent, 0)
            adapter.onBindViewHolder(hTxt, 0)
            assertEquals(R.drawable.file_txt_streamline_core, org.robolectric.Shadows.shadowOf(hTxt.imgCover.drawable).createdFromResId)
            assertEquals(themedActivity.getString(R.string.ebook_cover), hTxt.imgCover.contentDescription.toString())
            assertEquals(R.drawable.bg_file_cover_placeholder, org.robolectric.Shadows.shadowOf(hTxt.imgCover.background).createdFromResId)

            val hMobi = adapter.createViewHolder(parent, 0)
            adapter.onBindViewHolder(hMobi, 1)
            assertEquals(R.drawable.ic_lucide_file, org.robolectric.Shadows.shadowOf(hMobi.imgCover.drawable).createdFromResId)
            assertEquals(themedActivity.getString(R.string.ebook_cover), hMobi.imgCover.contentDescription.toString())

            // Non-last delete removes txt while keeping mobi, book, and privBook intact.
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(
                adapter,
                "removeItem",
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(FavoriteComicStore.Item::class.java, snapshot[0])
            )
            assertEquals(listOf(false), emptyStates)
            assertTrue(FavoriteComicStore.items(context).any { it.file == privBook })
            assertTrue(FavoriteComicStore.items(context).none { it.file == txt })

            // Marking pub private invalidates remaining rows on bind and blocks delete even if unlocked.
            assertTrue(com.example.comiclab.core.store.PrivacyStore.addPrivacyDirectory(context, pub))
            val hInvalid = adapter.createViewHolder(parent, 0)
            adapter.onBindViewHolder(hInvalid, 1)
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            assertEquals("", hInvalid.tvName.text.toString())
            assertEquals("", hInvalid.tvPath.text.toString())
            org.junit.Assert.assertNull(hInvalid.imgCover.drawable)
            assertEquals(android.view.View.GONE, hInvalid.progress.visibility)
            org.junit.Assert.assertFalse(hInvalid.content.isClickable)
            assertEquals(android.view.View.GONE, hInvalid.btnOptions.visibility)
            assertEquals(1, invalidated)

            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(
                adapter,
                "removeItem",
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(FavoriteComicStore.Item::class.java, snapshot.last())
            )
            assertEquals(1, deleteFailed)
            assertTrue(FavoriteComicStore.items(context).any { it.file == book })
        } finally {
            adapter.close()
            themedHost.pause().stop().destroy()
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
        return cached
    }
}
