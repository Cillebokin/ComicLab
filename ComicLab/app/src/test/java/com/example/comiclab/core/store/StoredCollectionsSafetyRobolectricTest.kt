package com.example.comiclab.core.store

import android.content.Context
import com.example.comiclab.ShadowManageExternalStorage
import com.example.comiclab.core.settings.ComicLabProgressFileVersion
import com.example.comiclab.ui.privacy.PrivacyAccessGuard
import com.example.comiclab.ui.privacy.PrivacySessionManager
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.ParameterizedRobolectricTestRunner.Parameters
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowEnvironment

@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(sdk = [36], shadows = [ShadowManageExternalStorage::class])
class StoredCollectionsSafetyRobolectricTest(private val kind: Kind) {
    enum class Kind(val preferences: String, val key: String, val limit: Int) {
        COMICS("favorite_comic_prefs", "favorite_comics", 100),
        PATHS("favorite_path_prefs", "favorite_paths", 100),
        HISTORY("reading_history_prefs", "reading_history", 100)
    }

    companion object {
        @JvmStatic
        @Parameters(name = "{0}")
        fun stores(): List<Array<Any>> = Kind.entries.map { arrayOf<Any>(it) }
    }

    @get:Rule val temporaryFolder = TemporaryFolder()
    private val context: Context = RuntimeEnvironment.getApplication()
    private val prefs get() = context.getSharedPreferences(kind.preferences, 0)

    @Before fun reset() {
        ShadowManageExternalStorage.allowed = true
        PrivacySessionManager.lock()
        PrivacySessionManager.consumePendingNormalRestorePath()
        prefs.edit().clear().commit()
        context.getSharedPreferences("privacy_prefs", 0).edit().clear().commit()
    }

    @After fun cleanUp() {
        ShadowManageExternalStorage.allowed = true
        PrivacySessionManager.lock()
        PrivacySessionManager.consumePendingNormalRestorePath()
        prefs.edit().clear().commit()
        context.getSharedPreferences("privacy_prefs", 0).edit().clear().commit()
    }

    private fun target(parent: File, name: String): File = when (kind) {
        Kind.PATHS -> File(parent, name).apply { check(mkdirs()) }
        else -> File(parent, "$name.cbz").apply { writeBytes(byteArrayOf(1, 2, 3)) }
    }

    private fun json(vararg files: File): String = JSONArray().apply {
        files.forEachIndexed { index, file ->
            put(JSONObject().put("path", file.absolutePath).put("addedAt", 100L + index)
                .put("lastReadAt", 200L + index).put("fileSize", 3L).put("modifiedAt", 400L))
        }
    }.toString()

    private fun seed(raw: String) { check(prefs.edit().putString(kind.key, raw).commit()) }
    private fun raw(): String? = prefs.getString(kind.key, null)
    private fun paths(): List<String> = when (kind) {
        Kind.COMICS -> FavoriteComicStore.items(context).map { it.file.absolutePath }
        Kind.PATHS -> FavoritePathStore.items(context).map { it.directory.absolutePath }
        Kind.HISTORY -> ReadingHistoryStore.items(context).map { it.file.absolutePath }
    }

    private fun record(file: File): String = when (kind) {
        Kind.COMICS -> FavoriteComicStore.record(context, file).name
        Kind.PATHS -> FavoritePathStore.record(context, file).name
        Kind.HISTORY -> { ReadingHistoryStore.record(context, file); "HISTORY" }
    }

    private fun merge(file: File?): Int = when (kind) {
        Kind.COMICS -> FavoriteComicStore.merge(context, listOfNotNull(file?.let {
            FavoriteComicStore.Item(it, 1000L, 3L, 400L)
        }))
        Kind.PATHS -> FavoritePathStore.merge(context, listOfNotNull(file?.let {
            FavoritePathStore.Item(it, 1000L)
        }))
        Kind.HISTORY -> ReadingHistoryStore.merge(context, listOfNotNull(file?.let {
            ReadingHistoryStore.Item(it, 1000L, 3L, 400L)
        }))
    }

    private fun remove(file: File) = when (kind) {
        Kind.COMICS -> FavoriteComicStore.remove(context, file)
        Kind.PATHS -> FavoritePathStore.remove(context, file)
        Kind.HISTORY -> ReadingHistoryStore.remove(context, file)
    }

    private fun move(from: File, to: File) = when (kind) {
        Kind.COMICS -> FavoriteComicStore.moveDirectory(context, from, to)
        Kind.PATHS -> FavoritePathStore.moveDirectory(context, from, to)
        Kind.HISTORY -> ReadingHistoryStore.moveDirectory(context, from, to)
    }

    private fun clear() = when (kind) {
        Kind.COMICS -> FavoriteComicStore.clear(context)
        Kind.PATHS -> FavoritePathStore.clear(context)
        Kind.HISTORY -> ReadingHistoryStore.clear(context)
    }

