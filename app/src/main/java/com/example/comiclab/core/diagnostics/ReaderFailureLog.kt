package com.example.comiclab.core.diagnostics

import android.content.Context
import android.util.Log
import com.example.comiclab.core.store.PrivacyStore
import java.io.File

/** Keeps a reader's error details private even when its background work outlives the session. */
internal class ReaderFailureLog(context: Context?, private val source: File?) {
    private val app = context?.applicationContext
    private val sourcePath = source?.let(PrivacyStore::resolveCanonicalPath)
    @Volatile private var redact = !isOrdinarySource()

    fun warn(tag: String, summary: String, failure: Throwable?, ordinaryDetail: String? = null) =
        log(tag, summary, failure, ordinaryDetail, Log::w)

    fun error(tag: String, summary: String, failure: Throwable) = log(tag, summary, failure, null, Log::e)

    fun protect() {
        redact = true
    }

    private fun log(
        tag: String,
        summary: String,
        failure: Throwable?,
        ordinaryDetail: String?,
        emit: (String, String, Throwable?) -> Int
    ) {
        if (!redact && isOrdinarySource()) {
            val detail = if (ordinaryDetail == null) summary else "$summary $ordinaryDetail"
            val trace = failure?.let(Log::getStackTraceString).orEmpty()
            val text = if (trace.isEmpty()) detail else "$detail\n$trace"
            val emitted = PrivacyStore.withStableDirectoryMarks {
                if (redact || !isOrdinarySource()) return@withStableDirectoryMarks false
                // Keep marking ordered with the write without formatting the throwable under the store lock.
                emit(tag, text, null)
                true
            }
            if (emitted) return
        }
        redact = true
        val text = if (failure == null) summary else "$summary\n${DiagnosticPrivacy.redactedThrowableText(failure)}"
        emit(tag, text, null)
    }

    private fun isOrdinarySource(): Boolean {
        val file = source ?: return false
        val path = sourcePath ?: return false
        val context = app ?: return false
        return PrivacyStore.resolveCanonicalPath(file) == path && runCatching {
            !PrivacyStore.isCanonicalPathUnderPrivacyDirectory(context, path)
        }.getOrDefault(false)
    }

    companion object {
        val redacted = ReaderFailureLog(null, null)
    }
}
