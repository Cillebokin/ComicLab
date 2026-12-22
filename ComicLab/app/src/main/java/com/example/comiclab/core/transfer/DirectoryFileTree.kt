package com.example.comiclab.core.transfer

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.ArrayDeque

internal object DirectoryFileTree {

    data class Summary(
        val totalBytes: Long,
        val totalItems: Int
    )

    fun entryAccess(directory: File, allowLeafLinks: Boolean = false): (File) -> Boolean {
        val selected = directory.toPath().toAbsolutePath().normalize()
        val rootWasLink = Files.isSymbolicLink(selected)
        val approved = physicalEntry(selected, allowLeafLinks)
        return { entry ->
            val path = entry.toPath().toAbsolutePath().normalize()
            approved != null && path.startsWith(selected) &&
                (path != selected || Files.isSymbolicLink(path) == rootWasLink) &&
                physicalEntry(path, allowLeafLinks) == approved.resolve(selected.relativize(path))
        }
    }

    private fun physicalEntry(path: Path, allowLeafLinks: Boolean): Path? = runCatching {
        if (!Files.isSymbolicLink(path)) path.toRealPath()
        else if (allowLeafLinks) path.parent?.toRealPath()?.resolve(path.fileName)
        else null
    }.getOrNull()

    fun scan(
        directory: File,
        rejectSymbolicLinks: Boolean,
        canContinue: () -> Boolean = { true },
        canAccessEntry: (File) -> Boolean = entryAccess(directory, allowLeafLinks = !rejectSymbolicLinks),
        onProgress: (FileOperationProgress) -> Unit
    ): Summary {
        if (!directory.isDirectory &&
            (rejectSymbolicLinks || !Files.isSymbolicLink(directory.toPath()))
        ) {
            throw IOException("Source is not a readable directory")
        }

        val state = ScanState(onProgress)
        val pendingEntries = ArrayDeque<File>()
        pendingEntries.addLast(directory)
        while (pendingEntries.isNotEmpty()) {
            if (Thread.currentThread().isInterrupted || !canContinue()) {
                throw InterruptedException("Directory scan interrupted")
            }

            val entry = pendingEntries.removeLast()
            if (!canAccessEntry(entry)) throw IOException("Directory entry changed during scan")
            if (Files.isSymbolicLink(entry.toPath())) {
                if (rejectSymbolicLinks) {
                    throw IOException("Symbolic links are not supported")
                }
                state.recordItem(entry.name)
                continue
            }

            when {
                entry.isDirectory -> {
                    state.recordItem(entry.name)
                    if (!canAccessEntry(entry)) throw IOException("Directory entry changed during scan")
                    val children = entry.listFiles()
                        ?: throw IOException("Could not read directory")
                    children.forEach { child -> pendingEntries.addLast(child) }
                }

                entry.isFile -> state.recordItem(entry.name, entry.length().coerceAtLeast(0))
                rejectSymbolicLinks -> throw IOException("Unsupported source entry")
                else -> state.recordItem(entry.name)
            }
        }

        onProgress(
            FileOperationProgress(
                phase = FileOperationProgress.Phase.SCANNING,
                completedBytes = state.totalBytes,
                completedItems = state.totalItems,
                currentItemName = directory.name
            )
        )
        return Summary(state.totalBytes, state.totalItems)
    }

    fun deleteRecursively(
        directory: File,
        canContinue: () -> Boolean = { true },
        canAccessEntry: (File) -> Boolean = entryAccess(directory, allowLeafLinks = true),
        deleteOne: (File) -> Boolean = File::delete,
        onProgress: (FileOperationProgress) -> Unit = {}
    ): Boolean {
        if (!directory.isDirectory && !Files.isSymbolicLink(directory.toPath())) {
            return false
        }

        return runCatching {
            onProgress(
                FileOperationProgress(
                    phase = FileOperationProgress.Phase.SCANNING,
                    currentItemName = directory.name
                )
            )
            val summary = scan(
                directory = directory,
                rejectSymbolicLinks = false,
                canContinue = canContinue,
                canAccessEntry = canAccessEntry,
                onProgress = onProgress
            )
            deleteWithSummary(
                directory = directory,
                summary = summary,
                phase = FileOperationProgress.Phase.DELETING,
                canContinue = canContinue,
                canAccessEntry = canAccessEntry,
                deleteOne = deleteOne,
                onProgress = onProgress
            )
        }.getOrDefault(false)
    }

    private fun deleteWithSummary(
        directory: File,
        summary: Summary,
        phase: FileOperationProgress.Phase,
        canContinue: () -> Boolean,
        canAccessEntry: (File) -> Boolean,
        deleteOne: (File) -> Boolean,
        onProgress: (FileOperationProgress) -> Unit
    ): Boolean {
        return runCatching {
            val state = DeleteState(summary.totalItems, phase, onProgress)
            onProgress(
                FileOperationProgress(
                    phase = phase,
                    totalItems = summary.totalItems,
                    currentItemName = directory.name
                )
            )
            deleteEntry(directory, state, canContinue, canAccessEntry, deleteOne)
        }.getOrDefault(false)
    }

    private fun deleteEntry(
        entry: File,
        state: DeleteState,
        canContinue: () -> Boolean,
        canAccessEntry: (File) -> Boolean,
        deleteOne: (File) -> Boolean
    ): Boolean {
        val pendingEntries = ArrayDeque<PendingDeletion>()
        pendingEntries.addLast(PendingDeletion(entry, deleteAfterChildren = false))
        while (pendingEntries.isNotEmpty()) {
            if (Thread.currentThread().isInterrupted || !canContinue()) {
                throw InterruptedException("Directory deletion interrupted")
            }

            val pending = pendingEntries.removeLast()
            val current = pending.file
            if (!canAccessEntry(current)) return false
            // 删除时把符号链接当作叶子处理，避免递归触及链接目标
            if (!pending.deleteAfterChildren &&
                !Files.isSymbolicLink(current.toPath()) && current.isDirectory
            ) {
                val children = current.listFiles() ?: return false
                pendingEntries.addLast(PendingDeletion(current, deleteAfterChildren = true))
                children.forEach { child ->
                    pendingEntries.addLast(PendingDeletion(child, deleteAfterChildren = false))
                }
                continue
            }

            if (!deleteOne(current)) {
                return false
            }
            state.recordDeleted(current.name)
        }
        return true
    }

    private data class PendingDeletion(
        val file: File,
        val deleteAfterChildren: Boolean
    )

    private class ScanState(
        private val onProgress: (FileOperationProgress) -> Unit
    ) {
        var totalBytes = 0L
            private set
        var totalItems = 0
            private set

        fun recordItem(name: String, bytes: Long = 0) {
            totalItems++
            totalBytes += bytes
            if (totalItems % SCAN_PROGRESS_INTERVAL == 0) {
                onProgress(
                    FileOperationProgress(
                        phase = FileOperationProgress.Phase.SCANNING,
                        completedBytes = totalBytes,
                        completedItems = totalItems,
                        currentItemName = name
                    )
                )
            }
        }
    }

    private class DeleteState(
        private val totalItems: Int,
        private val phase: FileOperationProgress.Phase,
        private val onProgress: (FileOperationProgress) -> Unit
    ) {
        private var completedItems = 0

        fun recordDeleted(name: String) {
            completedItems++
            onProgress(
                FileOperationProgress(
                    phase = phase,
                    completedItems = completedItems,
                    totalItems = totalItems,
                    currentItemName = name
                )
            )
        }
    }

    private const val SCAN_PROGRESS_INTERVAL = 32
}