    @Test fun listReadsDoNotRewriteMixedUnavailableRecords() {
        val visible = target(temporaryFolder.root, "visible")
        val missing = File(temporaryFolder.root, "offline.cbz")
        val original = json(missing, visible)
        seed(original)
        repeat(2) {
            assertEquals(listOf(visible.absolutePath), paths())
            assertEquals(original, raw())
        }
        when (kind) {
            Kind.COMICS -> FavoriteComicStore.favoriteFilePaths(context)
            Kind.PATHS -> FavoritePathStore.favoriteDirectoryPaths(context)
            Kind.HISTORY -> Unit
        }
        assertEquals(original, raw())
    }

    @Test fun temporarilyUnavailableStorageReappearsWithOriginalMetadata() {
        val mounted = temporaryFolder.newFolder("mounted")
        val file = target(mounted, "book")
        seed(json(file))
        val original = raw()
        val before = when (kind) {
            Kind.COMICS -> FavoriteComicStore.items(context)
            Kind.PATHS -> FavoritePathStore.items(context)
            Kind.HISTORY -> ReadingHistoryStore.items(context)
        }
        val offline = File(temporaryFolder.root, "offline")
        assertTrue(mounted.renameTo(offline))
        assertTrue(paths().isEmpty())
        assertEquals(original, raw())
        assertTrue(offline.renameTo(mounted))
        val after = when (kind) {
            Kind.COMICS -> FavoriteComicStore.items(context)
            Kind.PATHS -> FavoritePathStore.items(context)
            Kind.HISTORY -> ReadingHistoryStore.items(context)
        }
        assertEquals(before, after)
        assertEquals(original, raw())
    }

    @Test fun addingAnotherItemDoesNotDiscardUnavailableRecords() {
        val missing = File(temporaryFolder.root, "offline.cbz")
        val added = target(temporaryFolder.root, "new")
        seed(json(missing))
        record(added)
        val stored = JSONArray(raw())
        assertEquals(setOf(missing.absolutePath, added.absolutePath),
            (0 until stored.length()).map { stored.getJSONObject(it).getString("path") }.toSet())
    }

    @Test fun mergingAnotherItemDoesNotDiscardUnavailableRecords() {
        val missing = File(temporaryFolder.root, "offline.cbz")
        val added = target(temporaryFolder.root, "new")
        seed(json(missing))
        assertEquals(1, merge(added))
        val stored = JSONArray(raw())
        assertEquals(setOf(missing.absolutePath, added.absolutePath),
            (0 until stored.length()).map { stored.getJSONObject(it).getString("path") }.toSet())
    }

    @Test fun unavailableFavoritesStillCountTowardExistingLimit() {
        if (kind == Kind.HISTORY) return // History retains its existing rolling window.
        val files = (0 until kind.limit).map { File(temporaryFolder.root, "offline-$it.cbz") }
        val original = json(*files.toTypedArray())
        seed(original)
        assertEquals("LIMIT_REACHED", record(target(temporaryFolder.root, "new")))
        assertEquals(original, raw())
    }

    @Test fun readsDoNotNormalizeOrTruncateStoredCollections() {
        val files = (0..kind.limit).map { target(temporaryFolder.root, "book-$it") }
        val original = json(*files.reversed().toTypedArray())
        seed(original)
        paths()
        assertEquals(original, raw())
    }

    @Test fun malformedJsonIsPreservedByEveryMutation() {
        assertCorruptDataProtected("[{\"path\":")
    }

    @Test fun malformedEntryDoesNotBecomePartialCollectionOnWrite() {
        val valid = target(temporaryFolder.root, "valid")
        assertCorruptDataProtected(JSONArray(json(valid)).put(7).toString())
    }

    @Test fun missingPathDoesNotBecomeEmptyCollectionOnWrite() {
        assertCorruptDataProtected("[{\"addedAt\":123}]")
    }

    @Test fun nonArrayJsonDoesNotBecomeEmptyCollectionOnWrite() {
        assertCorruptDataProtected("{}")
    }

    @Test fun trailingContentDoesNotGetDiscardedOnWrite() {
        assertCorruptDataProtected("[] trailing")
    }

    @Test fun nonStringPathDoesNotGetCoercedOnWrite() {
        assertCorruptDataProtected("[{\"path\":123}]")
    }

    @Test fun blankPathDoesNotBecomeEmptyCollectionOnWrite() {
        assertCorruptDataProtected("[{\"path\":\"  \"}]")
    }

    @Test fun removingOneItemKeepsUnrelatedUnavailableRecords() {
        val missing = File(temporaryFolder.root, "offline.cbz")
        val removed = target(temporaryFolder.root, "removed")
        seed(json(missing, removed))
        remove(removed)
        val stored = JSONArray(raw())
        assertEquals(1, stored.length())
        assertEquals(missing.absolutePath, stored.getJSONObject(0).getString("path"))
    }

