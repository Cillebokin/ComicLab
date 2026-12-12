package com.example.comiclab.ui.reader.conversion

import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import com.example.comiclab.R
import com.example.comiclab.core.archive.ComicConversionTarget
import com.example.comiclab.core.reader.ExportDocumentJournal
import com.example.comiclab.core.reader.enhance.EnhancementRuntime
import java.io.File
import java.io.FileNotFoundException
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowContentResolver

private val TEST_PDF = "%PDF-1.4\nfixture\n%%EOF".toByteArray()

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], shadows = [TestPdfDocument::class, TestPdfPage::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ComicFormatConversionOutputTest {
    @get:Rule val files = TemporaryFolder()
    private val app = RuntimeEnvironment.getApplication()
    private var uri = Uri.parse("content://com.android.providers.downloads.documents/document/msf%3A123")
    private val model = ComicFormatConversionViewModel(app)
    private lateinit var source: File
    private lateinit var target: File
    private var failOpen = false
    private var readOnly = false
    private var writeOnly = false
    private var denyRead = false
    private var unknownSize = false
    private var errorClosed = false
    private var trackClose = false
    private var opens = 0
    private var reportedSize: Long? = null
    private var onOpened: () -> Unit = {}

    @Before fun setUp() {
        source = files.newFile("source.cbz")
        ZipOutputStream(source.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("page.png"))
            val image = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
            try {
                check(image.compress(Bitmap.CompressFormat.PNG, 100, zip))
            } finally { image.recycle() }
        }
        target = files.newFile("existing.pdf").apply { writeText("existing document") }
        val provider = object : ContentProvider() {
            override fun onCreate() = true
            override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
                opens++
                if (writeOnly && mode == "rw") throw UnsupportedOperationException("only wt")
                if (denyRead && mode == "rw") throw SecurityException("no read permission")
                if (failOpen) throw FileNotFoundException("fixture rejected open")
                val flags = if (readOnly) ParcelFileDescriptor.MODE_READ_ONLY else ParcelFileDescriptor.parseMode(mode)
                val descriptor = ParcelFileDescriptor.open(target, flags)
                onOpened()
                if (!trackClose) return descriptor
                return object : ParcelFileDescriptor(descriptor) {
                    private var closed = false
                    override fun close() {
                        closed = true
                        descriptor.close()
                    }
                    override fun closeWithError(msg: String) {
                        errorClosed = !closed
                        close()
                    }
                }
            }
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) =
                if (target.delete()) 1 else 0
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                selectionArgs: Array<out String>?, sortOrder: String?) =
                MatrixCursor(arrayOf(OpenableColumns.SIZE)).apply {
                    addRow(arrayOf(if (unknownSize) null else reportedSize ?: target.length()))
                }
            override fun getType(uri: Uri) = "application/pdf"
            override fun insert(uri: Uri, values: ContentValues?): Uri? = null
            override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
        }
        provider.attachInfo(app, ProviderInfo().apply { authority = uri.authority })
        ShadowContentResolver.registerProviderInternal(uri.authority!!, provider)
    }

    private fun useStagingProvider(size: Long?) {
        uri = Uri.parse("content://conversion.staging/document/output")
        val stage = files.newFile("stage.pdf")
        val provider = object : ContentProvider() {
            override fun onCreate() = true
            override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
                opens++
                onOpened()
                val flags = if (readOnly) ParcelFileDescriptor.MODE_READ_ONLY else ParcelFileDescriptor.parseMode(mode)
                return ParcelFileDescriptor.open(stage, flags, Handler(Looper.getMainLooper())) { error ->
                    if (error == null) target.writeBytes(stage.readBytes())
                }
            }
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                selectionArgs: Array<out String>?, sortOrder: String?) =
                MatrixCursor(arrayOf(OpenableColumns.SIZE)).apply { addRow(arrayOf(size)) }
            override fun getType(uri: Uri) = "application/pdf"
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = error("delete")
            override fun insert(uri: Uri, values: ContentValues?): Uri? = null
            override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
        }
        provider.attachInfo(app, ProviderInfo().apply { authority = uri.authority })
        ShadowContentResolver.registerProviderInternal(uri.authority!!, provider)
    }

    @Test fun stagingWithUnknownSizeCannotPublishOverExistingFile() {
        useStagingProvider(null)
        convert()
        assertEquals(0, opens)
        assertTrue(model.state.value!!.failed)
    }

    @Test fun cancelledStagingCannotPublishEmptyFileOverSource() {
        target = source
        useStagingProvider(0)
        onOpened = { model.cancelled.set(true) }
        convert()
        assertEquals(0, opens)
        assertTrue(model.state.value!!.failed)
    }

    @Test fun failedStagingCannotPublishOverExistingFile() {
        useStagingProvider(0)
        readOnly = true
        convert()
        assertEquals(0, opens)
        assertTrue(model.state.value!!.failed)
    }

    @Test fun writeOnlyProviderShowsLocationHintWithoutTruncatingFallback() {
        target = files.newFile("write-only.pdf")
        writeOnly = true
        convert()
        assertEquals(1, opens)
        assertTrue(model.state.value!!.failed)
        assertEquals(R.string.comic_conversion_unsupported_destination, model.state.value!!.issueMessage)
    }

    @Test fun missingReadPermissionAlsoShowsLocationHintWithoutRetry() {
        target = files.newFile("write-permission-only.pdf")
        denyRead = true
        convert()
        assertEquals(1, opens)
        assertTrue(model.state.value!!.failed)
        assertEquals(R.string.comic_conversion_unsupported_destination, model.state.value!!.issueMessage)
    }

    @Test fun unknownDocumentSizeStopsBeforeOpeningEvenForSystemProvider() {
        unknownSize = true
        convert()
        assertEquals(0, opens)
        assertTrue(model.state.value!!.failed)
        assertEquals(R.string.comic_conversion_unsupported_destination, model.state.value!!.issueMessage)
    }

    // 在转换循环检查源文件时注入外部写入，精确覆盖描述符检查后、首次写入前和写完后的窗口。
    private fun interfereWithOutput(afterFirstWrite: Boolean) {
        target = files.newFile("concurrent.pdf")
        var injected = false
        source = object : File(source.path) {
            override fun getCanonicalPath(): String {
                if (!injected && opens > 0 && (!afterFirstWrite || target.length() > 0L)) {
                    target.appendText("other writer")
                    injected = true
                }
                return super.getCanonicalPath()
            }
        }
        convert(expectUnchanged = false)
        assertTrue(injected)
        assertArrayEquals((if (afterFirstWrite) TEST_PDF else byteArrayOf()) + "other writer".toByteArray(), target.readBytes())
        assertTrue(model.state.value!!.failed)
        assertFalse(model.state.value!!.done)
    }

    @Test fun detectsOtherWriterBeforeFirstByte() = interfereWithOutput(false)

    @Test fun rejectsExtraBytesBeforeReportingSuccess() = interfereWithOutput(true)

    @Test fun cancellationSignalsFailureBeforeNormalClose() {
        target = files.newFile("cancel.pdf")
        trackClose = true
        onOpened = { model.cancelled.set(true) }
        convert()
        assertTrue(model.state.value!!.cancelled)
        assertTrue(errorClosed)
    }

    @Test fun writeErrorSignalsFailureBeforeNormalClose() {
        target = files.newFile("failure.pdf")
        readOnly = true
        trackClose = true
        convert()
        assertTrue(model.state.value!!.failed)
        assertTrue(ExportDocumentJournal(app).interruptedExports().single().writing)
        assertTrue(errorClosed)
    }

    @Test fun destinationReferringToSourceKeepsOriginalBytes() {
        target = source
        reportedSize = 0
        convert()
        assertEquals(1, opens)
        assertTrue(model.state.value!!.failed)
    }

    @Test fun existingDestinationIsNotOverwritten() {
        convert()
        assertEquals(0, opens)
        assertTrue(model.state.value!!.failed)
        assertTrue(ExportDocumentJournal(app).interruptedExports().isEmpty())
    }

    @Test fun staleEmptyMetadataDoesNotAllowOverwriteOrDeletion() {
        reportedSize = 0
        convert()
        assertTrue(model.state.value!!.failed)
        assertFalse(ExportDocumentJournal(app).interruptedExports().single().writing)
    }

    @Test fun invalidSourceIsNotDeletedWhenItIsAlsoTheDestination() {
        source.writeText("corrupt")
        target = source
        convert()
        assertTrue(model.state.value!!.failed)
        assertEquals(0, opens)
    }

    @Test fun cancellationBeforeWritingDoesNotDeleteExistingDestination() {
        convert(cancelBeforeStart = true)
        assertTrue(model.state.value!!.cancelled)
        assertEquals(0, opens)
    }

    @Test fun cancelledAfterOpeningDoesNotDeleteReassignedUri() {
        val empty = files.newFile("pending.pdf")
        val existing = target
        val bytes = existing.readBytes()
        target = empty
        onOpened = {
            target = existing
            model.cancelled.set(true)
        }
        convert(expectUnchanged = false)
        assertTrue(model.state.value!!.cancelled)
        assertArrayEquals(bytes, existing.readBytes())
        assertArrayEquals(byteArrayOf(), empty.readBytes())
    }

    @Test fun rejectedPickerResultCannotDeleteSourceWithStaleEmptyMetadata() {
        target = source
        reportedSize = 0
        val original = source.readBytes()
        model.start(source, uri, ComicConversionTarget.PDF, sourcePath = null)
        EnhancementRuntime.io.submit {}.get(10, TimeUnit.SECONDS)
        assertTrue(model.state.value!!.failed)
        assertEquals(0, opens)
        assertArrayEquals(original, source.readBytes())
    }

    @Test fun busyConversionLeavesExistingDestinationAlone() {
        val existing = target.readBytes()
        assertTrue(EnhancementRuntime.busy.compareAndSet(false, true))
        try {
            model.start(source, uri, ComicConversionTarget.PDF)
            EnhancementRuntime.io.submit {}.get(10, TimeUnit.SECONDS)
            assertTrue(model.state.value!!.busy)
            assertTrue(EnhancementRuntime.busy.get())
            assertEquals(0, opens)
            assertArrayEquals(existing, target.readBytes())
        } finally {
            EnhancementRuntime.busy.set(false)
        }
    }

    @Test fun openFailureDoesNotDeleteExistingDestination() {
        failOpen = true
        reportedSize = 0
        convert()
        assertEquals(1, opens)
        assertTrue(model.state.value!!.failed)
    }

    @Test fun unwritableDestinationKeepsExistingBytes() {
        readOnly = true
        reportedSize = 0
        convert()
        assertEquals(1, opens)
        assertTrue(model.state.value!!.failed)
    }

    @Test fun writeFailurePreservesEmptyTargetAndRecordsInterruptedWrite() {
        target = files.newFile("readonly.pdf")
        readOnly = true
        convert()
        assertEquals(1, opens)
        assertTrue(model.state.value!!.failed)
        assertTrue(ExportDocumentJournal(app).interruptedExports().single().writing)
    }

    @Test fun emptyDestinationReceivesPdf() {
        target = files.newFile("new.pdf")
        convert(expectUnchanged = false)
        assertTrue(model.state.value!!.done)
        assertEquals(1, opens)
        assertArrayEquals(TEST_PDF, target.readBytes())
        assertTrue(ExportDocumentJournal(app).interruptedExports().isEmpty())
    }

    @Test
    @Config(shadows = [TestPdfRenderer::class, TestRenderedPage::class])
    fun emptyDestinationReceivesReadableCbz() {
        source = files.newFile("source.pdf").apply { writeBytes(TEST_PDF) }
        target = files.newFile("new.cbz")
        convert(expectUnchanged = false, format = ComicConversionTarget.CBZ)
        assertTrue(model.state.value!!.done)
        ZipFile(target).use { zip ->
            assertEquals(1, zip.size())
            val page = zip.getInputStream(zip.getEntry("000001.png")).use { BitmapFactory.decodeStream(it) }
            assertTrue(page != null && page.width > 0 && page.height > 0)
            page?.recycle()
        }
        assertTrue(ExportDocumentJournal(app).interruptedExports().isEmpty())
    }

    private fun convert(cancelBeforeStart: Boolean = false, expectUnchanged: Boolean = true,
        format: ComicConversionTarget = ComicConversionTarget.PDF) {
        val original = source.readBytes()
        val existing = target.readBytes()
        val gate = CountDownLatch(1)
        if (cancelBeforeStart) EnhancementRuntime.io.execute { check(gate.await(10, TimeUnit.SECONDS)) }
        try {
            model.start(source, uri, format)
            if (cancelBeforeStart) model.cancelled.set(true)
        } finally { gate.countDown() }
        EnhancementRuntime.io.submit {}.get(20, TimeUnit.SECONDS)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(EnhancementRuntime.busy.get())
        assertTrue("source deleted", source.isFile)
        assertArrayEquals("source modified", original, source.readBytes())
        if (expectUnchanged) {
            assertTrue("existing target deleted", target.isFile)
            assertArrayEquals("existing target modified", existing, target.readBytes())
        }
    }
}

