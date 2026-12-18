package com.example.comiclab.core.store

import com.example.comiclab.ShadowManageExternalStorage
import com.example.comiclab.core.nas.NasCachedArchiveStore
import com.example.comiclab.core.nas.NasDirectoryEntry
import com.example.comiclab.core.nas.NasShareArchiveDownloader
import com.example.comiclab.core.nas.NasShareProfile
import com.example.comiclab.ui.privacy.PrivacyAccessGuard
import com.example.comiclab.ui.privacy.PrivacySessionManager
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowEnvironment

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], shadows = [ShadowManageExternalStorage::class])
class NasCacheRecoveryRobolectricTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    @Before
    fun setUp() {
        ShadowManageExternalStorage.allowed = true
        PrivacySessionManager.lock()
        PrivacySessionManager.consumePendingNormalRestorePath()
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("reading_history_prefs", 0).edit().clear().commit()
        app.getSharedPreferences("favorite_comic_prefs", 0).edit().clear().commit()
        app.getSharedPreferences("favorite_path_prefs", 0).edit().clear().commit()
    }

    @After
    fun tearDown() {
        ShadowManageExternalStorage.allowed = true
        PrivacySessionManager.lock()
        PrivacySessionManager.consumePendingNormalRestorePath()
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("reading_history_prefs", 0).edit().clear().commit()
        app.getSharedPreferences("favorite_comic_prefs", 0).edit().clear().commit()
        app.getSharedPreferences("favorite_path_prefs", 0).edit().clear().commit()
    }
    @Test
    fun restoresLegacyProgressForTheSameVersionAndKeepsUpdatedVersionSeparate() {
        val context = RuntimeEnvironment.getApplication()
        val cache = NasShareArchiveDownloader.cacheDirectory(context.cacheDir)
        val share = NasShareProfile("share", "Books", "fixture.invalid", "books", "", false)
        val entry = NasDirectoryEntry("book.cbz", "shelf\\book.cbz", false, 4, 1_700_000_000_000L)
        val file = NasShareArchiveDownloader.cacheFile(cache, share, entry)
        val legacyTimestamp = 1_710_000_000_000L
        file.parentFile!!.mkdirs()
        file.writeText("book")
        assertTrue(file.setLastModified(legacyTimestamp))
        assertTrue(ReaderProgressStore.prepareSave(context, file, 3, -27).commit())
        NasCachedArchiveStore.prepareForReading(context, file, share, entry, downloaded = false)

        assertTrue(NasShareArchiveDownloader.clearCache(context.cacheDir).completed)
        assertEquals(entry.relativePath, NasCachedArchiveStore.source(context, file)?.relativePath)
        file.parentFile!!.mkdirs()
        file.writeText("book")
        assertEquals(0 to 0, ReaderProgressStore.readPositionAndOffset(context, file))
        NasCachedArchiveStore.prepareForReading(context, file, share, entry, downloaded = true)
        assertEquals(legacyTimestamp, file.lastModified())
        assertEquals(3 to -27, ReaderProgressStore.readPositionAndOffset(context, file))

        val revision = entry.copy(modifiedAt = entry.modifiedAt + 2000)
        val revised = NasShareArchiveDownloader.cacheFile(cache, share, revision)
        revised.parentFile!!.mkdirs()
        revised.writeText("new!")
        NasCachedArchiveStore.prepareForReading(context, revised, share, revision, downloaded = true)
        assertEquals(0 to 0, ReaderProgressStore.readPositionAndOffset(context, revised))
        assertEquals(3 to -27, ReaderProgressStore.readPositionAndOffset(context, file))
    }

    @Test
    fun evictingCachedArchiveKeepsNasEntriesVisible() {
        val context = RuntimeEnvironment.getApplication()
        val cache = NasShareArchiveDownloader.cacheDirectory(context.cacheDir)
        val share = NasShareProfile("share", "Books", "fixture.invalid", "books", "", false)
        val entry = NasDirectoryEntry("book.cbz", "shelf\\book.cbz", false, 4, 1_700_000_000_000L)
        val file = NasShareArchiveDownloader.cacheFile(cache, share, entry)
        file.parentFile!!.mkdirs()
        file.writeText("book")
        assertEquals(FavoriteComicStore.RecordResult.ADDED, FavoriteComicStore.record(context, file))
        ReadingHistoryStore.record(context, file)

        assertTrue(NasShareArchiveDownloader.clearCache(context.cacheDir).completed)
        assertEquals(listOf(file), FavoriteComicStore.items(context).map { it.file })
        assertEquals(listOf(file), ReadingHistoryStore.items(context).map { it.file })
    }

    @Test
    fun ordinaryDomainAllowsValidNasCacheWithoutStoragePermissionAndRejectsInvalidCachePaths() {
        val context = RuntimeEnvironment.getApplication()
        val externalRoot = temporaryFolder.newFolder("external")
        ShadowEnvironment.setExternalStorageDirectory(externalRoot.toPath())
        val externalBook = File(externalRoot, "local.cbz").apply { writeText("local") }

        val cache = NasShareArchiveDownloader.cacheDirectory(context.cacheDir)
        val share = NasShareProfile("share", "Books", "fixture.invalid", "books", "", false)
        val entry = NasDirectoryEntry("book.cbz", "shelf\\book.cbz", false, 4, 1_700_000_000_000L)
        val cachedFile = NasShareArchiveDownloader.cacheFile(cache, share, entry)
        cachedFile.parentFile!!.mkdirs()
        cachedFile.writeText("book")
        assertEquals(FavoriteComicStore.RecordResult.ADDED, FavoriteComicStore.record(context, externalBook))
        assertEquals(FavoriteComicStore.RecordResult.ADDED, FavoriteComicStore.record(context, cachedFile))
        ReadingHistoryStore.record(context, externalBook)
        ReadingHistoryStore.record(context, cachedFile)

        val invalidVersionDirFile = File(cache, "not-64-hex/book.cbz").apply {
            parentFile!!.mkdirs()
            writeText("bad")
        }
        val invalidExtensionFile = File(cachedFile.parentFile!!, "notes.unknown").apply {
            writeText("bad")
        }
        val unrelatedCacheFile = File(context.cacheDir, "other/book.cbz").apply {
            parentFile!!.mkdirs()
            writeText("bad")
        }
        val dotSegmentCacheFile = File(cache, "${cachedFile.parentFile!!.name}/../${cachedFile.parentFile!!.name}/book.cbz")

        // Even with storage permission revoked and privacy unlocked, valid NAS cache books pass ordinary checks
        // while external local books, non-cache internal files, dot segments, and NAS cache directories are rejected.
        assertTrue(PrivacySessionManager.enterPrivacySpace(externalRoot.absolutePath, PrivacySessionManager.sessionEpoch))
        ShadowManageExternalStorage.allowed = false

        val resolvedCache = PrivacyAccessGuard.resolveOrdinaryBook(context, cachedFile)
        assertEquals(PrivacyAccessGuard.OrdinaryBookDomain.NAS_CACHE, resolvedCache?.domain)
        assertNull(PrivacyAccessGuard.resolveOrdinaryBook(context, externalBook))
        assertNull(PrivacyAccessGuard.resolveOrdinaryBook(context, invalidVersionDirFile))
        assertNull(PrivacyAccessGuard.resolveOrdinaryBook(context, invalidExtensionFile))
        assertNull(PrivacyAccessGuard.resolveOrdinaryBook(context, unrelatedCacheFile))
        assertNull(PrivacyAccessGuard.resolveOrdinaryBook(context, dotSegmentCacheFile))
        assertNull(PrivacyAccessGuard.resolveOrdinaryLocalDirectory(context, cache))
        assertNull(PrivacyAccessGuard.resolveOrdinaryLocalDirectory(context, cachedFile.parentFile!!))

        assertEquals(
            listOf(cachedFile),
            FavoriteComicStore.itemsOrNull(context) { PrivacyAccessGuard.isOrdinaryBookPath(context, it) }?.map { it.file }
        )
        assertEquals(
            listOf(cachedFile),
            ReadingHistoryStore.itemsOrNull(context) { PrivacyAccessGuard.isOrdinaryBookPath(context, it) }?.map { it.file }
        )

        // Evict cache: missing NAS cache remains visible and can be targeted-removed unless re-downloaded first.
        assertTrue(NasShareArchiveDownloader.clearCache(context.cacheDir).completed)
        assertTrue(NasCachedArchiveStore.isMissingCacheFile(context, cachedFile))
        val missingHistory = ReadingHistoryStore.itemsOrNull(context) {
            PrivacyAccessGuard.isOrdinaryBookPath(context, it)
        }!!
        assertEquals(listOf(cachedFile), missingHistory.map { it.file })

        // Re-downloaded before removal commit -> MissingNasCache removal refuses and preserves record.
        cachedFile.parentFile!!.mkdirs()
        cachedFile.writeText("redownloaded")
        val canonicalCache = File(checkNotNull(PrivacyStore.resolveCanonicalPath(cachedFile)))
        assertFalse(
            ReadingHistoryStore.removeOrdinaryItem(
                context,
                PrivacyAccessGuard.OrdinaryBookRemovalTarget.MissingNasCache(cachedFile, canonicalCache),
                missingHistory.single().lastReadAt
            )
        )
        assertEquals(1, ReadingHistoryStore.itemsOrNull(context) { PrivacyAccessGuard.isOrdinaryBookPath(context, it) }?.size)

        // Evict again -> MissingNasCache removal succeeds and disappears on re-read.
        assertTrue(NasShareArchiveDownloader.clearCache(context.cacheDir).completed)
        assertTrue(
            ReadingHistoryStore.removeOrdinaryItem(
                context,
                PrivacyAccessGuard.OrdinaryBookRemovalTarget.MissingNasCache(cachedFile, canonicalCache),
                missingHistory.single().lastReadAt
            )
        )
        assertTrue(
            ReadingHistoryStore.itemsOrNull(context) { PrivacyAccessGuard.isOrdinaryBookPath(context, it) }!!.isEmpty()
        )
        val favoriteEntry = FavoriteComicStore.itemsOrNull(context) { PrivacyAccessGuard.isOrdinaryBookPath(context, it) }!!.single()
        assertTrue(
            FavoriteComicStore.removeOrdinaryItem(
                context,
                PrivacyAccessGuard.OrdinaryBookRemovalTarget.MissingNasCache(cachedFile, canonicalCache),
                favoriteEntry.addedAt
            )
        )
        assertTrue(
            FavoriteComicStore.itemsOrNull(context) { PrivacyAccessGuard.isOrdinaryBookPath(context, it) }!!.isEmpty()
        )
    }
}