    @Test fun movingDirectoryKeepsUnrelatedUnavailableRecords() {
        val old = temporaryFolder.newFolder("old")
        val file = target(old, "book")
        val missing = File(temporaryFolder.root, "offline.cbz")
        seed(json(missing, file))
        val new = File(temporaryFolder.root, "new")
        assertTrue(old.renameTo(new))
        move(old, new)
        val stored = JSONArray(raw())
        assertEquals(setOf(missing.absolutePath, File(new, file.name).absolutePath),
            (0 until stored.length()).map { stored.getJSONObject(it).getString("path") }.toSet())
    }

    @Test fun historyAtCapacityEvictsOnlyTheLastStoredItem() {
        if (kind != Kind.HISTORY) return
        val offline = (0 until kind.limit).map { File(temporaryFolder.root, "offline-$it.cbz") }
        seed(json(*offline.toTypedArray()))
        val added = target(temporaryFolder.root, "new")
        record(added)
        val stored = JSONArray(raw())
        assertEquals(listOf(added.absolutePath) + offline.dropLast(1).map { it.absolutePath },
            (0 until stored.length()).map { stored.getJSONObject(it).getString("path") })
    }

    @Test fun wrongPreferenceTypeIsProtectedWithoutCrashingReads() {
        check(prefs.edit().putInt(kind.key, 123).commit())
        assertTrue(paths().isEmpty())
        record(target(temporaryFolder.root, "new"))
        assertEquals(123, prefs.getInt(kind.key, 0))
    }

    private fun assertCorruptDataProtected(original: String) {
        val file = target(temporaryFolder.root, "new")
        val moved = File(temporaryFolder.root, "moved")
        seed(original)
        assertTrue(paths().isEmpty())
        assertEquals(original, raw())
        val result = record(file)
        if (kind != Kind.HISTORY) assertEquals("STORAGE_ERROR", result)
        assertEquals(original, raw())
        assertThrows(IllegalStateException::class.java) { merge(file) }
        assertEquals(original, raw())
        assertThrows(IllegalStateException::class.java) { merge(null) }
        assertEquals(original, raw())
        remove(file)
        assertEquals(original, raw())
        move(temporaryFolder.root, moved)
        assertEquals(original, raw())
        if (kind == Kind.HISTORY) {
            ReadingHistoryStore.moveFile(context, file, moved)
            assertEquals(original, raw())
        }
    }

    @Test fun missingPreferenceAndValidEmptyArrayAllowNormalWrites() {
        val file = target(temporaryFolder.root, "valid")
        for (original in listOf(null, "[]")) {
            prefs.edit().clear().commit()
            if (original != null) seed(original)
            record(file)
            assertEquals(listOf(file.absolutePath), paths())
            remove(file)
            assertTrue(paths().isEmpty())
            assertEquals(1, merge(file))
            assertEquals(listOf(file.absolutePath), paths())
        }
    }

    @Test fun explicitClearAllowsRecoveryFromCorruptData() {
        seed("broken")
        clear()
        assertFalse(prefs.contains(kind.key))
        val file = target(temporaryFolder.root, "valid")
        record(file)
        assertEquals(listOf(file.absolutePath), paths())
    }

    private fun itemsOrNull(accept: ((File) -> Boolean)? = null): List<File>? = when (kind) {
        Kind.COMICS -> FavoriteComicStore.itemsOrNull(context, accept)?.map { it.file }
        Kind.PATHS -> FavoritePathStore.itemsOrNull(context, accept)?.map { it.directory }
        Kind.HISTORY -> ReadingHistoryStore.itemsOrNull(context, accept)?.map { it.file }
    }

    private fun ordinaryAccept(): (File) -> Boolean = when (kind) {
        Kind.PATHS -> { dir -> PrivacyAccessGuard.isOrdinaryLocalDirectoryPath(context, dir) }
        else -> { file -> PrivacyAccessGuard.isOrdinaryBookPath(context, file) }
    }