// Robolectric 没有 PDF 原生编码器，仅替代编码，保留真实的转换流程和目标文件 I/O。
@Implements(PdfDocument::class)
class TestPdfDocument {
    @Implementation fun __constructor__() = Unit
    @Implementation fun startPage(info: PdfDocument.PageInfo): PdfDocument.Page =
        Shadow.newInstanceOf(PdfDocument.Page::class.java)
    @Implementation fun finishPage(page: PdfDocument.Page) = Unit
    @Implementation fun writeTo(stream: OutputStream) = stream.write(TEST_PDF)
    @Implementation fun close() = Unit
}

@Implements(PdfDocument.Page::class)
class TestPdfPage {
    @Implementation fun getCanvas() = Canvas()
}

// 仅替代 PDF 渲染。PNG 编码、CBZ 打包和重新读取均使用真实实现。
@Implements(PdfRenderer::class)
class TestPdfRenderer {
    @Implementation fun __constructor__(input: ParcelFileDescriptor) = Unit
    @Implementation fun getPageCount() = 1
    @Implementation fun openPage(index: Int): PdfRenderer.Page = Shadow.newInstanceOf(PdfRenderer.Page::class.java)
    @Implementation fun close() = Unit
}

@Implements(PdfRenderer.Page::class)
class TestRenderedPage {
    @Implementation fun getWidth() = 32
    @Implementation fun getHeight() = 48
    @Implementation fun render(bitmap: Bitmap, clip: Rect?, transform: Matrix?, mode: Int) = Unit
    @Implementation fun close() = Unit
}
