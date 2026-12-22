package com.example.comiclab.core.reader

import android.app.Activity
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Looper
import android.provider.OpenableColumns
import com.example.comiclab.R
import com.example.comiclab.core.archive.ComicConversionTarget
import com.example.comiclab.core.reader.enhance.EnhancementRuntime
import com.example.comiclab.core.reader.translation.ArchiveTranslation
import com.example.comiclab.core.reader.translation.TranslationSettings
import com.example.comiclab.core.store.PrivacyStore
import com.example.comiclab.ui.reader.conversion.ComicFormatConversionViewModel
import com.example.comiclab.ui.reader.enhance.EnhancementExportViewModel
import com.example.comiclab.ui.reader.enhance.EnhancementExportActivity
import com.example.comiclab.ui.reader.manga.PageEnhancementDialog
import com.example.comiclab.ui.privacy.PrivacySessionManager
import com.example.comiclab.ui.reader.translation.ArchiveTranslationExportViewModel
import com.example.comiclab.ui.reader.translation.PageTranslationActivity
import androidx.lifecycle.ViewModelProvider
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ReaderDerivationPrivacyTest {
    @get:Rule val storage = TemporaryFolder()

    @After fun resetSession() {
        PrivacySessionManager.lock()
        PrivacySessionManager.consumePendingNormalRestorePath()
    }

    @Test fun privatePageTranslationActivityRejectsTheSourceBeforePreview() {
        val app = RuntimeEnvironment.getApplication()
        val archive = storage.newFile("hidden.cbz")
        assertTrue(PrivacyStore.addPrivacyDirectory(app, archive.parentFile!!))
        val intent = Intent(app, PageTranslationActivity::class.java)
            .putExtra("archive", archive.absolutePath).putExtra("entry", "page.png")
        Robolectric.buildActivity(PageTranslationActivity::class.java, intent).setup().use {
            assertTrue(it.get().isFinishing)
        }
    }

    @Test fun blockedExportCallbacksDeleteOnlyConfirmedEmptyDestinations() {
        val app = RuntimeEnvironment.getApplication()
        val archive = storage.newFile("hidden.cbz")
        assertTrue(PrivacyStore.addPrivacyDirectory(app, archive.parentFile!!))
        val deleted = mutableListOf<String>()
        val authority = "derivation.fixture"
        ShadowContentResolver.registerProviderInternal(authority, object : ContentProvider() {
            override fun onCreate() = true
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
                deleted.add(uri.toString())
                return 1
            }
            override fun insert(uri: Uri, values: ContentValues?): Uri? = null
            override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
            override fun getType(uri: Uri): String? = null
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                selectionArgs: Array<out String>?, sortOrder: String?): Cursor =
                MatrixCursor(arrayOf(OpenableColumns.SIZE)).apply {
                    addRow(arrayOf(when (uri.lastPathSegment) {
                        "existing" -> 2048L
                        "unknown" -> null
                        else -> 0L
                    }))
                }
        })
        val translation = ArchiveTranslationExportViewModel(app)
        val conversion = ComicFormatConversionViewModel(app)
        val enhancement = EnhancementExportViewModel(app)
        try {
            translation.start(archive, Uri.parse("content://$authority/document/empty1"), "zh")
            conversion.start(archive, Uri.parse("content://$authority/document/empty2"), ComicConversionTarget.PDF)
            enhancement.start(archive, Uri.parse("content://$authority/document/existing"), book = true)
            ReaderDerivationPrivacy.abandonRejectedDestination(app, Uri.parse("content://$authority/document/unknown"))
            assertEquals(R.string.privacy_operation_denied, translation.state.value?.issueMessage)
            assertEquals(R.string.privacy_operation_denied, conversion.state.value?.issueMessage)
            assertEquals(R.string.privacy_operation_denied, enhancement.state.value?.issueMessage)
            EnhancementRuntime.io.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(listOf("content://$authority/document/empty1"), deleted)
            // 转换不能仅凭提供方上报的零长度删除选择器返回的文件。
            assertEquals(setOf("content://$authority/document/empty2",
                "content://$authority/document/existing", "content://$authority/document/unknown"),
                ExportDocumentJournal(app).interruptedExports().map { it.uri }.toSet())
        } finally {
            translation.cancelled.set(true)
            conversion.cancelled.set(true)
            enhancement.cancelled.set(true)
            EnhancementRuntime.worker.submit {}.get(5, TimeUnit.SECONDS)
            EnhancementRuntime.io.submit {}.get(5, TimeUnit.SECONDS)
        }
    }

    @Test fun privateArchiveIsRejectedBeforeTranslationRequests() {
        val app = RuntimeEnvironment.getApplication()
        val source = storage.newFile("hidden.cbz")
        assertTrue(PrivacyStore.addPrivacyDirectory(app, source.parentFile!!))
        val destination = storage.newFolder("translation-task")
        var requests = 0
        assertThrows(CancellationException::class.java) {
            ArchiveTranslation.translate(app, source, destination, AtomicBoolean(), "English",
                TranslationSettings("https://fixture.invalid", "fixture", "fixture"),
                translate = { _, _, _, _ -> requests++; emptyList() }) { _, _, _, _, _, _ -> }
        }
        assertEquals(0, requests)
        assertTrue(destination.list().orEmpty().isEmpty())
    }

    @Test fun lateImagePickerResultRevalidatesOriginalAndDoesNotWrite() {
        verifyImagePickerResult(markSourcePrivate = true)
    }

    @Test fun ordinaryImagePickerResultKeepsExistingExportBehavior() {
        verifyImagePickerResult(markSourcePrivate = false)
    }

    @Test fun conversionFailureRedactsSourceMarkedDuringWork() = verifyConversionFailureLog(markSourcePrivate = true)

    @Test fun ordinaryConversionFailureRetainsExceptionDetails() = verifyConversionFailureLog(markSourcePrivate = false)

    @Test fun archiveEnhancementFailureRedactsSourceMarkedDuringWork() {
        val app = RuntimeEnvironment.getApplication()
        val source = archiveFailingWhenOpened(markSourcePrivate = true, ::LinkageError)
        val model = EnhancementExportViewModel(app)
        model.start(source, Uri.parse("content://derivation-log.fixture/document/book"), book = true)
        awaitWorker(EnhancementRuntime.worker)

        assertTrue(model.state.value?.failed == true)
        assertFailureLog("EnhancementExport", source, "java.lang.LinkageError", redacted = true)
    }

    @Test fun pageEnhancementFailureRedactsSourceMarkedDuringWork() {
        val source = archiveFailingWhenOpened(markSourcePrivate = true, ::OutOfMemoryError)
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val dialog = checkNotNull(PageEnhancementDialog.open(controller.get(), source, "page.png", 1) {})
            try {
                awaitWorker(EnhancementRuntime.worker)
                assertFailureLog("PageEnhancement", source, "java.lang.OutOfMemoryError", redacted = true)
            } finally {
                dialog.close()
                shadowOf(Looper.getMainLooper()).idle()
            }
        }
    }

    @Test fun enhancedImageExportFailureRedactsTheOriginalArchivePath() {
        val app = RuntimeEnvironment.getApplication()
        val source = File(storage.newFolder("private shelf"), "private comic.cbz").apply { writeText("fixture") }
        val image = storage.newFile("staged-image.png").apply { writeText("fixture") }
        val destination = Uri.parse("content://derivation-log.fixture/document/image")
        shadowOf(app.contentResolver).registerOutputStreamSupplier(destination) {
            check(PrivacyStore.addPrivacyDirectory(app, source.parentFile!!))
            throw IllegalStateException("Cannot export ${source.path}")
        }
        val model = EnhancementExportViewModel(app).apply { ownImage(image) }
        model.start(image, destination, book = false, original = source)
        awaitWorker(EnhancementRuntime.io)

        assertTrue(model.state.value?.failed == true)
        assertFalse(image.exists())
        assertFailureLog("EnhancementExport", source, "java.lang.IllegalStateException", redacted = true)
    }

    @Test fun ordinaryImageExportRedactsThePrivateDestinationWhenOpeningFails() {
        val app = RuntimeEnvironment.getApplication()
        val source = storage.newFile("ordinary.cbz")
        val image = storage.newFile("enhanced.png")
        val target = File(storage.newFolder("private destination"), "private image.png")
        assertTrue(PrivacyStore.addPrivacyDirectory(app, target.parentFile!!))
        val destination = Uri.parse("content://derivation-log.fixture/document/private-image")
        shadowOf(app.contentResolver).registerOutputStreamSupplier(destination) {
            throw IOException("Could not open ${target.path}")
        }
        val model = EnhancementExportViewModel(app)
        model.start(image, destination, book = false, original = source)
        awaitWorker(EnhancementRuntime.io)

        assertTrue(model.state.value?.failed == true)
        assertFailureLog("EnhancementExport", target, "java.io.IOException", redacted = true)
    }

    @Test fun ordinaryImageExportRedactsThePrivateDestinationWhenClosingFails() {
        val app = RuntimeEnvironment.getApplication()
        val source = storage.newFile("ordinary.cbz")
        val image = storage.newFile("enhanced.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val target = File(storage.newFolder("private destination"), "private image.png")
        assertTrue(PrivacyStore.addPrivacyDirectory(app, target.parentFile!!))
        val destination = Uri.parse("content://derivation-log.fixture/document/private-image")
        val output = object : ByteArrayOutputStream() {
            override fun close() { throw IOException("Could not finish ${target.name}") }
        }
        shadowOf(app.contentResolver).registerOutputStreamSupplier(destination) { output }
        val model = EnhancementExportViewModel(app)
        model.start(image, destination, book = false, original = source)
        awaitWorker(EnhancementRuntime.io)

        assertArrayEquals(image.readBytes(), output.toByteArray())
        assertTrue(model.state.value?.failed == true)
        assertFailureLog("EnhancementExport", target, "java.io.IOException", redacted = true)
    }

    private fun verifyConversionFailureLog(markSourcePrivate: Boolean) {
        val app = RuntimeEnvironment.getApplication()
        val source = archiveFailingWhenOpened(markSourcePrivate, ::IOException)
        val model = ComicFormatConversionViewModel(app)
        model.start(source, Uri.parse("content://derivation-log.fixture/document/conversion"), ComicConversionTarget.PDF)
        awaitWorker(EnhancementRuntime.io)

        assertTrue(model.state.value?.failed == true)
        assertFailureLog("ComicFormatConversion", source, "java.io.IOException", redacted = markSourcePrivate)
    }

    private fun archiveFailingWhenOpened(markSourcePrivate: Boolean, failure: (String) -> Throwable): File {
        val shelf = storage.newFolder("fixture shelf")
        val archive = File(shelf, "fixture comic.cbz").apply { writeText("fixture") }
        return object : File(archive.path) {
            override fun isFile(): Boolean {
                // Derivation access checks stat the plain canonical File. This runs when the worker opens the archive.
                if (markSourcePrivate) check(PrivacyStore.addPrivacyDirectory(RuntimeEnvironment.getApplication(), shelf))
                throw failure("Cannot open ${archive.path}")
            }
        }
    }

    private fun awaitWorker(executor: ExecutorService) {
        executor.submit {}.get(5, TimeUnit.SECONDS)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun assertFailureLog(tag: String, source: File, exceptionType: String, redacted: Boolean) {
        val messages = failureLogText(tag)
        assertTrue(messages, messages.contains(exceptionType))
        if (redacted) {
            assertFalse(messages, messages.contains(source.name))
            assertFalse(messages, messages.contains(source.parentFile!!.name))
        } else {
            assertTrue(messages, messages.contains(source.path))
        }
    }

    private fun failureLogText(tag: String): String = ShadowLog.getLogsForTag(tag).joinToString("\n") {
        "${it.msg}\n${it.throwable?.stackTraceToString().orEmpty()}"
    }

    private fun verifyImagePickerResult(markSourcePrivate: Boolean) {
        val app = RuntimeEnvironment.getApplication()
        val shelf = storage.newFolder("shelf")
        val archive = File(shelf, "book.cbz").apply { writeText("fixture") }
        val staging = File(app.cacheDir, "enhancement-exports").apply { mkdirs() }
        val pixels = byteArrayOf(1, 2, 3)
        val image = File(staging, "page.png").apply { writeBytes(pixels) }
        val authority = if (markSourcePrivate) "blocked-image-picker.fixture" else "ordinary-image-picker.fixture"
        val destination = Uri.parse("content://$authority/document/page")
        val written = ByteArrayOutputStream()
        val opens = AtomicInteger()
        val deletes = AtomicInteger()
        ShadowContentResolver.registerProviderInternal(authority, object : ContentProvider() {
            override fun onCreate() = true
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
                deletes.incrementAndGet()
                return 1
            }
            override fun insert(uri: Uri, values: ContentValues?): Uri? = null
            override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
            override fun getType(uri: Uri): String? = null
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                selectionArgs: Array<out String>?, sortOrder: String?): Cursor =
                MatrixCursor(arrayOf(OpenableColumns.SIZE)).apply { addRow(arrayOf(0L)) }
        })
        shadowOf(app.contentResolver).registerOutputStreamSupplier(destination) { opens.incrementAndGet(); written }
        val launch = Robolectric.buildActivity(Activity::class.java).setup().use {
            val activity = it.get()
            EnhancementExportActivity.launchImage(activity, image, "page.png", archive, archive.canonicalPath)
            checkNotNull(shadowOf(activity).nextStartedActivity)
        }

        Robolectric.buildActivity(EnhancementExportActivity::class.java, launch).setup().use { controller ->
            val activity = controller.get()
            val shadow = shadowOf(activity)
            val model = ViewModelProvider(activity)[EnhancementExportViewModel::class.java]
            val picker = checkNotNull(shadow.nextStartedActivityForResult)
            assertEquals(Intent.ACTION_CREATE_DOCUMENT, picker.intent.action)
            if (markSourcePrivate) {
                assertTrue(PrivacyStore.addPrivacyDirectory(app, shelf))
                assertEquals(null, ReaderDerivationPrivacy.ordinaryPath(activity, archive))
            }
            PrivacySessionManager.lock()
            assertEquals(0, opens.get())
            assertTrue(image.isFile)
            assertEquals(archive.absolutePath, activity.intent.getStringExtra("enhancement_original_source"))
            shadow.receiveResult(picker.intent, Activity.RESULT_OK, Intent().setData(destination))
            shadowOf(Looper.getMainLooper()).idle()
            EnhancementRuntime.io.submit {}.get(5, TimeUnit.SECONDS)
            shadowOf(Looper.getMainLooper()).idle()

            if (markSourcePrivate) {
                assertEquals(R.string.privacy_operation_denied, model.state.value?.issueMessage)
                assertEquals(0, opens.get())
                assertEquals(1, deletes.get())
                assertTrue(written.toByteArray().isEmpty())
            } else {
                assertEquals(1, opens.get())
                assertEquals(0, deletes.get())
                assertArrayEquals(pixels, written.toByteArray())
            }
            assertFalse(image.exists())
            assertTrue(archive.isFile)
            assertTrue(ExportDocumentJournal(app).interruptedExports().isEmpty())
        }
    }
}