    private fun removeOrdinary(targetFile: File, expectedTimestamp: Long, expectedVersion: ComicLabProgressFileVersion? = null): Boolean =
        when (kind) {
            Kind.COMICS -> {
                val canonical = PrivacyStore.resolveCanonicalPath(targetFile)?.let(::File) ?: targetFile
                FavoriteComicStore.removeOrdinaryItem(
                    context,
                    PrivacyAccessGuard.OrdinaryBookRemovalTarget.RegularFile(
                        targetFile,
                        canonical,
                        expectedVersion ?: checkNotNull(ComicLabProgressFileVersion.read(targetFile))
                    ),
                    expectedTimestamp
                )
            }
            Kind.HISTORY -> {
                val canonical = PrivacyStore.resolveCanonicalPath(targetFile)?.let(::File) ?: targetFile
                ReadingHistoryStore.removeOrdinaryItem(
                    context,
                    PrivacyAccessGuard.OrdinaryBookRemovalTarget.RegularFile(
                        targetFile,
                        canonical,
                        expectedVersion ?: checkNotNull(ComicLabProgressFileVersion.read(targetFile))
                    ),
                    expectedTimestamp
                )
            }
            Kind.PATHS -> {
                val canonical = PrivacyStore.resolveCanonicalPath(targetFile)?.let(::File) ?: targetFile
                FavoritePathStore.removeOrdinaryItem(
                    context,
                    PrivacyAccessGuard.OrdinaryDirectoryRemovalTarget(targetFile, canonical),
                    expectedTimestamp
                )
            }
        }

    private fun timestampForIndex(index: Int): Long = if (kind == Kind.HISTORY) 200L + index else 100L + index

    @Test fun itemsOrNullDistinguishesMissingEmptyAndCorruptWithoutRewriting() {
        assertEquals(emptyList<File>(), itemsOrNull(ordinaryAccept()))
        assertNull(raw())

        seed("[]")
        assertEquals(emptyList<File>(), itemsOrNull(ordinaryAccept()))
        assertEquals("[]", raw())

        val malformed = "[{\"path\":\"/broken"
        seed(malformed)
        assertNull(itemsOrNull(ordinaryAccept()))
        assertNull(itemsOrNull())
        assertTrue(paths().isEmpty())
        assertEquals(malformed, raw())
    }

    @Test fun ordinaryPredicateRunsBeforeFilesystemAttributeProbing() {
        val storageRoot = temporaryFolder.newFolder("probe-order")
        ShadowEnvironment.setExternalStorageDirectory(storageRoot.toPath())
        val deferred = when (kind) {
            Kind.PATHS -> File(storageRoot, "created-during-accept")
            else -> File(storageRoot, "created-during-accept.cbz")
        }
        assertFalse(deferred.exists())
        seed(json(deferred))

        // If Store checked isFile/isDirectory/ReaderFileDetector before calling accept,
        // deferred would be discarded while absent. Creating it inside accept proves accept runs first.
        val createdInsidePredicate = AtomicBoolean(false)
        val accepted = itemsOrNull { candidate ->
            if (candidate.absolutePath == deferred.absolutePath && createdInsidePredicate.compareAndSet(false, true)) {
                if (kind == Kind.PATHS) check(candidate.mkdirs()) else candidate.writeBytes(byteArrayOf(1, 2, 3))
                true
            } else {
                false
            }
        }
        assertEquals(listOf(deferred), accepted)

        val rejectedExisting = target(storageRoot, "rejected-existing")
        seed(json(rejectedExisting))
        assertEquals(emptyList<File>(), itemsOrNull { false })
    }

    @Test fun ordinaryDomainRejectsPrivateEvenWhenUnlockedAndRejectsExternalWhenRevoked() {
        val storageRoot = temporaryFolder.newFolder("domain-isolation")
        ShadowEnvironment.setExternalStorageDirectory(storageRoot.toPath())
        val ordinaryDir = File(storageRoot, "ordinary").apply { check(mkdirs()) }
        val privateDir = File(storageRoot, "private").apply { check(mkdirs()) }
        val ordinaryItem = if (kind == Kind.PATHS) ordinaryDir else target(ordinaryDir, "public")
        val privateItem = if (kind == Kind.PATHS) privateDir else target(privateDir, "secret")
        assertTrue(PrivacyStore.addPrivacyDirectory(context, privateDir))
        val original = json(ordinaryItem, privateItem)
        seed(original)

        // Unlock privacy space; ordinary domain must still hide and refuse removing private items.
        assertTrue(PrivacySessionManager.enterPrivacySpace(ordinaryDir.absolutePath, PrivacySessionManager.sessionEpoch))
        assertTrue(PrivacySessionManager.isUnlocked)
        assertEquals(listOf(ordinaryItem), itemsOrNull(ordinaryAccept()))
        val privateCanonical = File(checkNotNull(PrivacyStore.resolveCanonicalPath(privateItem)))
        val privateRejected = when (kind) {
            Kind.PATHS -> FavoritePathStore.removeOrdinaryItem(
                context,
                PrivacyAccessGuard.OrdinaryDirectoryRemovalTarget(privateItem, privateCanonical),
                timestampForIndex(1)
            )
            Kind.COMICS -> FavoriteComicStore.removeOrdinaryItem(
                context,
                PrivacyAccessGuard.OrdinaryBookRemovalTarget.RegularFile(
                    privateItem,
                    privateCanonical,
                    checkNotNull(ComicLabProgressFileVersion.read(privateItem))
                ),
                timestampForIndex(1)
            )
            Kind.HISTORY -> ReadingHistoryStore.removeOrdinaryItem(
                context,
                PrivacyAccessGuard.OrdinaryBookRemovalTarget.RegularFile(
                    privateItem,
                    privateCanonical,
                    checkNotNull(ComicLabProgressFileVersion.read(privateItem))
                ),
                timestampForIndex(1)
            )
        }
        assertFalse(privateRejected)
        assertEquals(original, raw())

        // Revoke MANAGE_EXTERNAL_STORAGE: external items must be rejected without probing and removal must fail.
        ShadowManageExternalStorage.allowed = false
        assertEquals(emptyList<File>(), itemsOrNull(ordinaryAccept()))
        assertFalse(removeOrdinary(ordinaryItem, timestampForIndex(0)))
        assertEquals(original, raw())
    }

