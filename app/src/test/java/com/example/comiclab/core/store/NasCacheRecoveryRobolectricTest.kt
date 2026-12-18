package com.example.comiclab.core.store

import com.example.comiclab.ShadowManageExternalStorage
import com.example.comiclab.core.nas.NasArchiveSource
import com.example.comiclab.core.nas.NasCachedArchiveStore
import com.example.comiclab.core.nas.NasDirectoryEntry
import com.example.comiclab.core.nas.NasShareArchiveDownloader
import com.example.comiclab.core.nas.NasShareProfile
import com.example.comiclab.core.settings.ComicLabProgressFileVersion
import com.example.comiclab.ui.privacy.PrivacyAccessGuard
import com.example.comiclab.ui.privacy.PrivacySessionManager
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
        app.getSharedPreferences("reader_prefs", 0).edit().clear().commit()
        app.getSharedPreferences("nas_cached_archive_sources", 0).edit().clear().commit()
        NasShareArchiveDownloader.clearCache(app.cacheDir)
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
        app.getSharedPreferences("reader_prefs", 0).edit().clear().commit()
        app.getSharedPreferences("nas_cached_archive_sources", 0).edit().clear().commit()
        NasShareArchiveDownloader.clearCache(app.cacheDir)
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

    @Test
    fun reconcileOfflineTimestampFixesInterruptedPublishWithoutTouchingSourceAndRespectsPendingOrMissingProgress() {
        val context = RuntimeEnvironment.getApplication()
        val cache = NasShareArchiveDownloader.cacheDirectory(context.cacheDir)
        val share = NasShareProfile("share", "Books", "fixture.invalid", "books", "", false)
        val entry = NasDirectoryEntry("book.cbz", "shelf\\book.cbz", false, 4, 1_700_000_000_000L)
        val file = NasShareArchiveDownloader.cacheFile(cache, share, entry)
        val expectedCanonical = File(checkNotNull(PrivacyStore.resolveCanonicalPath(file)))

        // 1. Saved progress exists under legacyTimestamp, then cache is re-published with wrong timestamp
        //    and no prepareForReading source update (simulating interruption right after publish).
        val legacyTimestamp = 1_710_000_000_000L
        val wrongPublishTimestamp = 1_720_000_000_000L
        file.parentFile!!.mkdirs()
        file.writeText("book")
        assertTrue(file.setLastModified(legacyTimestamp))
        assertTrue(ReaderProgressStore.prepareSave(context, file, 4, -30, coveredPosition = 5, totalCount = 20).commit())
        NasCachedArchiveStore.prepareForReading(context, file, share, entry, downloaded = false)
        val existingSource = NasCachedArchiveStore.source(context, file)
        assertEquals(NasArchiveSource("share", "fixture.invalid", "books", "shelf\\book.cbz"), existingSource)

        assertTrue(file.setLastModified(wrongPublishTimestamp))
        assertFalse(ReaderProgressStore.hasSavedReadingProgress(context, file))
        assertEquals(legacyTimestamp, NasCachedArchiveStore.expectedProgressTimestamp(context, file))

        val initialSnapshot = checkNotNull(ComicLabProgressFileVersion.read(file))
        val fixedResult = NasCachedArchiveStore.reconcileOfflineTimestampForReading(
            context = context,
            file = file,
            expectedCanonicalTarget = expectedCanonical,
            expectedVersion = initialSnapshot
        )
        assertEquals(
            NasCachedArchiveStore.OfflineTimestampResult.Ready(
                ComicLabProgressFileVersion(initialSnapshot.fileSize, legacyTimestamp)
            ),
            fixedResult
        )
        assertEquals(legacyTimestamp, file.lastModified())
        assertTrue(ReaderProgressStore.hasSavedReadingProgress(context, file))
        assertEquals(4 to -30, ReaderProgressStore.readPositionAndOffset(context, file))
        assertEquals(existingSource, NasCachedArchiveStore.source(context, file))

        // 2. Same interruption case when no source prefs entry exists yet: offline repair does not fabricate source.
        val unsourcedEntry = NasDirectoryEntry("nosrc.cbz", "shelf\\nosrc.cbz", false, 5, 1_700_000_005_000L)
        val unsourcedFile = NasShareArchiveDownloader.cacheFile(cache, share, unsourcedEntry)
        val unsourcedCanonical = File(checkNotNull(PrivacyStore.resolveCanonicalPath(unsourcedFile)))
        val unsourcedLegacyTime = 1_715_000_000_000L
        unsourcedFile.parentFile!!.mkdirs()
        unsourcedFile.writeText("nosrc")
        assertTrue(unsourcedFile.setLastModified(unsourcedLegacyTime))
        assertTrue(ReaderProgressStore.prepareSave(context, unsourcedFile, 2, -10).commit())
        assertNull(NasCachedArchiveStore.source(context, unsourcedFile))
        assertTrue(unsourcedFile.setLastModified(wrongPublishTimestamp))
        val unsourcedResult = NasCachedArchiveStore.reconcileOfflineTimestampForReading(
            context = context,
            file = unsourcedFile,
            expectedCanonicalTarget = unsourcedCanonical,
            expectedVersion = checkNotNull(ComicLabProgressFileVersion.read(unsourcedFile))
        )
        assertTrue(unsourcedResult is NasCachedArchiveStore.OfflineTimestampResult.Ready)
        assertEquals(unsourcedLegacyTime, unsourcedFile.lastModified())
        assertEquals(2 to -10, ReaderProgressStore.readPositionAndOffset(context, unsourcedFile))
        assertNull(NasCachedArchiveStore.source(context, unsourcedFile))

        // 3. Pending (uncommitted) queued progress in ReaderProgressStore is also matched offline.
        val pendingEntry = NasDirectoryEntry("pending.cbz", "shelf\\pending.cbz", false, 6, 1_700_000_010_000L)
        val pendingFile = NasShareArchiveDownloader.cacheFile(cache, share, pendingEntry)
        val pendingCanonical = File(checkNotNull(PrivacyStore.resolveCanonicalPath(pendingFile)))
        val pendingTimestamp = 1_718_000_000_000L
        pendingFile.parentFile!!.mkdirs()
        pendingFile.writeText("queued")
        assertTrue(pendingFile.setLastModified(pendingTimestamp))
        val pendingKey = ReaderProgressStore.readerArchiveKey(pendingFile)
        ReaderProgressStore.enqueueSave(context, pendingKey, 7, -42, coveredPosition = 8, totalCount = 15) { }
        try {
            assertTrue(pendingFile.setLastModified(wrongPublishTimestamp))
            val pendingResult = NasCachedArchiveStore.reconcileOfflineTimestampForReading(
                context = context,
                file = pendingFile,
                expectedCanonicalTarget = pendingCanonical,
                expectedVersion = checkNotNull(ComicLabProgressFileVersion.read(pendingFile))
            )
            assertEquals(
                NasCachedArchiveStore.OfflineTimestampResult.Ready(
                    ComicLabProgressFileVersion(pendingFile.length(), pendingTimestamp)
                ),
                pendingResult
            )
            assertEquals(pendingTimestamp, pendingFile.lastModified())
            assertEquals(7 to -42, ReaderProgressStore.readPositionAndOffset(context, pendingFile))
        } finally {
            ReaderProgressStore.clearSavedReadingProgress(context, pendingFile)
        }

        // 4. No progress recorded: leaves timestamp untouched.
        val unreadEntry = NasDirectoryEntry("unread.cbz", "shelf\\unread.cbz", false, 4, 1_700_000_020_000L)
        val unreadFile = NasShareArchiveDownloader.cacheFile(cache, share, unreadEntry)
        val unreadCanonical = File(checkNotNull(PrivacyStore.resolveCanonicalPath(unreadFile)))
        val unreadTime = 1_725_000_000_000L
        unreadFile.parentFile!!.mkdirs()
        unreadFile.writeText("new!")
        assertTrue(unreadFile.setLastModified(unreadTime))
        val unreadSnapshot = checkNotNull(ComicLabProgressFileVersion.read(unreadFile))
        assertEquals(
            NasCachedArchiveStore.OfflineTimestampResult.Ready(unreadSnapshot),
            NasCachedArchiveStore.reconcileOfflineTimestampForReading(
                context = context,
                file = unreadFile,
                expectedCanonicalTarget = unreadCanonical,
                expectedVersion = unreadSnapshot
            )
        )
        assertEquals(unreadTime, unreadFile.lastModified())
        assertFalse(ReaderProgressStore.hasSavedReadingProgress(context, unreadFile))
    }

    @Test
    fun reconcileOfflineTimestampRejectsVersionIsolationStaleSnapshotAndPreWriteCancellation() {
        val context = RuntimeEnvironment.getApplication()
        val cache = NasShareArchiveDownloader.cacheDirectory(context.cacheDir)
        val share = NasShareProfile("share", "Books", "fixture.invalid", "books", "", false)
        val v1 = NasDirectoryEntry("book.cbz", "shelf\\book.cbz", false, 4, 1_700_000_000_000L)
        val v2 = v1.copy(modifiedAt = v1.modifiedAt + 5000L)
        val fileV1 = NasShareArchiveDownloader.cacheFile(cache, share, v1)
        val fileV2 = NasShareArchiveDownloader.cacheFile(cache, share, v2)
        val canonicalV1 = File(checkNotNull(PrivacyStore.resolveCanonicalPath(fileV1)))
        val canonicalV2 = File(checkNotNull(PrivacyStore.resolveCanonicalPath(fileV2)))

        // Same file name and exact same size in different version directory -> must never match across versions.
        val v1Time = 1_710_000_000_000L
        val v2Time = 1_720_000_000_000L
        fileV1.parentFile!!.mkdirs()
        fileV1.writeText("same")
        assertTrue(fileV1.setLastModified(v1Time))
        assertTrue(ReaderProgressStore.prepareSave(context, fileV1, 3, -15).commit())

        fileV2.parentFile!!.mkdirs()
        fileV2.writeText("same")
        assertTrue(fileV2.setLastModified(v2Time))
        val snapshotV2 = checkNotNull(ComicLabProgressFileVersion.read(fileV2))
        assertEquals(
            NasCachedArchiveStore.OfflineTimestampResult.Ready(snapshotV2),
            NasCachedArchiveStore.reconcileOfflineTimestampForReading(
                context = context,
                file = fileV2,
                expectedCanonicalTarget = canonicalV2,
                expectedVersion = snapshotV2
            )
        )
        assertEquals(v2Time, fileV2.lastModified())
        assertFalse(ReaderProgressStore.hasSavedReadingProgress(context, fileV2))

        // Prepare interrupted v1 file, test cancellation before write -> Cancelled, timestamp unchanged, progress preserved.
        val brokenTime = 1_725_000_000_000L
        assertTrue(fileV1.setLastModified(brokenTime))
        NasCachedArchiveStore.prepareForReading(context, fileV1, share, v1, downloaded = false)
        assertTrue(fileV1.setLastModified(brokenTime))
        val v1BrokenSnapshot = checkNotNull(ComicLabProgressFileVersion.read(fileV1))
        val calls = AtomicInteger(0)
        val cancelledResult = NasCachedArchiveStore.reconcileOfflineTimestampForReading(
            context = context,
            file = fileV1,
            expectedCanonicalTarget = canonicalV1,
            expectedVersion = v1BrokenSnapshot,
            isActive = { calls.incrementAndGet() <= 1 }
        )
        assertEquals(NasCachedArchiveStore.OfflineTimestampResult.Cancelled, cancelledResult)
        assertEquals(brokenTime, fileV1.lastModified())
        assertNotNull(NasCachedArchiveStore.source(context, fileV1))

        // Stale snapshot (disk changed externally before reconciliation) -> VersionChangedOrUnavailable, no modification.
        val staleSnapshot = ComicLabProgressFileVersion(v1BrokenSnapshot.fileSize, v1BrokenSnapshot.modifiedAt - 1000L)
        assertEquals(
            NasCachedArchiveStore.OfflineTimestampResult.VersionChangedOrUnavailable,
            NasCachedArchiveStore.reconcileOfflineTimestampForReading(
                context = context,
                file = fileV1,
                expectedCanonicalTarget = canonicalV1,
                expectedVersion = staleSnapshot
            )
        )
        assertEquals(brokenTime, fileV1.lastModified())

        // Missing file -> VersionChangedOrUnavailable, keeps existing source & saved progress intact.
        assertTrue(fileV1.delete())
        assertEquals(
            NasCachedArchiveStore.OfflineTimestampResult.VersionChangedOrUnavailable,
            NasCachedArchiveStore.reconcileOfflineTimestampForReading(
                context = context,
                file = fileV1,
                expectedCanonicalTarget = canonicalV1,
                expectedVersion = v1BrokenSnapshot
            )
        )
        assertNotNull(NasCachedArchiveStore.source(context, fileV1))
    }

    @Test
    fun reconcileOfflineTimestampChecksCancellationRightBeforeWrite() {
        val app = RuntimeEnvironment.getApplication()
        val cacheRoot = NasShareArchiveDownloader.cacheDirectory(app.cacheDir)
        val share = NasShareProfile("s1", "NAS", "10.0.0.1", "comics", "u", false)
        val entry = NasDirectoryEntry("book.cbz", "sub/book.cbz", false, 4L, 1_710_000_000_000L)
        val cached = NasShareArchiveDownloader.cacheFile(cacheRoot, share, entry).apply {
            parentFile?.mkdirs()
            writeText("same")
        }
        val expectedTime = 1_720_000_000_000L
        assertTrue(cached.setLastModified(expectedTime))
        assertTrue(ReaderProgressStore.prepareSave(app, cached, 1, 0, totalCount = 5).commit())
        val skewedTime = 1_730_000_000_000L
        assertTrue(cached.setLastModified(skewedTime))
        val snapshot = checkNotNull(ComicLabProgressFileVersion.read(cached))
        val canonical = checkNotNull(PrivacyStore.resolveCanonicalPath(cached)?.let(::File))

        // 1st check: outside lock; 2nd check: inside lock before verify; 3rd check: immediately before alignTimestampLocked.
        val activeCalls = AtomicInteger(0)
        val result = NasCachedArchiveStore.reconcileOfflineTimestampForReading(
            context = app,
            file = cached,
            expectedCanonicalTarget = canonical,
            expectedVersion = snapshot,
            isActive = { activeCalls.incrementAndGet() <= 2 }
        )
        assertEquals(NasCachedArchiveStore.OfflineTimestampResult.Cancelled, result)
        assertEquals(skewedTime, cached.lastModified())
    }
}
