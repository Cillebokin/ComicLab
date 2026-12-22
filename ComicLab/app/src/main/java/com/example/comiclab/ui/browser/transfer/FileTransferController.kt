package com.example.comiclab.ui.browser.transfer

import com.example.comiclab.core.transfer.DirectoryTransferOperations
import com.example.comiclab.core.transfer.FileTransferOperations
import java.io.File

/** Owns the pending transfer and the paste-in-progress state for the browser. */
class FileTransferController {
    @Volatile
    var pendingTransfer: PendingFileTransfer? = null
        private set

    var isTransferInProgress: Boolean = false
        private set

    fun isPendingTransferSource(file: File): Boolean {
        val transfer = pendingTransfer ?: return false
        val source = File(transfer.sourcePath)
        return if (transfer.isDirectory) {
            isSamePathOrDescendant(file, source)
        } else {
            normalizedPath(file) == normalizedPath(source)
        }
    }

    fun containsPendingTransferSource(directory: File): Boolean {
        val transfer = pendingTransfer ?: return false
        val source = File(transfer.sourcePath)
        return isSamePathOrDescendant(source, directory) ||
            (transfer.isDirectory && isSamePathOrDescendant(directory, source))
    }

    private fun isSamePathOrDescendant(candidate: File, directory: File): Boolean {
        return normalizedPath(candidate).startsWith(normalizedPath(directory))
    }

    private fun normalizedPath(file: File) = runCatching { file.canonicalFile.toPath() }
        .getOrElse { file.absoluteFile.toPath().normalize() }

    fun begin(transfer: PendingFileTransfer): Boolean {
        if (pendingTransfer != null || isTransferInProgress) return false
        pendingTransfer = transfer
        return true
    }

    fun restore(transfer: PendingFileTransfer, sourceExists: Boolean): Boolean {
        if (!sourceExists || pendingTransfer != null || isTransferInProgress) return false
        pendingTransfer = transfer
        return true
    }

    fun startPaste(transfer: PendingFileTransfer): Boolean {
        if (pendingTransfer != transfer || isTransferInProgress) return false
        isTransferInProgress = true
        return true
    }

    internal fun finishPaste(
        transfer: PendingFileTransfer,
        result: FileTransferOperations.Result
    ): Boolean = finishPaste(
        transfer,
        completed = result == FileTransferOperations.Result.SUCCESS ||
            result == FileTransferOperations.Result.COPIED_SOURCE_RETAINED
    )

    internal fun finishPaste(
        transfer: PendingFileTransfer,
        result: DirectoryTransferOperations.Result
    ): Boolean = finishPaste(
        transfer,
        completed = result == DirectoryTransferOperations.Result.SUCCESS ||
            result == DirectoryTransferOperations.Result.COPIED_SOURCE_RETAINED
    )

    private fun finishPaste(transfer: PendingFileTransfer, completed: Boolean): Boolean {
        if (pendingTransfer != transfer || !isTransferInProgress) return false
        isTransferInProgress = false
        if (completed) pendingTransfer = null
        return true
    }

    fun exit(): Boolean {
        if (isTransferInProgress) return false
        pendingTransfer = null
        return true
    }
}

internal object FileTransferMetadataUpdatePolicy {
    fun applyFileCut(
        updateFavorites: () -> Unit,
        updateReadingHistory: () -> Unit,
        updateReaderProgress: () -> Unit = {},
        updateEbookProgress: () -> Unit = {}
    ): Boolean = applyUpdates(updateEbookProgress, updateFavorites, updateReadingHistory, updateReaderProgress)

    fun applyDirectoryCut(
        updateFavoritePaths: () -> Unit,
        updateFavoriteComics: () -> Unit,
        updateReadingHistory: () -> Unit,
        updateBookcasePaths: () -> Unit,
        updateReaderProgress: () -> Unit = {},
        updateEbookProgress: () -> Unit = {}
    ): Boolean = applyUpdates(
        updateEbookProgress,
        updateFavoritePaths,
        updateFavoriteComics,
        updateReadingHistory,
        updateBookcasePaths,
        updateReaderProgress
    )

    private fun applyUpdates(vararg updates: () -> Unit): Boolean {
        var allSucceeded = true
        updates.forEach { update ->
            if (runCatching(update).isFailure) allSucceeded = false
        }
        return allSucceeded
    }
}