    @Test fun ordinaryReadAndRemovalRespectExactLimitAndRejectOverLimitTailPrivacy() {
        val storageRoot = temporaryFolder.newFolder("limit-safety")
        ShadowEnvironment.setExternalStorageDirectory(storageRoot.toPath())
        val ordinaryDir = File(storageRoot, "ordinary").apply { check(mkdirs()) }
        val privateDir = File(storageRoot, "private").apply { check(mkdirs()) }
        assertTrue(PrivacyStore.addPrivacyDirectory(context, privateDir))

        // Exactly at limit: read and targeted removal both succeed.
        val atLimit = (0 until kind.limit).map { index ->
            if (kind == Kind.PATHS) File(ordinaryDir, "dir-$index").apply { check(mkdirs()) }
            else target(ordinaryDir, "book-$index")
        }
        seed(json(*atLimit.toTypedArray()))
        val loadedAtLimit = itemsOrNull(ordinaryAccept())
        assertNotNull(loadedAtLimit)
        assertEquals(kind.limit, loadedAtLimit!!.size)
        assertTrue(removeOrdinary(atLimit.first(), timestampForIndex(0)))
        assertEquals(kind.limit - 1, JSONArray(raw()).length())

        // Limit + 2 with private tail: ordinary itemsOrNull returns null and removeOrdinaryItem refuses without changing JSON.
        val overLimit = (0 until kind.limit + 1).map { index ->
            if (kind == Kind.PATHS) File(ordinaryDir, "over-$index").apply { check(mkdirs()) }
            else target(ordinaryDir, "over-book-$index")
        } + (if (kind == Kind.PATHS) privateDir else target(privateDir, "tail-secret"))
        val overJson = json(*overLimit.toTypedArray())
        seed(overJson)
        assertNull(itemsOrNull(ordinaryAccept()))
        assertFalse(removeOrdinary(overLimit.first(), timestampForIndex(0)))
        assertEquals(overJson, raw())

        // Valid at display time (at limit), then over limit before removal commit: removal refuses and preserves JSON.
        val beforeCommit = atLimit.toList()
        val displaySnapshotVersion = if (kind == Kind.PATHS) null else ComicLabProgressFileVersion.read(beforeCommit.first())
        val overAfterDisplay = json(*(beforeCommit + listOf(target(privateDir, "injected-tail"))).toTypedArray())
        seed(overAfterDisplay)
        assertFalse(removeOrdinary(beforeCommit.first(), timestampForIndex(0), displaySnapshotVersion))
        assertEquals(overAfterDisplay, raw())
    }

