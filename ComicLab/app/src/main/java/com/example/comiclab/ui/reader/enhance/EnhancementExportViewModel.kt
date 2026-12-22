package com.example.comiclab.ui.reader.enhance

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.MutableLiveData
import com.example.comiclab.R
import com.example.comiclab.core.diagnostics.ReaderFailureLog
import com.example.comiclab.core.reader.ExportDocumentJournal
import com.example.comiclab.core.reader.ReaderDerivationPrivacy
import com.example.comiclab.core.reader.enhance.ArchiveSuperResolution
import com.example.comiclab.core.reader.enhance.EnhancementRuntime
import java.io.File
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

internal data class EnhancementExportState(val percent: Int = -1, val page: Int = 0,
    val total: Int = 0, val pagePercent: Int = 0, val done: Boolean = false,
    val failed: Boolean = false, val busy: Boolean = false, val cancelled: Boolean = false,
    val issueMessage: Int? = null)

internal class EnhancementExportViewModel(application: Application) : AndroidViewModel(application) {
    val state = MutableLiveData(EnhancementExportState())
    val cancelled = AtomicBoolean()
    var target: Uri? = null
        private set
    var started = false
        private set
    private var ownedImage: File? = null
    private val app = application

    fun ownImage(file: File) { ownedImage = file }

    fun start(source: File, destination: Uri, book: Boolean, scale: Int = 2,
        destinationName: String = if (book) "${source.nameWithoutExtension}_HD.cbz" else source.name,
        original: File? = if (book) source else null,
        sourcePath: String? = ReaderDerivationPrivacy.ordinaryPath(app, original)) {
        if (started) return
        started = true
        target = destination
        if (!ReaderDerivationPrivacy.allows(app, original, sourcePath)) {
            ReaderDerivationPrivacy.abandonRejectedDestination(app, destination)
            ownedImage?.delete()
            state.value = EnhancementExportState(failed = true, issueMessage = R.string.privacy_operation_denied)
            return
        }
        val pending = ExportDocumentJournal(app).reserve(destination, destinationName, sourcePath)
        if (pending == null) {
            ownedImage?.delete()
            state.value = EnhancementExportState(failed = true, issueMessage = R.string.reader_export_tracking_failed)
            return
        }
        if (book && !EnhancementRuntime.busy.compareAndSet(false, true)) {
            EnhancementRuntime.io.execute { pending.abandon() }
            state.value = EnhancementExportState(failed = true, busy = true)
            return
        }
        state.value = EnhancementExportState(percent = 0)
        val failureLog = ReaderFailureLog(app, original, sourcePath)
        val executor = if (book) EnhancementRuntime.worker else EnhancementRuntime.io
        executor.execute {
            var directory: File? = null
            var success = false
            var writing = false
            fun checkCurrent() {
                if (cancelled.get()) throw CancellationException()
                ReaderDerivationPrivacy.check(app, original, sourcePath)
            }
            try {
                checkCurrent()
                val result = if (book) {
                    directory = File(app.cacheDir, "archive-enhancement/${UUID.randomUUID()}").apply { check(mkdirs()) }
                    var last = EnhancementExportState()
                    ArchiveSuperResolution.enhance(app, source, directory!!, cancelled, scale = scale) { page, total, pagePercent ->
                        checkCurrent()
                        val update = EnhancementExportState(
                            percent = (((page - 1L) * 100 + pagePercent) * 95 / (total * 100L)).toInt(),
                            page = page, total = total, pagePercent = pagePercent)
                        if (update != last) { state.postValue(update); last = update }
                    }
                } else source
                checkCurrent()
                // Document-provider errors can contain destination paths or filenames.
                failureLog.protect()
                pending.openOutput().use { output ->
                    writing = true
                    result.inputStream().buffered().use { input ->
                        val buffer = ByteArray(256 * 1024)
                        var written = 0L
                        var last = -1
                        while (true) {
                            checkCurrent()
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                            written += count
                            val percent = if (book) 95 + (written * 4 / result.length().coerceAtLeast(1)).toInt()
                                else (written * 99 / result.length().coerceAtLeast(1)).toInt()
                            if (percent != last) { state.postValue(EnhancementExportState(percent)); last = percent }
                        }
                        output.flush()
                    }
                }
                checkCurrent()
                success = true
                pending.complete()
                state.postValue(EnhancementExportState(percent = 100, done = true))
            } catch (_: CancellationException) {
                state.postValue(EnhancementExportState(cancelled = true))
            } catch (failure: Exception) {
                failureLog.error("EnhancementExport", "Export failed", failure)
                state.postValue(EnhancementExportState(failed = true))
            } catch (failure: LinkageError) {
                failureLog.error("EnhancementExport", "Native runtime unavailable", failure)
                state.postValue(EnhancementExportState(failed = true))
            } catch (failure: OutOfMemoryError) {
                failureLog.error("EnhancementExport", "Export memory exhausted", failure)
                state.postValue(EnhancementExportState(failed = true))
            } finally {
                if (!success) {
                    if (!writing && !ReaderDerivationPrivacy.allows(app, original, sourcePath)) pending.abandonIfEmpty()
                    else pending.abandon()
                }
                directory?.deleteRecursively()
                ownedImage?.delete()
                if (book) EnhancementRuntime.busy.set(false)
            }
        }
    }

    override fun onCleared() {
        cancelled.set(true)
        if (!started) ownedImage?.delete()
    }
}
