package com.example.comiclab.core.settings

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.net.Uri
import com.example.comiclab.core.store.ReaderProgressStore

import androidx.appcompat.app.AppCompatDelegate
import com.example.comiclab.AppSettings
import com.example.comiclab.MangaReaderActivity
import com.example.comiclab.SettingsActivity
import com.example.comiclab.core.settings.ComicLabAppSettings
import com.example.comiclab.core.settings.ComicLabConfiguration
import com.example.comiclab.core.settings.ComicLabEbookProgress
import com.example.comiclab.core.settings.ComicLabFavoriteComic
import com.example.comiclab.core.settings.ComicLabFavoritePath
import com.example.comiclab.core.settings.ComicLabHistoryEntry
import com.example.comiclab.core.settings.ComicLabMangaProgress
import com.example.comiclab.core.store.FavoriteComicStore
import com.example.comiclab.core.store.FavoritePathStore
import com.example.comiclab.core.store.EbookProgressStore
import com.example.comiclab.core.store.PrivacyStore
import com.example.comiclab.core.store.ReadingHistoryStore
import com.example.comiclab.core.settings.ComicLabConfigurationStore
import com.example.comiclab.ebook.EbookProgress
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter.from

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ComicLabConfigurationStoreRobolectricTest {

    private val context = RuntimeEnvironment.getApplication()

    private fun ComicLabMangaProgress.withFileVersion() =
        copy(fileVersion = checkNotNull(ComicLabProgressFileVersion.read(File(path))))

    private fun ComicLabEbookProgress.withFileVersion() =
        copy(fileVersion = checkNotNull(ComicLabProgressFileVersion.read(File(path))))
    private val preferenceNames = listOf(
        "app_settings",
        "favorite_comic_prefs",
        "favorite_path_prefs",
        "reading_history_prefs",
        "ebook_progress_prefs",
        "reader_prefs",
        "privacy_prefs"
    )

    @Before
    fun clearPreferences() {
        preferenceNames.forEach { context.getSharedPreferences(it, 0).edit().clear().commit() }
        AppCompatDelegate.setApplicationLocales(androidx.core.os.LocaleListCompat.getEmptyLocaleList())
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
    }

    @After
    fun resetGlobalState() {
        preferenceNames.forEach { context.getSharedPreferences(it, 0).edit().clear().commit() }
        AppCompatDelegate.setApplicationLocales(androidx.core.os.LocaleListCompat.getEmptyLocaleList())
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
    }

    @Test
    fun exportCapturesPersistedCollectionsBookcaseSettingsAndReaderProgress() {
        val root = tempDirectory("comiclab-config-export")
        try {
            val cbz = File(root, "comic.cbz").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val epub = File(root, "novel.epub").apply { writeText("epub") }
            val shelf = File(root, "shelf").apply { mkdirs() }
            FavoriteComicStore.record(context, cbz)
            FavoritePathStore.record(context, shelf)
            ReadingHistoryStore.record(context, cbz)
            ReadingHistoryStore.record(context, epub)
            MangaReaderActivity.restoreReadingProgress(
                context,
                cbz,
                ComicLabMangaProgress(cbz.absolutePath, 7, 12)
            )
            com.example.comiclab.core.store.EbookProgressStore.save(
                context,
                epub,
                com.example.comiclab.ebook.EbookProgress(3, 0.4f)
            )
            AppSettings.setBookcaseDirectory(context, shelf, true)
            AppSettings.setReadingDirection(context, AppSettings.READING_DIRECTION_LEFT_TO_RIGHT)
            AppSettings.setCustomReaderBrightnessEnabled(context, true)

            val exported = ComicLabConfigurationStore.export(context)

            assertEquals(1, exported.favoriteComics.size)
            assertEquals(cbz.absolutePath, exported.favoriteComics.single().path)
            assertEquals(1, exported.favoritePaths.size)
            assertEquals(shelf.absolutePath, exported.favoritePaths.single().path)
            assertEquals(2, exported.readingHistory.size)
            assertTrue(exported.readingHistory.any { it.path == epub.absolutePath })
            assertEquals(listOf(shelf.absolutePath), exported.bookcasePaths)
            assertEquals(listOf(ComicLabMangaProgress(cbz.absolutePath, 7, 12).withFileVersion()), exported.mangaReadingProgress)
            assertEquals(listOf(ComicLabEbookProgress(epub.absolutePath, 3, 0.4f).withFileVersion()), exported.ebookReadingProgress)
            assertEquals(AppSettings.READING_DIRECTION_LEFT_TO_RIGHT, exported.appSettings.readingDirection)
            assertTrue(exported.appSettings.customReaderBrightnessEnabled == true)
            assertTrue(exported.exportedAt > 0L)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun exportUsesCurrentPrivacyMarksForAllSixCollectionsAndKeepsLocalData() {
        val root = tempDirectory("comiclab-config-privacy")
        try {
            val privateDirectory = File(root, "private-fixture").apply { mkdir() }
            val ordinaryDirectory = File(root, "private-fixture-sibling").apply { mkdir() }
            val privateShelf = File(privateDirectory, "nested").apply { mkdir() }
            val ordinaryShelf = File(ordinaryDirectory, "nested").apply { mkdir() }
            val shelves = listOf(privateShelf, ordinaryShelf)
            val comics = shelves.map { File(it, "comic.cbz").apply { writeText("comic") } }
            val ebooks = shelves.map { File(it, "novel.epub").apply { writeText("ebook") } }

            (comics + ebooks).forEach {
                FavoriteComicStore.record(context, it)
                ReadingHistoryStore.record(context, it)
            }
            listOf(privateDirectory, ordinaryDirectory).forEach { FavoritePathStore.record(context, it) }
            AppSettings.setBookcaseDirectories(context, shelves, enabled = true)
            comics.forEach { assertTrue(ReaderProgressStore.prepareSave(context, it, 3, -10).commit()) }
            ebooks.forEach { EbookProgressStore.save(context, it, EbookProgress(2, 0.5f)) }
            AppSettings.setCustomReaderBrightnessEnabled(context, true)

            val beforeMarking = ComicLabConfigurationStore.export(context)
            assertEquals(4, beforeMarking.favoriteComics.size)
            assertEquals(2, beforeMarking.favoritePaths.size)
            assertEquals(4, beforeMarking.readingHistory.size)
            assertEquals(2, beforeMarking.bookcasePaths.size)
            assertEquals(2, beforeMarking.mangaReadingProgress.size)
            assertEquals(2, beforeMarking.ebookReadingProgress.size)
            assertTrue(PrivacyStore.initializeCredentials(context, "123456", listOf(0, 1, 2, 5), privateDirectory))
            val savedPreferences = preferenceNames.associateWith { context.getSharedPreferences(it, 0).all }

            val json = ComicLabConfigurationJson.encode(ComicLabConfigurationStore.export(context))
            val decoded = ComicLabConfigurationJson.decode(json)
            val exported = decoded.configuration

            val ordinaryComic = comics[1].absolutePath
            val ordinaryEbook = ebooks[1].absolutePath
            assertEquals(setOf(ordinaryComic, ordinaryEbook), exported.favoriteComics.map { it.path }.toSet())
            assertEquals(listOf(ordinaryDirectory.absolutePath), exported.favoritePaths.map { it.path })
            assertEquals(setOf(ordinaryComic, ordinaryEbook), exported.readingHistory.map { it.path }.toSet())
            assertEquals(listOf(ordinaryShelf.absolutePath), exported.bookcasePaths)
            assertEquals(listOf(ComicLabMangaProgress(ordinaryComic, 3, -10).withFileVersion()), exported.mangaReadingProgress)
            assertEquals(listOf(ComicLabEbookProgress(ordinaryEbook, 2, 0.5f).withFileVersion()), exported.ebookReadingProgress)
            assertEquals(beforeMarking.appSettings, exported.appSettings)
            assertEquals(0, decoded.skippedEntries)
            assertFalse(json.contains(org.json.JSONObject.quote(privateDirectory.absolutePath)))
            val privatePrefix = org.json.JSONObject.quote(privateDirectory.absolutePath + File.separator).dropLast(1)
            assertFalse(json.contains(privatePrefix))
            savedPreferences.getValue("privacy_prefs").values.filterIsInstance<String>().forEach {
                assertFalse(json.contains(org.json.JSONObject.quote(it)))
            }
            preferenceNames.forEach { assertEquals(savedPreferences[it], context.getSharedPreferences(it, 0).all) }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun settingsExportUsesNewPrivacyMarkAddedWhileOpeningDestination() {
        val root = tempDirectory("comiclab-config-export-race")
        try {
            val newPrivateDirectory = File(root, "newly-hidden-shelf").apply { check(mkdir()) }
            val privateComic = File(newPrivateDirectory, "hidden.cbz").apply { writeText("fixture") }
            val ordinaryComic = File(root, "ordinary.cbz").apply { writeText("fixture") }
            listOf(privateComic, ordinaryComic).forEach {
                FavoriteComicStore.record(context, it)
                ReadingHistoryStore.record(context, it)
            }
            assertEquals(2, ComicLabConfigurationStore.export(context).favoriteComics.size)

            val uri = Uri.parse("content://configuration.fixture/export.json")
            val openingDestination = CountDownLatch(1)
            val finishOpening = CountDownLatch(1)
            val output = ByteArrayOutputStream()
            shadowOf(context.contentResolver).registerOutputStreamSupplier(uri) {
                openingDestination.countDown()
                check(finishOpening.await(10, TimeUnit.SECONDS))
                output
            }

            Robolectric.buildActivity(SettingsActivity::class.java).setup().use { controller ->
                val activity = controller.get()
                ReflectionHelpers.callInstanceMethod<Unit>(activity, "exportConfiguration", from(Uri::class.java, uri))
                try {
                    assertTrue(openingDestination.await(10, TimeUnit.SECONDS))
                    assertTrue(PrivacyStore.addPrivacyDirectory(context, newPrivateDirectory))
                    assertEquals(0, output.size())
                } finally {
                    finishOpening.countDown()
                }
                val executor = ReflectionHelpers.getField<ExecutorService>(activity, "configurationExecutor")
                executor.submit {}.get(10, TimeUnit.SECONDS)
            }

            val json = output.toString(Charsets.UTF_8.name())
            val exported = ComicLabConfigurationJson.decode(json).configuration
            assertEquals(listOf(ordinaryComic.path), exported.favoriteComics.map { it.path })
            assertEquals(listOf(ordinaryComic.path), exported.readingHistory.map { it.path })
            assertFalse(json.contains(newPrivateDirectory.name))
            assertEquals(2, FavoriteComicStore.items(context).size)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun newPrivacyMarkWaitsUntilConfigurationDestinationCloses() = checkMarkWaitsForExport { directory ->
        PrivacyStore.addPrivacyDirectory(context, directory)
    }

    @Test
    fun initialPrivacyMarkWaitsUntilConfigurationDestinationCloses() = checkMarkWaitsForExport { directory ->
        PrivacyStore.initializeCredentials(context, "123456", listOf(0, 1, 2, 5), directory)
    }

    private fun checkMarkWaitsForExport(mark: (File) -> Boolean) {
        val root = tempDirectory("comiclab-config-publish-race")
        val executor = Executors.newFixedThreadPool(3)
        val startWriting = CountDownLatch(1)
        val allowWrite = CountDownLatch(1)
        val startClosing = CountDownLatch(1)
        val allowClose = CountDownLatch(1)
        val markRequested = CountDownLatch(1)
        val received = ByteArrayOutputStream()
        try {
            val directory = File(root, "newly-hidden-shelf").apply { check(mkdir()) }
            val comic = File(directory, "comic.cbz").apply { writeText("fixture") }
            FavoriteComicStore.record(context, comic)
            val destination = object : OutputStream() {
                override fun write(value: Int) = received.write(value)

                override fun write(bytes: ByteArray) {
                    startWriting.countDown()
                    check(allowWrite.await(10, TimeUnit.SECONDS))
                    received.write(bytes)
                }

                override fun close() {
                    startClosing.countDown()
                    check(allowClose.await(10, TimeUnit.SECONDS))
                }
            }
            val export = executor.submit { ComicLabConfigurationStore.writeExport(context) { destination } }
            assertTrue(startWriting.await(10, TimeUnit.SECONDS))

            val addMark = executor.submit<Boolean> {
                markRequested.countDown()
                mark(directory)
            }
            assertTrue(markRequested.await(10, TimeUnit.SECONDS))
            assertThrows(TimeoutException::class.java) { addMark.get(500, TimeUnit.MILLISECONDS) }
            assertEquals(0, received.size())
            allowWrite.countDown()
            assertTrue(startClosing.await(10, TimeUnit.SECONDS))
            assertFalse(addMark.isDone)

            val marksDuringWrite = executor.submit<Set<String>> {
                assertEquals(0L, PrivacyStore.remainingCooldownMs(context))
                PrivacyStore.privacyDirectories(context)
            }.get(10, TimeUnit.SECONDS)
            assertTrue(marksDuringWrite.isEmpty())
            allowClose.countDown()
            export.get(10, TimeUnit.SECONDS)
            assertTrue(addMark.get(10, TimeUnit.SECONDS))
            assertEquals(setOf(directory.canonicalPath), PrivacyStore.privacyDirectories(context))

            val firstExport = ComicLabConfigurationJson.decode(received.toString(Charsets.UTF_8.name())).configuration
            assertEquals(listOf(comic.path), firstExport.favoriteComics.map { it.path })
            val nextExport = ByteArrayOutputStream()
            ComicLabConfigurationStore.writeExport(context) { nextExport }
            assertFalse(nextExport.toString(Charsets.UTF_8.name()).contains(directory.name))
        } finally {
            allowWrite.countDown()
            allowClose.countDown()
            executor.shutdown()
            check(executor.awaitTermination(10, TimeUnit.SECONDS))
            root.deleteRecursively()
        }
    }

    @Test
    fun exportWriteFailureReleasesWaitingPrivacyMark() {
        val root = tempDirectory("comiclab-config-write-failure")
        val executor = Executors.newFixedThreadPool(2)
        val startWriting = CountDownLatch(1)
        val failWrite = CountDownLatch(1)
        try {
            val destination = object : OutputStream() {
                override fun write(value: Int) {
                    startWriting.countDown()
                    check(failWrite.await(10, TimeUnit.SECONDS))
                    throw IOException("Write failed")
                }
            }
            val export = executor.submit {
                assertThrows(IOException::class.java) {
                    ComicLabConfigurationStore.writeExport(context) { destination }
                }
            }
            assertTrue(startWriting.await(10, TimeUnit.SECONDS))
            val mark = executor.submit<Boolean> { PrivacyStore.addPrivacyDirectory(context, root) }
            assertThrows(TimeoutException::class.java) { mark.get(500, TimeUnit.MILLISECONDS) }

            failWrite.countDown()
            export.get(10, TimeUnit.SECONDS)
            assertTrue(mark.get(10, TimeUnit.SECONDS))
            assertEquals(setOf(root.canonicalPath), PrivacyStore.privacyDirectories(context))
        } finally {
            failWrite.countDown()
            executor.shutdown()
            check(executor.awaitTermination(10, TimeUnit.SECONDS))
            root.deleteRecursively()
        }
    }

    @Test
    fun exportRejectsBookcaseAliasesToPrivateDirectoriesAndUnresolvablePaths() {
        val root = tempDirectory("comiclab-config-privacy-alias")
        try {
            val ordinary = File(root, "ordinary").apply { mkdir() }
            val privateDirectory = File(root, "private").apply { mkdir() }
            val privateAlias = File(ordinary, "../private").absolutePath
            val candidates = setOf(ordinary.absolutePath, privateAlias, "relative-path", File(root, "bad\u0000path").path)
            assertTrue(context.getSharedPreferences("app_settings", 0).edit()
                .putStringSet("bookcase_directories", candidates).commit())
            assertTrue(PrivacyStore.addPrivacyDirectory(context, privateDirectory))

            assertEquals(listOf(ordinary.absolutePath), ComicLabConfigurationStore.export(context).bookcasePaths)
            assertEquals(candidates, AppSettings.bookcaseDirectoryPaths(context))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun importedAliasesThatPassThroughPrivateDirectoriesExportOnlyTheOrdinaryTarget() {
        val root = tempDirectory("comiclab-config-outward-alias")
        try {
            val privateDirectory = File(root, "private-fixture").apply { mkdir() }
            val ordinaryDirectory = File(root, "ordinary-fixture").apply { mkdir() }
            val ordinaryAlias = File(privateDirectory, "../ordinary-fixture")
            val comic = File(ordinaryDirectory, "comic.cbz").apply { writeText("comic") }
            val ebook = File(ordinaryDirectory, "novel.epub").apply { writeText("ebook") }
            val comicAlias = File(ordinaryAlias, comic.name).absolutePath
            val ebookAlias = File(ordinaryAlias, ebook.name).absolutePath
            val backup = ComicLabConfiguration(
                favoriteComics = listOf(ComicLabFavoriteComic(comicAlias, 1, comic.length(), comic.lastModified())),
                favoritePaths = listOf(ComicLabFavoritePath(ordinaryAlias.absolutePath, 1)),
                readingHistory = listOf(ComicLabHistoryEntry(comicAlias, 1, comic.length(), comic.lastModified())),
                bookcasePaths = listOf(ordinaryAlias.absolutePath),
                mangaReadingProgress = listOf(ComicLabMangaProgress(comicAlias, 3, -10).withFileVersion()),
                ebookReadingProgress = listOf(ComicLabEbookProgress(ebookAlias, 2, 0.5f).withFileVersion())
            )
            val imported = ComicLabConfigurationJson.decode(ComicLabConfigurationJson.encode(backup))
            assertEquals(6, ComicLabConfigurationStore.importAndMerge(
                context, imported.configuration, applyAppSettings = false
            ).restoredEntries)
            assertEquals(listOf(ordinaryAlias.absolutePath), ComicLabConfigurationStore.export(context).bookcasePaths)
            assertTrue(PrivacyStore.addPrivacyDirectory(context, privateDirectory))
            val savedPreferences = preferenceNames.associateWith { context.getSharedPreferences(it, 0).all }

            val json = ComicLabConfigurationJson.encode(ComicLabConfigurationStore.export(context))
            val exported = ComicLabConfigurationJson.decode(json).configuration
            assertEquals(comic.canonicalPath, exported.favoriteComics.single().path)
            assertEquals(ordinaryDirectory.canonicalPath, exported.favoritePaths.single().path)
            assertEquals(comic.canonicalPath, exported.readingHistory.single().path)
            assertEquals(listOf(ordinaryDirectory.canonicalPath), exported.bookcasePaths)
            assertEquals(backup.mangaReadingProgress.single().copy(path = comic.canonicalPath),
                exported.mangaReadingProgress.single())
            assertEquals(backup.ebookReadingProgress.single().copy(path = ebook.canonicalPath),
                exported.ebookReadingProgress.single())
            assertFalse(json.contains("private-fixture"))
            preferenceNames.forEach { assertEquals(savedPreferences[it], context.getSharedPreferences(it, 0).all) }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rewritingPrivateAliasesKeepsTheProgressForAnExistingOrdinaryPath() {
        val root = tempDirectory("comiclab-config-alias-progress")
        try {
            val privateDirectory = File(root, "private-fixture").apply { mkdir() }
            val ordinaryDirectory = File(root, "ordinary-fixture").apply { mkdir() }
            val ordinaryBook = File(ordinaryDirectory, "comic.cbz").apply { writeText("comic") }
            val privateAlias = File(privateDirectory, "../ordinary-fixture/comic.cbz")
            val ordinaryAlias = File(ordinaryDirectory, "../ordinary-fixture/comic.cbz")
            assertTrue(ReaderProgressStore.prepareSave(context, ordinaryBook, 8, -10).commit())
            assertTrue(ReaderProgressStore.prepareSave(context, privateAlias, 2, -20).commit())
            assertTrue(ReaderProgressStore.prepareSave(context, ordinaryAlias, 4, -30).commit())
            assertTrue(PrivacyStore.addPrivacyDirectory(context, privateDirectory))

            assertEquals(
                setOf(
                    ComicLabMangaProgress(ordinaryBook.absolutePath, 8, -10).withFileVersion(),
                    ComicLabMangaProgress(ordinaryAlias.absolutePath, 4, -30).withFileVersion()
                ),
                ComicLabConfigurationStore.export(context).mangaReadingProgress.toSet()
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun exportDropsTagsContainingPrivatePathsAndRetainsOrdinaryTags() {
        val root = tempDirectory("comiclab-config-private-tags")
        try {
            val privateDirectory = File(root, "private-fixture").apply { mkdir() }
            val sibling = File(root, "private-fixture-sibling").apply { mkdir() }
            val semicolonDirectory = File(root, "private-fixture;extra").apply { mkdir() }
            val privateAlias = File(sibling, "../private-fixture/book.cbz")
            val ordinaryTags = listOf("keep", sibling.canonicalPath, "last")
            val tags = listOf(
                ordinaryTags[0], "legacy,${privateDirectory.canonicalPath}",
                ordinaryTags[1], privateAlias.absolutePath, semicolonDirectory.canonicalPath, ordinaryTags[2]
            ).joinToString(";")
            AppSettings.setStartMarkerErrorTags(context, tags)
            assertTrue(PrivacyStore.addPrivacyDirectory(context, privateDirectory))
            assertTrue(PrivacyStore.addPrivacyDirectory(context, semicolonDirectory))

            val json = ComicLabConfigurationJson.encode(ComicLabConfigurationStore.export(context))
            val decoded = ComicLabConfigurationJson.decode(json).configuration
            assertEquals(ordinaryTags.joinToString(";"), decoded.appSettings.startMarkerErrorTags)
            assertEquals(tags, AppSettings.getStartMarkerErrorTags(context))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun exportDropsQuotedPrivatePathAliasesEmbeddedInTags() {
        val root = tempDirectory("comiclab-config-quoted-private-tag")
        try {
            val privateDirectory = File(root, "private-fixture").apply { mkdir() }
            val semicolonDirectory = File(root, "private;edition").apply { mkdir() }
            val ordinary = File(root, "ordinary-fixture").apply { mkdir() }
            val privateAlias = File(ordinary, "../private-fixture").absolutePath
            val outwardAlias = File(privateDirectory, "../ordinary-fixture").absolutePath
            val semicolonAlias = File(ordinary, "../private;edition").absolutePath
            val tags = "keep;legacy,\"$privateAlias\";note,'$outwardAlias';note,\"$semicolonAlias\";last"
            AppSettings.setStartMarkerErrorTags(context, tags)
            assertTrue(PrivacyStore.addPrivacyDirectory(context, privateDirectory))
            assertTrue(PrivacyStore.addPrivacyDirectory(context, semicolonDirectory))

            val json = ComicLabConfigurationJson.encode(ComicLabConfigurationStore.export(context))
            assertEquals("keep;last", ComicLabConfigurationJson.decode(json).configuration.appSettings.startMarkerErrorTags)
            assertEquals(tags, AppSettings.getStartMarkerErrorTags(context))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun exportKeepsOrdinaryPathTagsWithASpaceSuffix() {
        val root = tempDirectory("comiclab-config-space-suffix-tag")
        try {
            val privateDirectory = File(root, "private-fixture").apply { mkdir() }
            val ordinary = File(root, "private-fixture shelf").apply { mkdir() }
            val ordinaryPath = ordinary.canonicalPath
            val quotedOrdinary = File(root, "private-fixture shelf;;edition").apply { mkdir() }
            val quotedOrdinaryPath = "note,\"${quotedOrdinary.canonicalPath}\""
            val tags = "keep;$ordinaryPath;$quotedOrdinaryPath;old,${privateDirectory.canonicalPath};last"
            AppSettings.setStartMarkerErrorTags(context, tags)
            assertTrue(PrivacyStore.addPrivacyDirectory(context, privateDirectory))

            val json = ComicLabConfigurationJson.encode(ComicLabConfigurationStore.export(context))
            val exported = ComicLabConfigurationJson.decode(json).configuration.appSettings.startMarkerErrorTags
            assertEquals("keep;$ordinaryPath;$quotedOrdinaryPath;last", exported)
            assertEquals(tags, AppSettings.getStartMarkerErrorTags(context))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun exportDropsUnquotedPrivatePathsSeparatedFromNotesByCommas() {
        val root = tempDirectory("comiclab-config-unquoted-private-tag")
        try {
            val privateDirectory = File(root, "private-fixture").apply { mkdir() }
            val ordinaryDirectory = File(root, "ordinary-fixture").apply { mkdir() }
            val privatePath = privateDirectory.canonicalPath
            val privateAlias = File(ordinaryDirectory, "../private-fixture").absolutePath
            val tags = listOf(
                "keep",
                "$privatePath,legacy",
                "$privatePath，旧备注",
                "legacy,$privateAlias",
                "old,${ordinaryDirectory.canonicalPath},$privatePath,entry",
                "last"
            ).joinToString(";")
            AppSettings.setStartMarkerErrorTags(context, tags)
            assertTrue(PrivacyStore.addPrivacyDirectory(context, privateDirectory))

            val json = ComicLabConfigurationJson.encode(ComicLabConfigurationStore.export(context))
            assertEquals("keep;last", ComicLabConfigurationJson.decode(json).configuration.appSettings.startMarkerErrorTags)
            assertEquals(tags, AppSettings.getStartMarkerErrorTags(context))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun exportKeepsOrdinaryUnquotedPathsWithSpacesAndLiteralCommas() {
        val root = tempDirectory("comiclab-config-unquoted-ordinary-tag")
        try {
            val privateDirectory = File(root, "private-fixture").apply { mkdir() }
            val ordinaryWithSpace = File(root, "private-fixture shelf").apply { mkdir() }
            val ordinaryWithComma = File(root, "private-fixture,shelf").apply { mkdir() }
            val ordinaryWithTrailingComma = File(root, "private-fixture,").apply { mkdir() }
            val shelf = File(ordinaryWithTrailingComma, "shelf").apply { mkdir() }
            val ordinaryTags = listOf(
                "old,${ordinaryWithSpace.canonicalPath}",
                "旧备注，${ordinaryWithSpace.canonicalPath}，附注",
                ordinaryWithComma.canonicalPath,
                "old,${ordinaryWithComma.canonicalPath},note",
                "old,${shelf.canonicalPath}"
            )
            val tags = (ordinaryTags + "old,${privateDirectory.canonicalPath}").joinToString(";")
            AppSettings.setStartMarkerErrorTags(context, tags)
            assertTrue(PrivacyStore.addPrivacyDirectory(context, privateDirectory))

            val json = ComicLabConfigurationJson.encode(ComicLabConfigurationStore.export(context))
            val exported = ComicLabConfigurationJson.decode(json).configuration.appSettings.startMarkerErrorTags
            assertEquals(ordinaryTags.joinToString(";"), exported)
            assertEquals(tags, AppSettings.getStartMarkerErrorTags(context))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun importRestoresValidEntriesSkipsInvalidOnesAndAppliesSettings() {
        val root = tempDirectory("comiclab-config-import")
        try {
            val comic = File(root, "valid.cbz").apply { writeBytes(byteArrayOf(1, 2)) }
            val epub = File(root, "valid.epub").apply { writeText("epub") }
            val library = File(root, "library").apply { mkdirs() }
            val missingComic = File(root, "missing.cbz")
            val invalidFile = File(root, "invalid.bin").apply { writeText("x") }
            val missingDirectory = File(root, "missing-directory")

            val configuration = ComicLabConfiguration(
                favoriteComics = listOf(
                    ComicLabFavoriteComic(comic.absolutePath, 1L, 2L, comic.lastModified()),
                    ComicLabFavoriteComic(missingComic.absolutePath, 1L, 2L, 3L),
                    ComicLabFavoriteComic(invalidFile.absolutePath, 1L, 2L, 3L)
                ),
                favoritePaths = listOf(
                    ComicLabFavoritePath(library.absolutePath, 2L),
                    ComicLabFavoritePath(missingDirectory.absolutePath, 3L)
                ),
                readingHistory = listOf(
                    ComicLabHistoryEntry(comic.absolutePath, 4L, comic.length(), comic.lastModified()),
                    ComicLabHistoryEntry(missingComic.absolutePath, 5L, 0L, 0L)
                ),
                bookcasePaths = listOf(library.absolutePath, missingDirectory.absolutePath),
                mangaReadingProgress = listOf(
                    ComicLabMangaProgress(comic.absolutePath, 8, 9).withFileVersion(),
                    ComicLabMangaProgress(epub.absolutePath, 8, 9).withFileVersion()
                ),
                ebookReadingProgress = listOf(
                    ComicLabEbookProgress(epub.absolutePath, 2, 0.6f).withFileVersion(),
                    ComicLabEbookProgress(missingComic.absolutePath, 1, 0.2f)
                ),
                appSettings = ComicLabAppSettings(
                    darkModeEnabled = true,
                    readingDirection = AppSettings.READING_DIRECTION_RIGHT_TO_LEFT
                )
            )

            val result = ComicLabConfigurationStore.importAndMerge(
                context,
                configuration,
                initiallySkippedEntries = 1
            )

            assertEquals(8, result.restoredEntries)
            assertEquals(8, result.skippedEntries)
            assertEquals(comic.absolutePath, FavoriteComicStore.items(context).single().file.absolutePath)
            assertEquals(library.absolutePath, FavoritePathStore.items(context).single().directory.absolutePath)
            assertEquals(comic.absolutePath, ReadingHistoryStore.items(context).single().file.absolutePath)
            assertEquals(ComicLabMangaProgress(comic.absolutePath, 8, 9), MangaReaderActivity.savedReadingProgress(context, comic))
            assertEquals(
                com.example.comiclab.ebook.EbookProgress(2, 0.6f),
                com.example.comiclab.core.store.EbookProgressStore.load(context, epub)
            )
            assertTrue(AppSettings.isDarkModeEnabled(context))
            assertEquals(AppSettings.READING_DIRECTION_RIGHT_TO_LEFT, AppSettings.getReadingDirection(context))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun importDoesNotCountDeferredSettingsBeforeTheyAreApplied() {
        val configuration = ComicLabConfiguration(
            appSettings = ComicLabAppSettings(darkModeEnabled = true)
        )

        val result = ComicLabConfigurationStore.importAndMerge(
            context,
            configuration,
            applyAppSettings = false
        )

        assertEquals(0, result.restoredEntries)
        assertEquals(0, result.skippedEntries)
        assertFalse(AppSettings.isDarkModeEnabled(context))
    }

    @Test
    fun importCountsOnlyEntriesRetainedAfterAllThreeCollectionLimits() {
        val root = tempDirectory("comiclab-count-limits")
        try {
            val files = (0..101).map { File(root, "$it.cbz").apply { writeText("comic") } }
            val directories = (0..21).map { File(root, "shelf-$it").apply { mkdir() } }
            val result = ComicLabConfigurationStore.importAndMerge(context, ComicLabConfiguration(
                favoriteComics = files.mapIndexed { index, f -> ComicLabFavoriteComic(f.absolutePath, index + 1L, f.length(), f.lastModified()) },
                favoritePaths = directories.mapIndexed { index, f -> ComicLabFavoritePath(f.absolutePath, index + 1L) },
                readingHistory = files.take(32).mapIndexed { index, f -> ComicLabHistoryEntry(f.absolutePath, index + 1L, f.length(), f.lastModified()) }
            ), initiallySkippedEntries = 3)
            val retained = FavoriteComicStore.items(context).size + FavoritePathStore.items(context).size + ReadingHistoryStore.items(context).size
            assertEquals(150, retained)
            assertEquals(retained, result.restoredEntries)
            assertEquals(9, result.skippedEntries)
        } finally { root.deleteRecursively() }
    }

    @Test
    fun fullLocalFavoritesAreNotEvictedByOlderBackupEntries() {
        val root = tempDirectory("comiclab-full-local-favorites")
        try {
            val comics = List(100) { index ->
                val file = File(root, "local-$index.cbz").apply { writeText("comic") }
                FavoriteComicStore.Item(file, 1000L + index, 5L, 10L)
            }
            val paths = List(20) { index ->
                val directory = File(root, "local-shelf-$index").apply { mkdir() }
                FavoritePathStore.Item(directory, 1000L + index)
            }
            assertEquals(100, FavoriteComicStore.merge(context, comics))
            assertEquals(20, FavoritePathStore.merge(context, paths))
            val oldComic = File(root, "old.cbz").apply { writeText("comic") }
            val oldPath = File(root, "old-shelf").apply { mkdir() }

            val result = ComicLabConfigurationStore.importAndMerge(context, ComicLabConfiguration(
                favoriteComics = listOf(ComicLabFavoriteComic(oldComic.absolutePath, 1L, 5L, 1L)),
                favoritePaths = listOf(ComicLabFavoritePath(oldPath.absolutePath, 1L))
            ), applyAppSettings = false)

            assertEquals(comics, FavoriteComicStore.items(context))
            assertEquals(paths, FavoritePathStore.items(context))
            assertEquals(0, result.restoredEntries)
            assertEquals(2, result.skippedEntries)
        } finally { root.deleteRecursively() }
    }

    @Test
    fun importUsesOnlyAvailableSlotsAndPreservesLocalFavoritesOnRepeat() {
        val root = tempDirectory("comiclab-local-favorite-capacity")
        try {
            val comics = List(99) { index ->
                val file = File(root, "local-$index.cbz").apply { writeText("comic") }
                FavoriteComicStore.Item(file, 1000L + index, 5L, 10L)
            }
            val paths = List(19) { index ->
                val directory = File(root, "local-shelf-$index").apply { mkdir() }
                FavoritePathStore.Item(directory, 1000L + index)
            }
            FavoriteComicStore.merge(context, comics)
            FavoritePathStore.merge(context, paths)
            val offlineComic = comics.last().file
            val offlinePath = paths.last().directory
            assertTrue(offlineComic.delete())
            assertTrue(offlinePath.delete())
            val olderComic = File(root, "older.cbz").apply { writeText("comic") }
            val newerComic = File(root, "newer.cbz").apply { writeText("comic") }
            val olderPath = File(root, "older-shelf").apply { mkdir() }
            val newerPath = File(root, "newer-shelf").apply { mkdir() }
            val backup = ComicLabConfiguration(
                favoriteComics = listOf(
                    ComicLabFavoriteComic(newerComic.absolutePath, 20L, 5L, 20L),
                    ComicLabFavoriteComic(comics.first().file.absolutePath, 1L, 2L, 1L),
                    ComicLabFavoriteComic(olderComic.absolutePath, 5L, 5L, 1L),
                    ComicLabFavoriteComic(olderComic.absolutePath, 10L, 5L, 10L)
                ),
                favoritePaths = listOf(
                    ComicLabFavoritePath(newerPath.absolutePath, 20L),
                    ComicLabFavoritePath(paths.first().directory.absolutePath, 1L),
                    ComicLabFavoritePath(olderPath.absolutePath, 5L),
                    ComicLabFavoritePath(olderPath.absolutePath, 10L)
                )
            )

            val first = ComicLabConfigurationStore.importAndMerge(context, backup, applyAppSettings = false)
            assertEquals(4, first.restoredEntries)
            assertEquals(4, first.skippedEntries)
            val second = ComicLabConfigurationStore.importAndMerge(context, backup, applyAppSettings = false)
            assertEquals(4, second.restoredEntries)
            assertEquals(4, second.skippedEntries)

            offlineComic.writeText("comic")
            assertTrue(offlinePath.mkdir())
            assertEquals(
                listOf(FavoriteComicStore.Item(olderComic, 10L, 5L, 10L)) + comics,
                FavoriteComicStore.items(context)
            )
            assertEquals(listOf(FavoritePathStore.Item(olderPath, 10L)) + paths, FavoritePathStore.items(context))
        } finally { root.deleteRecursively() }
    }

    @Test
    fun duplicatePathsCountOncePerCategoryAndKeepExistingMergeRules() {
        val root = tempDirectory("comiclab-count-duplicates")
        try {
            val comic = File(root, "comic.cbz").apply { writeText("comic") }
            val ebook = File(root, "novel.epub").apply { writeText("ebook") }
            val shelf = File(root, "shelf").apply { mkdir() }
            val result = ComicLabConfigurationStore.importAndMerge(context, ComicLabConfiguration(
                favoriteComics = listOf(10L, 20L).map { ComicLabFavoriteComic(comic.absolutePath, it, 5L, 1L) },
                favoritePaths = listOf(10L, 20L).map { ComicLabFavoritePath(shelf.absolutePath, it) },
                readingHistory = listOf(20L, 10L).map { ComicLabHistoryEntry(comic.absolutePath, it, 5L, 1L) },
                bookcasePaths = listOf(shelf.absolutePath, shelf.absolutePath),
                mangaReadingProgress = listOf(
                    ComicLabMangaProgress(comic.absolutePath, 4, 1).withFileVersion(),
                    ComicLabMangaProgress(comic.absolutePath, 2, 3).withFileVersion()
                ),
                ebookReadingProgress = listOf(
                    ComicLabEbookProgress(ebook.absolutePath, 4, 0.8f).withFileVersion(),
                    ComicLabEbookProgress(ebook.absolutePath, 2, 0.3f).withFileVersion()
                )
            ))
            assertEquals(6, result.restoredEntries)
            assertEquals(6, result.skippedEntries)
            assertEquals(20L, FavoriteComicStore.items(context).single().addedAt)
            assertEquals(20L, FavoritePathStore.items(context).single().addedAt)
            assertEquals(20L, ReadingHistoryStore.items(context).single().lastReadAt)
            assertEquals(ComicLabMangaProgress(comic.absolutePath, 2, 3), MangaReaderActivity.savedReadingProgress(context, comic))
            assertEquals(com.example.comiclab.ebook.EbookProgress(2, 0.3f), com.example.comiclab.core.store.EbookProgressStore.load(context, ebook))
        } finally { root.deleteRecursively() }
    }

    @Test
    fun importingExportedProgressSkipsReplacedFilesAndRestoresUnchangedFiles() {
        val root = tempDirectory("comiclab-import-file-version")
        try {
            val comic = File(root, "comic.cbz").apply { writeText("original") }
            val ebook = File(root, "book.epub").apply { writeText("original") }
            val sameComic = File(root, "same.cbz").apply { writeText("comic") }
            val sameEbook = File(root, "same.epub").apply { writeText("ebook") }
            val originalTime = 1_700_000_000_000L
            assertTrue(comic.setLastModified(originalTime))
            assertTrue(ebook.setLastModified(originalTime))
            assertTrue(ReaderProgressStore.prepareSave(context, comic, 7, -20).commit())
            assertTrue(ReaderProgressStore.prepareSave(context, sameComic, 4, -15).commit())
            EbookProgressStore.save(context, ebook, EbookProgress(3, 0.4f))
            EbookProgressStore.save(context, sameEbook, EbookProgress(2, 0.5f))
            val backup = ComicLabConfigurationJson.decode(
                ComicLabConfigurationJson.encode(ComicLabConfigurationStore.export(context))
            )
            assertEquals(0, backup.skippedEntries)
            assertEquals(2, backup.configuration.mangaReadingProgress.size)
            assertEquals(2, backup.configuration.ebookReadingProgress.size)

            comic.writeText("replaced")
            assertTrue(comic.setLastModified(originalTime + 5_000))
            ebook.writeText("replacement ebook")
            assertTrue(ebook.setLastModified(originalTime))
            assertEquals(null, ReaderProgressStore.savedReadingProgress(context, comic))
            assertEquals(null, EbookProgressStore.load(context, ebook))
            assertTrue(context.getSharedPreferences("reader_prefs", 0).edit().clear().commit())
            assertTrue(context.getSharedPreferences("ebook_progress_prefs", 0).edit().clear().commit())

            val result = ComicLabConfigurationStore.importAndMerge(context, backup.configuration, applyAppSettings = false)

            assertEquals(ComicLabConfigurationImportSummary(2, 2), result)
            assertEquals(null, ReaderProgressStore.savedReadingProgress(context, comic))
            assertEquals(null, EbookProgressStore.load(context, ebook))
            assertEquals(4 to -15, ReaderProgressStore.readPositionAndOffset(context, sameComic))
            assertEquals(EbookProgress(2, 0.5f), EbookProgressStore.load(context, sameEbook))
        } finally { root.deleteRecursively() }
    }

    @Test
    fun importingLegacyUnversionedProgressSkipsItButRestoresFavoritesAndHistory() {
        val root = tempDirectory("comiclab-import-unversioned-progress")
        try {
            val comic = File(root, "comic.cbz").apply { writeText("comic") }
            val ebook = File(root, "book.epub").apply { writeText("ebook") }
            val backup = ComicLabConfigurationJson.decode(
                ComicLabConfigurationJson.encode(ComicLabConfiguration(
                    schemaVersion = 1,
                    favoriteComics = listOf(ComicLabFavoriteComic(comic.path, 1, comic.length(), comic.lastModified())),
                    readingHistory = listOf(ComicLabHistoryEntry(ebook.path, 2, ebook.length(), ebook.lastModified())),
                    mangaReadingProgress = listOf(ComicLabMangaProgress(comic.path, 4, -12)),
                    ebookReadingProgress = listOf(ComicLabEbookProgress(ebook.path, 3, 0.5f))
                ))
            )
            val result = ComicLabConfigurationStore.importAndMerge(context, backup.configuration, applyAppSettings = false)

            assertEquals(ComicLabConfigurationImportSummary(2, 2), result)
            assertTrue(FavoriteComicStore.isFavorite(context, comic))
            assertEquals(listOf(ebook), ReadingHistoryStore.items(context).map { it.file })
            assertEquals(null, ReaderProgressStore.savedReadingProgress(context, comic))
            assertEquals(null, EbookProgressStore.load(context, ebook))
        } finally { root.deleteRecursively() }
    }

    @Test
    fun mismatchedDuplicateProgressCannotOverrideMatchingBackupEntry() {
        val root = tempDirectory("comiclab-import-mixed-file-versions")
        try {
            val comic = File(root, "comic.cbz").apply { writeText("comic") }
            val ebook = File(root, "book.epub").apply { writeText("ebook") }
            val manga = ComicLabMangaProgress(comic.path, 4, -12).withFileVersion()
            val electronicBook = ComicLabEbookProgress(ebook.path, 3, 0.5f).withFileVersion()
            val staleManga = manga.copy(
                position = 9,
                fileVersion = checkNotNull(manga.fileVersion).copy(modifiedAt = 1)
            )
            val staleEbook = electronicBook.copy(
                chapterIndex = 8,
                fileVersion = checkNotNull(electronicBook.fileVersion).copy(fileSize = 1)
            )
            val summary = ComicLabConfigurationStore.importAndMerge(
                context,
                ComicLabConfiguration(
                    mangaReadingProgress = listOf(manga, staleManga),
                    ebookReadingProgress = listOf(electronicBook, staleEbook)
                ),
                applyAppSettings = false
            )

            assertEquals(ComicLabConfigurationImportSummary(2, 2), summary)
            assertEquals(4 to -12, ReaderProgressStore.readPositionAndOffset(context, comic))
            assertEquals(EbookProgress(3, 0.5f), EbookProgressStore.load(context, ebook))
        } finally { root.deleteRecursively() }
    }

    @Test
    fun importSkipsReplacedFilesBeforeWritingAndDoesNotLeaveProgressForTheOldVersions() {
        val root = tempDirectory("comiclab-import-replaced-during-write")
        try {
            val comic = File(root, "comic.cbz").apply { writeText("original comic") }
            val ebook = File(root, "book.epub").apply { writeText("original ebook") }
            val comicTime = comic.lastModified()
            val ebookTime = ebook.lastModified()
            val configuration = ComicLabConfiguration(
                mangaReadingProgress = listOf(ComicLabMangaProgress(comic.path, 9, -10).withFileVersion()),
                ebookReadingProgress = listOf(ComicLabEbookProgress(ebook.path, 6, 0.5f).withFileVersion())
            )
            val changes = mutableListOf<String>()
            val importContext = object : ContextWrapper(context) {
                private var mangaReads = 0
                override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                    val preferences = super.getSharedPreferences(name, mode)
                    if (name == "reader_prefs" && ++mangaReads == 2) {
                        comic.writeText("replacement comic with a different size")
                        changes += name
                    }
                    if (name != "ebook_progress_prefs") return preferences
                    return object : SharedPreferences by preferences {
                        override fun edit(): SharedPreferences.Editor {
                            ebook.writeText("replacement ebook with a different size")
                            changes += name
                            return preferences.edit()
                        }
                    }
                }
            }

            val result = ComicLabConfigurationStore.importAndMerge(importContext, configuration, applyAppSettings = false)

            assertEquals(listOf("reader_prefs", "ebook_progress_prefs"), changes)
            assertEquals(ComicLabConfigurationImportSummary(0, 2), result)
            assertEquals(null, ReaderProgressStore.savedReadingProgress(context, comic))
            assertEquals(null, EbookProgressStore.load(context, ebook))
            comic.writeText("original comic")
            ebook.writeText("original ebook")
            assertTrue(comic.setLastModified(comicTime))
            assertTrue(ebook.setLastModified(ebookTime))
            assertEquals(null, ReaderProgressStore.savedReadingProgress(context, comic))
            assertEquals(null, EbookProgressStore.load(context, ebook))
        } finally { root.deleteRecursively() }
    }

    @Test
    fun importPreservesLocalProgressWrittenAfterPreflight() {
        val root = tempDirectory("comiclab-import-local-during-write")
        try {
            val comic = File(root, "comic.cbz").apply { writeText("comic") }
            val ebook = File(root, "book.epub").apply { writeText("ebook") }
            val configuration = ComicLabConfiguration(
                mangaReadingProgress = listOf(ComicLabMangaProgress(comic.path, 9, -10).withFileVersion()),
                ebookReadingProgress = listOf(ComicLabEbookProgress(ebook.path, 6, 0.5f).withFileVersion())
            )
            val localEbook = EbookProgress(2, 0.7f)
            val importContext = object : ContextWrapper(context) {
                private val reads = mutableMapOf<String, Int>()
                override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                    if (name == "reader_prefs" || name == "ebook_progress_prefs") {
                        val count = (reads[name] ?: 0) + 1
                        reads[name] = count
                        if (count == 2) {
                            if (name == "reader_prefs") {
                                assertTrue(ReaderProgressStore.prepareSave(context, comic, 3, -15).commit())
                            } else {
                                EbookProgressStore.save(context, ebook, localEbook)
                            }
                        }
                    }
                    return super.getSharedPreferences(name, mode)
                }
            }

            val result = ComicLabConfigurationStore.importAndMerge(importContext, configuration, applyAppSettings = false)

            assertEquals(ComicLabConfigurationImportSummary(0, 2, 2), result)
            assertEquals(3 to -15, ReaderProgressStore.readPositionAndOffset(context, comic))
            assertEquals(localEbook, EbookProgressStore.load(context, ebook))
        } finally { root.deleteRecursively() }
    }

    @Test
    fun importPreservesExistingMangaAndEbookProgressInsteadOfRollingBack() {
        val root = tempDirectory("comiclab-progress-local-wins")
        try {
            val comic = File(root, "comic.cbz").apply { writeText("comic") }
            val ebook = File(root, "novel.epub").apply { writeText("ebook") }
            val localManga = ComicLabMangaProgress(comic.absolutePath, 14, 256)
            val localEbook = com.example.comiclab.ebook.EbookProgress(8, 0.75f)
            MangaReaderActivity.restoreReadingProgress(context, comic, localManga)
            com.example.comiclab.core.store.EbookProgressStore.save(context, ebook, localEbook)

            val result = ComicLabConfigurationStore.importAndMerge(
                context,
                ComicLabConfiguration(
                    mangaReadingProgress = listOf(ComicLabMangaProgress(comic.absolutePath, 2, 0).withFileVersion()),
                    ebookReadingProgress = listOf(ComicLabEbookProgress(ebook.absolutePath, 1, 0.2f).withFileVersion())
                ),
                applyAppSettings = false
            )

            assertEquals(0, result.restoredEntries)
            assertEquals(2, result.skippedEntries)
            assertEquals(2, result.preservedReadingProgressEntries)
            assertEquals(localManga, MangaReaderActivity.savedReadingProgress(context, comic))
            assertEquals(localEbook, com.example.comiclab.core.store.EbookProgressStore.load(context, ebook))
        } finally { root.deleteRecursively() }
    }

    @Test
    fun importPreservesQueuedFirstPageProgressAndFillsMissingComic() {
        val root = tempDirectory("comiclab-progress-pending")
        try {
            val local = File(root, "local.cbz").apply { writeText("comic") }
            val missing = File(root, "missing.cbz").apply { writeText("comic") }
            lateinit var queued: ReaderProgressStore.PreparedWrite
            ReaderProgressStore.enqueueSave(context, ReaderProgressStore.readerArchiveKey(local), 0, 0) {
                queued = it
            }
            val result = ComicLabConfigurationStore.importAndMerge(
                context,
                ComicLabConfiguration(mangaReadingProgress = listOf(
                    ComicLabMangaProgress(local.absolutePath, 6, -15).withFileVersion(),
                    ComicLabMangaProgress(missing.absolutePath, 3, -27).withFileVersion()
                )),
                applyAppSettings = false
            )

            assertEquals(1, result.restoredEntries)
            assertEquals(1, result.skippedEntries)
            assertEquals(1, result.preservedReadingProgressEntries)
            assertEquals(null, MangaReaderActivity.savedReadingProgress(context, local))
            assertEquals(3 to -27, ReaderProgressStore.readPositionAndOffset(context, missing))
            assertTrue(queued.commit())
            assertEquals(ComicLabMangaProgress(local.absolutePath, 0, 0), MangaReaderActivity.savedReadingProgress(context, local))
        } finally { root.deleteRecursively() }
    }

    @Test
    fun explicitFirstPageProgressAlsoWinsOverBackup() {
        val root = tempDirectory("comiclab-progress-first-page")
        try {
            val comic = File(root, "comic.cbz").apply { writeText("comic") }
            val ebook = File(root, "novel.epub").apply { writeText("ebook") }
            val localManga = ComicLabMangaProgress(comic.absolutePath, 0, 0)
            val localEbook = com.example.comiclab.ebook.EbookProgress(0, 0f)
            MangaReaderActivity.restoreReadingProgress(context, comic, localManga)
            com.example.comiclab.core.store.EbookProgressStore.save(context, ebook, localEbook)

            val result = ComicLabConfigurationStore.importAndMerge(
                context,
                ComicLabConfiguration(
                    mangaReadingProgress = listOf(ComicLabMangaProgress(comic.absolutePath, 6, 128).withFileVersion()),
                    ebookReadingProgress = listOf(ComicLabEbookProgress(ebook.absolutePath, 4, 0.6f).withFileVersion())
                ),
                applyAppSettings = false
            )

            assertEquals(0, result.restoredEntries)
            assertEquals(2, result.skippedEntries)
            assertEquals(2, result.preservedReadingProgressEntries)
            assertEquals(localManga, MangaReaderActivity.savedReadingProgress(context, comic))
            assertEquals(localEbook, com.example.comiclab.core.store.EbookProgressStore.load(context, ebook))
        } finally { root.deleteRecursively() }
    }

    @Test
    fun ebookProgressAliasesKeepLastBackupEntryAndCountOneStoredItem() {
        val root = tempDirectory("comiclab-ebook-progress-alias")
        try {
            val ebook = File(root, "novel.epub").apply { writeText("ebook") }
            val alias = File(root, "./novel.epub")
            assertTrue(ebook.absolutePath != alias.absolutePath)
            assertEquals(
                com.example.comiclab.core.store.EbookProgressStore.fileIdentity(ebook),
                com.example.comiclab.core.store.EbookProgressStore.fileIdentity(alias)
            )

            val result = ComicLabConfigurationStore.importAndMerge(
                context,
                ComicLabConfiguration(ebookReadingProgress = listOf(
                    ComicLabEbookProgress(ebook.absolutePath, 1, 0.2f).withFileVersion(),
                    ComicLabEbookProgress(alias.absolutePath, 4, 0.8f).withFileVersion()
                )),
                applyAppSettings = false
            )

            assertEquals(1, result.restoredEntries)
            assertEquals(1, result.skippedEntries)
            assertEquals(0, result.preservedReadingProgressEntries)
            assertEquals(
                com.example.comiclab.ebook.EbookProgress(4, 0.8f),
                com.example.comiclab.core.store.EbookProgressStore.load(context, ebook)
            )
        } finally { root.deleteRecursively() }
    }

    @Test
    fun ebookProgressAliasesReportOnePreservedLocalConflict() {
        val root = tempDirectory("comiclab-ebook-progress-alias-conflict")
        try {
            val ebook = File(root, "novel.epub").apply { writeText("ebook") }
            val alias = File(root, "./novel.epub")
            assertTrue(ebook.absolutePath != alias.absolutePath)
            val local = com.example.comiclab.ebook.EbookProgress(7, 0.65f)
            com.example.comiclab.core.store.EbookProgressStore.save(context, ebook, local)

            val result = ComicLabConfigurationStore.importAndMerge(
                context,
                ComicLabConfiguration(ebookReadingProgress = listOf(
                    ComicLabEbookProgress(ebook.absolutePath, 1, 0.2f).withFileVersion(),
                    ComicLabEbookProgress(alias.absolutePath, 4, 0.8f).withFileVersion()
                )),
                applyAppSettings = false
            )

            assertEquals(0, result.restoredEntries)
            assertEquals(2, result.skippedEntries)
            assertEquals(1, result.preservedReadingProgressEntries)
            assertEquals(local, com.example.comiclab.core.store.EbookProgressStore.load(context, ebook))
        } finally { root.deleteRecursively() }
    }

    @Test
    fun olderImportedHistoryIsSkippedWhenLocalRecordWins() {
        val root = tempDirectory("comiclab-count-history")
        try {
            val comic = File(root, "comic.cbz").apply { writeText("comic") }
            ReadingHistoryStore.merge(context, listOf(ReadingHistoryStore.Item(comic, 200L, 5L, 1L)))
            val result = ComicLabConfigurationStore.importAndMerge(context, ComicLabConfiguration(
                readingHistory = listOf(ComicLabHistoryEntry(comic.absolutePath, 100L, 1L, 1L))
            ))
            assertEquals(0, result.restoredEntries)
            assertEquals(1, result.skippedEntries)
            assertEquals(200L, ReadingHistoryStore.items(context).single().lastReadAt)
        } finally { root.deleteRecursively() }
    }

    @Test
    fun alreadyExistingFavoritesAndBookcaseSelectionsStillCountAsRetained() {
        val root = tempDirectory("comiclab-count-existing")
        try {
            val comic = File(root, "comic.cbz").apply { writeText("comic") }
            val shelf = File(root, "shelf").apply { mkdir() }
            FavoriteComicStore.record(context, comic)
            AppSettings.setBookcaseDirectory(context, shelf, true)
            val result = ComicLabConfigurationStore.importAndMerge(context, ComicLabConfiguration(
                favoriteComics = listOf(ComicLabFavoriteComic(comic.absolutePath, 10L, 5L, 1L)),
                bookcasePaths = listOf(shelf.absolutePath)
            ))
            assertEquals(2, result.restoredEntries)
            assertEquals(0, result.skippedEntries)
            assertTrue(AppSettings.isBookcaseDirectory(context, shelf))
        } finally { root.deleteRecursively() }
    }

    @Test
    fun decodeSkipsAndDuplicateSkipsAreAccountedExactlyOnce() {
        val root = tempDirectory("comiclab-count-decode")
        try {
            val comic = File(root, "comic.cbz").apply { writeText("comic") }
            val configuration = ComicLabConfiguration(favoriteComics = List(2) { ComicLabFavoriteComic(comic.absolutePath, 1L, 5L, 1L) })
            val json = org.json.JSONObject(ComicLabConfigurationJson.encode(configuration))
            json.getJSONArray("favoriteComics").put(7)
            val decoded = ComicLabConfigurationJson.decode(json.toString())
            assertEquals(1, decoded.skippedEntries)
            val result = ComicLabConfigurationStore.importAndMerge(context, decoded.configuration, decoded.skippedEntries)
            assertEquals(1, result.restoredEntries)
            assertEquals(2, result.skippedEntries)
        } finally { root.deleteRecursively() }
    }

    @Test
    fun importRejectsCorruptLocalCollectionsAndPreservesTheirOriginalJson() {
        val stores = listOf(
            "favorite_comic_prefs" to "favorite_comics",
            "favorite_path_prefs" to "favorite_paths",
            "reading_history_prefs" to "reading_history"
        )
        stores.forEach { (name, key) ->
            preferenceNames.forEach { context.getSharedPreferences(it, 0).edit().clear().commit() }
            val preferences = context.getSharedPreferences(name, 0)
            preferences.edit().putString(key, "[{broken").commit()
            assertThrows(IllegalStateException::class.java) {
                ComicLabConfigurationStore.importAndMerge(
                    context,
                    ComicLabConfiguration(appSettings = ComicLabAppSettings(darkModeEnabled = true))
                )
            }
            assertEquals("[{broken", preferences.getString(key, null))
            assertFalse(AppSettings.isDarkModeEnabled(context))
        }
    }

    @Test
    fun corruptLaterStoreAbortsBeforeEarlierImportDataIsWritten() {
        val root = tempDirectory("comiclab-config-preflight")
        try {
            val comic = File(root, "comic.cbz").apply { writeText("comic") }
            val favoritePreferences = context.getSharedPreferences("favorite_comic_prefs", 0)
            context.getSharedPreferences("reading_history_prefs", 0)
                .edit().putString("reading_history", "[{broken").commit()

            assertThrows(IllegalStateException::class.java) {
                ComicLabConfigurationStore.importAndMerge(
                    context,
                    ComicLabConfiguration(
                        favoriteComics = listOf(
                            ComicLabFavoriteComic(comic.absolutePath, 1L, comic.length(), comic.lastModified())
                        ),
                        appSettings = ComicLabAppSettings(darkModeEnabled = true)
                    )
                )
            }

            assertFalse(favoritePreferences.contains("favorite_comics"))
            assertFalse(AppSettings.isDarkModeEnabled(context))
            assertEquals("[{broken", context.getSharedPreferences("reading_history_prefs", 0)
                .getString("reading_history", null))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun corruptBrightnessPreferenceAbortsBeforeEarlierImportDataIsWritten() {
        val root = tempDirectory("comiclab-config-settings-preflight")
        try {
            val comic = File(root, "comic.cbz").apply { writeText("comic") }
            val favoritePreferences = context.getSharedPreferences("favorite_comic_prefs", 0)
            context.getSharedPreferences("app_settings", 0).edit()
                .putString("custom_reader_brightness", "broken")
                .commit()

            assertThrows(ClassCastException::class.java) {
                ComicLabConfigurationStore.importAndMerge(
                    context,
                    ComicLabConfiguration(
                        favoriteComics = listOf(
                            ComicLabFavoriteComic(comic.absolutePath, 1L, comic.length(), comic.lastModified())
                        ),
                        appSettings = ComicLabAppSettings(customReaderBrightness = 100)
                    )
                )
            }

            assertFalse(favoritePreferences.contains("favorite_comics"))
            assertEquals("broken", context.getSharedPreferences("app_settings", 0)
                .getString("custom_reader_brightness", null))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun existingOfflineFavoritesUseCapacityButDoNotCountAsImported() {
        val root = tempDirectory("comiclab-count-offline")
        try {
            val rows = org.json.JSONArray()
            repeat(100) { index -> rows.put(org.json.JSONObject()
                .put("path", File(root, "offline-$index.cbz").absolutePath)
                .put("addedAt", index + 1L).put("fileSize", 5L).put("modifiedAt", 1L)) }
            val preferences = context.getSharedPreferences("favorite_comic_prefs", 0)
            preferences.edit().putString("favorite_comics", rows.toString()).commit()
            val file = File(root, "new.cbz").apply { writeText("comic") }
            val result = ComicLabConfigurationStore.importAndMerge(context, ComicLabConfiguration(
                favoriteComics = listOf(ComicLabFavoriteComic(file.absolutePath, 1000L, 5L, 1L))
            ))
            assertEquals(0, result.restoredEntries)
            assertEquals(1, result.skippedEntries)
            assertEquals(100, org.json.JSONArray(preferences.getString("favorite_comics", null)).length())
            assertTrue(FavoriteComicStore.items(context).isEmpty())
        } finally { root.deleteRecursively() }
    }

    @Test
    fun olderNewHistoryOutsideFinalWindowIsCountedAsSkipped() {
        val root = tempDirectory("comiclab-count-history-window")
        try {
            val current = (0 until 30).map { File(root, "current-$it.cbz").apply { writeText("comic") } }
            ReadingHistoryStore.merge(context, current.mapIndexed { index, f -> ReadingHistoryStore.Item(f, 1000L + index, 5L, 1L) })
            val imported = File(root, "old.cbz").apply { writeText("comic") }
            val result = ComicLabConfigurationStore.importAndMerge(context, ComicLabConfiguration(
                readingHistory = listOf(ComicLabHistoryEntry(imported.absolutePath, 1L, 5L, 1L))
            ))
            assertEquals(0, result.restoredEntries)
            assertEquals(1, result.skippedEntries)
            assertEquals(current.toSet(), ReadingHistoryStore.items(context).map { it.file }.toSet())
        } finally { root.deleteRecursively() }
    }

    @Test
    fun exportIncludesPendingQueuedProgressAndHidesClearedProgress() {
        val root = tempDirectory("comiclab-config-export-pending")
        try {
            val queuedBook = File(root, "queued.cbz").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val clearedBook = File(root, "cleared.cbz").apply { writeBytes(byteArrayOf(4, 5, 6)) }
            lateinit var queuedWrite: ReaderProgressStore.PreparedWrite
            ReaderProgressStore.enqueueSave(
                context,
                ReaderProgressStore.readerArchiveKey(queuedBook),
                position = 6,
                offset = -32,
                coveredPosition = 7
            ) { queuedWrite = it }

            lateinit var blockedWrite: ReaderProgressStore.PreparedWrite
            val original = context.getSharedPreferences("reader_prefs", 0)
            val commitStarted = java.util.concurrent.CountDownLatch(1)
            val finishCommit = java.util.concurrent.CountDownLatch(1)
            val blockingPrefs = object : android.content.SharedPreferences by original {
                override fun edit(): android.content.SharedPreferences.Editor {
                    val editor = original.edit()
                    return object : android.content.SharedPreferences.Editor by editor {
                        override fun putInt(key: String, value: Int): android.content.SharedPreferences.Editor {
                            editor.putInt(key, value)
                            return this
                        }

                        override fun commit(): Boolean {
                            commitStarted.countDown()
                            check(finishCommit.await(5, java.util.concurrent.TimeUnit.SECONDS))
                            return editor.commit()
                        }
                    }
                }
            }
            blockedWrite = ReaderProgressStore.prepareSave(blockingPrefs, clearedBook, position = 4, offset = -12)
            val writer = java.util.concurrent.FutureTask { blockedWrite.commit() }
            Thread(writer).apply { isDaemon = true }.start()
            try {
                assertTrue(commitStarted.await(3, java.util.concurrent.TimeUnit.SECONDS))
                ReaderProgressStore.clearSavedReadingProgress(context, clearedBook)

                val exported = ComicLabConfigurationStore.export(context)

                assertEquals(
                    listOf(ComicLabMangaProgress(queuedBook.absolutePath, 6, -32, coveredPosition = 7).withFileVersion()),
                    exported.mangaReadingProgress
                )
            } finally {
                finishCommit.countDown()
                assertFalse(writer.get(5, java.util.concurrent.TimeUnit.SECONDS))
            }
            assertTrue(queuedWrite.commit())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun exportAndImportPreserveProgressTotalsAndFileReadingProgressToggle() {
        val root = tempDirectory("comiclab-config-progress-totals")
        try {
            val cbz = File(root, "comic.cbz").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val epub = File(root, "novel.epub").apply { writeText("epub") }
            val movedEpub = File(root, "moved.epub")
            ReaderProgressStore.prepareSave(context, cbz, 3, -10, coveredPosition = 4, totalCount = 16).commit()
            com.example.comiclab.core.store.EbookProgressStore.save(
                context,
                epub,
                com.example.comiclab.ebook.EbookProgress(1, 0.5f),
                chapterCount = 4
            )
            // Saving without chapterCount keeps existing chapterCount intact.
            com.example.comiclab.core.store.EbookProgressStore.save(
                context,
                epub,
                com.example.comiclab.ebook.EbookProgress(2, 0.0f)
            )
            assertEquals(500, com.example.comiclab.core.store.EbookProgressStore.savedSliderProgress(context, epub))
            AppSettings.setShowFileReadingProgressEnabled(context, true)

            val exported = ComicLabConfigurationStore.export(context)
            assertEquals(
                listOf(ComicLabMangaProgress(cbz.absolutePath, 3, -10, coveredPosition = 4, totalCount = 16).withFileVersion()),
                exported.mangaReadingProgress
            )
            assertEquals(
                listOf(ComicLabEbookProgress(epub.absolutePath, 2, 0.0f, chapterCount = 4).withFileVersion()),
                exported.ebookReadingProgress
            )
            assertTrue(exported.appSettings.showFileReadingProgress == true)

            clearPreferences()
            ComicLabConfigurationStore.importAndMerge(context, exported)
            assertEquals(16, ReaderProgressStore.savedTotalPageCount(context, cbz))
            assertEquals(500, com.example.comiclab.core.store.EbookProgressStore.savedSliderProgress(context, epub))
            assertTrue(AppSettings.isShowFileReadingProgressEnabled(context))

            val completeMove = com.example.comiclab.core.store.EbookProgressStore.prepareMove(context, epub)
            assertTrue(epub.renameTo(movedEpub))
            completeMove?.invoke(movedEpub)
            assertEquals(500, com.example.comiclab.core.store.EbookProgressStore.savedSliderProgress(context, movedEpub))
        } finally {
            root.deleteRecursively()
        }
    }

    private fun tempDirectory(prefix: String): File = Files.createTempDirectory(prefix).toFile()
}