    @Test fun ordinaryRemovalRejectsIdentityDriftAndInvalidPathsAndSucceedsWhenUnchanged() {
        val storageRoot = temporaryFolder.newFolder("identity-removal")
        ShadowEnvironment.setExternalStorageDirectory(storageRoot.toPath())
        val ordinaryDir = File(storageRoot, "ordinary").apply { check(mkdirs()) }
        val first = target(ordinaryDir, "first")
        val second = target(ordinaryDir, "second")
        val original = json(first, second)
        seed(original)

        if (kind == Kind.PATHS) {
            val capturedCanonical = File(checkNotNull(PrivacyStore.resolveCanonicalPath(first)))
            // Wrong addedAt rejected
            assertFalse(FavoritePathStore.removeOrdinaryItem(
                context,
                PrivacyAccessGuard.OrdinaryDirectoryRemovalTarget(first, capturedCanonical),
                timestampForIndex(99)
            ))
            assertEquals(original, raw())

            // Directory replaced with a file or disappeared -> rejected
            assertTrue(first.deleteRecursively())
            assertTrue(first.writeText("not-a-dir").let { first.isFile })
            assertFalse(FavoritePathStore.removeOrdinaryItem(
                context,
                PrivacyAccessGuard.OrdinaryDirectoryRemovalTarget(first, capturedCanonical),
                timestampForIndex(0)
            ))
            assertEquals(original, raw())

            // Directory symlink/target drift rejected (or simulated canonical target mismatch)
            assertTrue(first.delete())
            assertTrue(first.mkdirs())
            val otherTarget = File(ordinaryDir, "other-target").apply { check(mkdirs()) }
            val otherCanonical = File(checkNotNull(PrivacyStore.resolveCanonicalPath(otherTarget)))
            assertFalse(FavoritePathStore.removeOrdinaryItem(
                context,
                PrivacyAccessGuard.OrdinaryDirectoryRemovalTarget(first, otherCanonical),
                timestampForIndex(0)
            ))
            assertEquals(original, raw())

            // Try real symbolic link retarget if OS allows creating symlinks without admin
            val symlinkDir = File(ordinaryDir, "symlink-dir")
            val targetA = File(ordinaryDir, "target-a").apply { check(mkdirs()) }
            val targetB = File(ordinaryDir, "target-b").apply { check(mkdirs()) }
            val symlinkCreated = runCatching {
                Files.createSymbolicLink(symlinkDir.toPath(), targetA.toPath())
            }.isSuccess
            if (symlinkCreated) {
                val symlinkJson = json(symlinkDir, second)
                seed(symlinkJson)
                val canonicalA = File(checkNotNull(PrivacyStore.resolveCanonicalPath(symlinkDir)))
                assertTrue(Files.deleteIfExists(symlinkDir.toPath()))
                Files.createSymbolicLink(symlinkDir.toPath(), targetB.toPath())
                assertFalse(FavoritePathStore.removeOrdinaryItem(
                    context,
                    PrivacyAccessGuard.OrdinaryDirectoryRemovalTarget(symlinkDir, canonicalA),
                    timestampForIndex(0)
                ))
                assertEquals(symlinkJson, raw())
                seed(original)
            }

            // Unchanged directory succeeds and disappears upon re-read
            assertTrue(removeOrdinary(first, timestampForIndex(0)))
            assertEquals(listOf(second.absolutePath), JSONArray(raw()).let { arr ->
                (0 until arr.length()).map { arr.getJSONObject(it).getString("path") }
            })
        } else {
            val capturedVersion = checkNotNull(ComicLabProgressFileVersion.read(first))
            // Wrong timestamp rejected
            assertFalse(removeOrdinary(first, timestampForIndex(99), capturedVersion))
            assertEquals(original, raw())

            // File modified (version changed) -> rejected
            first.writeBytes(byteArrayOf(9, 8, 7, 6))
            assertFalse(removeOrdinary(first, timestampForIndex(0), capturedVersion))
            assertEquals(original, raw())

            // Missing regular file (version unreadable) -> rejected
            assertTrue(first.delete())
            assertFalse(removeOrdinary(first, timestampForIndex(0), capturedVersion))
            assertEquals(original, raw())

            // Restore and verify unchanged regular book succeeds
            first.writeBytes(byteArrayOf(1, 2, 3))
            assertTrue(removeOrdinary(first, timestampForIndex(0)))
            val remaining = JSONArray(raw())
            assertEquals(1, remaining.length())
            assertEquals(second.absolutePath, remaining.getJSONObject(0).getString("path"))
        }

        // Reject virtual root, relative path, and dot segments in ordinary guards
        assertFalse(PrivacyAccessGuard.isOrdinaryBookPath(context, File(PrivacyAccessGuard.PRIVACY_VIRTUAL_ROOT_PATH)))
        assertFalse(PrivacyAccessGuard.isOrdinaryBookPath(context, File("relative/book.cbz")))
        assertFalse(PrivacyAccessGuard.isOrdinaryBookPath(context, File(ordinaryDir, "../ordinary/second.cbz")))
        assertFalse(PrivacyAccessGuard.isOrdinaryLocalDirectoryPath(context, File(PrivacyAccessGuard.PRIVACY_VIRTUAL_ROOT_PATH)))
        assertFalse(PrivacyAccessGuard.isOrdinaryLocalDirectoryPath(context, File("relative/dir")))
        assertFalse(PrivacyAccessGuard.isOrdinaryLocalDirectoryPath(context, File(ordinaryDir, "./sub")))

        // Outbound symlink placed inside a privacy directory targeting an ordinary public file/dir must be rejected.
        val hiddenDir = File(storageRoot, "hidden-vault").apply { check(mkdirs()) }
        val publicFile = File(ordinaryDir, "public-target.cbz").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val publicDir = File(ordinaryDir, "public-folder").apply { check(mkdirs()) }
        assertTrue(PrivacyStore.addPrivacyDirectory(context, hiddenDir))
        val outBookLink = File(hiddenDir, "outbound.cbz")
        val outDirLink = File(hiddenDir, "outbound-dir")
        val bookLinkCreated = runCatching { Files.createSymbolicLink(outBookLink.toPath(), publicFile.toPath()) }.isSuccess
        val dirLinkCreated = runCatching { Files.createSymbolicLink(outDirLink.toPath(), publicDir.toPath()) }.isSuccess
        assertTrue(PrivacySessionManager.enterPrivacySpace(ordinaryDir.absolutePath, PrivacySessionManager.sessionEpoch))
        if (bookLinkCreated) {
            assertFalse(PrivacyAccessGuard.isOrdinaryBookPath(context, outBookLink))
            assertNull(PrivacyAccessGuard.resolveOrdinaryBook(context, outBookLink))
        }
        if (dirLinkCreated) {
            assertFalse(PrivacyAccessGuard.isOrdinaryLocalDirectoryPath(context, outDirLink))
            assertNull(PrivacyAccessGuard.resolveOrdinaryLocalDirectory(context, outDirLink))
        }
    }

    @Test fun batchOrdinaryRemovalDeletesOnlyValidOrdinaryItemsAndPreservesPrivateOrInvalidOnes() {
        val storageRoot = temporaryFolder.newFolder("batch_ordinary_storage")
        ShadowEnvironment.setExternalStorageDirectory(storageRoot.toPath())
        val ordinaryDir = File(storageRoot, "ordinary").apply { check(mkdirs()) }
        val privateDir = File(storageRoot, "private").apply { check(mkdirs()) }
        assertTrue(PrivacyStore.addPrivacyDirectory(context, privateDir))

        val first = target(ordinaryDir, "batch-1")
        val second = target(ordinaryDir, "batch-2")
        val third = target(ordinaryDir, "batch-3")
        val privateItem = target(privateDir, "secret")
        seed(json(first, second, third, privateItem))

        when (kind) {
            Kind.COMICS -> {
                assertEquals(
                    setOf(first.absolutePath, second.absolutePath, third.absolutePath, privateItem.absolutePath),
                    FavoriteComicStore.storedFilePaths(context)
                )
                assertTrue(FavoriteComicStore.isFavorite(context, first))
            }
            Kind.PATHS -> {
                assertEquals(
                    setOf(first.absolutePath, second.absolutePath, third.absolutePath, privateItem.absolutePath),
                    FavoritePathStore.storedDirectoryPaths(context)
                )
                assertTrue(FavoritePathStore.isFavorite(context, first))
            }
            Kind.HISTORY -> Unit
        }

        // Batch remove first (valid), second (valid), third (wrong timestamp), privateItem (private).
        val removed = when (kind) {
            Kind.PATHS -> {
                val reqs = listOf(
                    PrivacyAccessGuard.OrdinaryDirectoryRemovalTarget(first, first.canonicalFile) to 100L,
                    PrivacyAccessGuard.OrdinaryDirectoryRemovalTarget(second, second.canonicalFile) to 101L,
                    PrivacyAccessGuard.OrdinaryDirectoryRemovalTarget(third, third.canonicalFile) to 999L,
                    PrivacyAccessGuard.OrdinaryDirectoryRemovalTarget(privateItem, privateItem.canonicalFile) to 103L
                )
                FavoritePathStore.removeOrdinaryItems(context, reqs)
            }
            Kind.COMICS -> {
                val reqs = listOf(
                    PrivacyAccessGuard.OrdinaryBookRemovalTarget.RegularFile(
                        first, first.canonicalFile, checkNotNull(ComicLabProgressFileVersion.read(first))
                    ) to 100L,
                    PrivacyAccessGuard.OrdinaryBookRemovalTarget.RegularFile(
                        second, second.canonicalFile, checkNotNull(ComicLabProgressFileVersion.read(second))
                    ) to 101L,
                    PrivacyAccessGuard.OrdinaryBookRemovalTarget.RegularFile(
                        third, third.canonicalFile, checkNotNull(ComicLabProgressFileVersion.read(third))
                    ) to 999L,
                    PrivacyAccessGuard.OrdinaryBookRemovalTarget.RegularFile(
                        privateItem, privateItem.canonicalFile, checkNotNull(ComicLabProgressFileVersion.read(privateItem))
                    ) to 103L
                )
                FavoriteComicStore.removeOrdinaryItems(context, reqs)
            }
            Kind.HISTORY -> {
                val reqs = listOf(
                    PrivacyAccessGuard.OrdinaryBookRemovalTarget.RegularFile(
                        first, first.canonicalFile, checkNotNull(ComicLabProgressFileVersion.read(first))
                    ) to 200L,
                    PrivacyAccessGuard.OrdinaryBookRemovalTarget.RegularFile(
                        second, second.canonicalFile, checkNotNull(ComicLabProgressFileVersion.read(second))
                    ) to 201L,
                    PrivacyAccessGuard.OrdinaryBookRemovalTarget.RegularFile(
                        third, third.canonicalFile, checkNotNull(ComicLabProgressFileVersion.read(third))
                    ) to 999L,
                    PrivacyAccessGuard.OrdinaryBookRemovalTarget.RegularFile(
                        privateItem, privateItem.canonicalFile, checkNotNull(ComicLabProgressFileVersion.read(privateItem))
                    ) to 203L
                )
                ReadingHistoryStore.removeOrdinaryItems(context, reqs)
            }
        }

        val expectedFirstTs = if (kind == Kind.HISTORY) 200L else 100L
        val expectedSecondTs = if (kind == Kind.HISTORY) 201L else 101L
        assertEquals(setOf(first.absolutePath to expectedFirstTs, second.absolutePath to expectedSecondTs), removed)
        val remaining = JSONArray(raw())
        assertEquals(
            listOf(third.absolutePath, privateItem.absolutePath),
            (0 until remaining.length()).map { remaining.getJSONObject(it).getString("path") }
        )
    }

    @Test
    fun removeOrdinaryItemsDetailedDistinguishesStorageReadAndVerificationFailures() {
        val root = temporaryFolder.newFolder("detailed_clear_${kind.name}")
        ShadowEnvironment.setExternalStorageDirectory(root.toPath())
        val book = File(root, "comic.cbz").apply { writeBytes(byteArrayOf(0x50, 0x4b, 0x03, 0x04)) }
        val folder = File(root, "shelf").apply { check(mkdir()) }
        val bookTarget = PrivacyAccessGuard.OrdinaryBookRemovalTarget.RegularFile(
            book, book.canonicalFile, checkNotNull(ComicLabProgressFileVersion.read(book))
        )
        val dirTarget = PrivacyAccessGuard.OrdinaryDirectoryRemovalTarget(folder, folder.canonicalFile)

        fun removeDetailed(targetContext: Context, ts: Long?): OrdinaryBatchRemovalResult = when (kind) {
            Kind.COMICS -> FavoriteComicStore.removeOrdinaryItemsDetailed(
                targetContext, if (ts == null) emptyList() else listOf(bookTarget to ts)
            )
            Kind.PATHS -> FavoritePathStore.removeOrdinaryItemsDetailed(
                targetContext, if (ts == null) emptyList() else listOf(dirTarget to ts)
            )
            Kind.HISTORY -> ReadingHistoryStore.removeOrdinaryItemsDetailed(
                targetContext, if (ts == null) emptyList() else listOf(bookTarget to ts)
            )
        }

        // 1. Corrupted store -> StorageReadFailed even when requests is empty.
        prefs.edit().putString(kind.key, "not-json").commit()
        assertEquals(OrdinaryBatchRemovalResult.StorageReadFailed, removeDetailed(context, null))

        // 2. Post-write read fails -> VerificationFailed (must not report StorageReadFailed or Completed).
        prefs.edit().clear().commit()
        val storedTs = when (kind) {
            Kind.COMICS -> {
                assertEquals(FavoriteComicStore.RecordResult.ADDED, FavoriteComicStore.record(context, book))
                FavoriteComicStore.items(context).single().addedAt
            }
            Kind.PATHS -> {
                assertEquals(FavoritePathStore.RecordResult.ADDED, FavoritePathStore.record(context, folder))
                FavoritePathStore.items(context).single().addedAt
            }
            Kind.HISTORY -> {
                ReadingHistoryStore.record(context, book)
                ReadingHistoryStore.items(context).single().lastReadAt
            }
        }
        val initialRaw = checkNotNull(prefs.getString(kind.key, null))
        var reads = 0
        val failingAfterWritePrefs = object : android.content.SharedPreferences by prefs {
            override fun getString(key: String?, defValue: String?): String? {
                if (key == kind.key) {
                    reads++
                    return if (reads == 1) initialRaw else "{corrupted-after-write"
                }
                return prefs.getString(key, defValue)
            }
        }
        val wrappedContext = object : android.content.ContextWrapper(context) {
            override fun getSharedPreferences(name: String?, mode: Int): android.content.SharedPreferences =
                if (name == kind.preferences) failingAfterWritePrefs
                else super.getSharedPreferences(name, mode)
        }
        assertEquals(OrdinaryBatchRemovalResult.VerificationFailed, removeDetailed(wrappedContext, storedTs))

        // 3. Stale target on readable store -> Completed(emptySet()).
        prefs.edit().clear().commit()
        when (kind) {
            Kind.COMICS -> FavoriteComicStore.record(context, book)
            Kind.PATHS -> FavoritePathStore.record(context, folder)
            Kind.HISTORY -> ReadingHistoryStore.record(context, book)
        }
        assertEquals(OrdinaryBatchRemovalResult.Completed(emptySet()), removeDetailed(context, -1L))
    }
}
