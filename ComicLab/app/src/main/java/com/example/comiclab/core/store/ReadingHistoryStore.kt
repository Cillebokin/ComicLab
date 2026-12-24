package com.example.comiclab.core.store

import android.content.Context
import com.example.comiclab.core.nas.NasCachedArchiveStore
import com.example.comiclab.core.settings.ComicLabProgressFileVersion
import com.example.comiclab.ebook.ReaderFileDetector
import com.example.comiclab.ui.privacy.PrivacyAccessGuard
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

object ReadingHistoryStore {

    data class Item(
        val file: File,
        val lastReadAt: Long,
        val fileSize: Long,
        val modifiedAt: Long
    )

    @Synchronized
    fun record(context: Context, file: File) {
        if (!ReaderFileDetector.isSupported(file)) {
            return
        }

        val storedItems = readStoredItems(context) ?: return

        val path = file.absolutePath
        val updatedItems = mutableListOf(
            StoredItem(
                path = path,
                lastReadAt = System.currentTimeMillis(),
                fileSize = file.length(),
                modifiedAt = file.lastModified()
            )
        )
        storedItems
            .asSequence()
            .filterNot { it.path == path }
            .take(MAX_HISTORY_COUNT - 1)
            .forEach { updatedItems.add(it) }

        saveStoredItems(context, updatedItems, storedItems)
    }

    /** 仅统计被采用且留在最终窗口中的导入记录，同路径计一次。 */
    @Synchronized
    fun merge(context: Context, items: Collection<Item>): Int {
        val storedItems = checkNotNull(readStoredItems(context)) { context.getString(com.example.comiclab.R.string.reading_history_read_failed) }
        val mergedItems = LinkedHashMap<String, StoredItem>()
        storedItems.forEach { item ->
            mergedItems[item.path] = item
        }

        val importedPaths = mutableSetOf<String>()
        items.forEach { item ->
            val file = item.file
            if (!file.isFile || !ReaderFileDetector.isSupported(file)) {
                return@forEach
            }

            val path = file.absolutePath
            val importedItem = StoredItem(
                path = path,
                lastReadAt = item.lastReadAt.takeIf { it > 0L } ?: System.currentTimeMillis(),
                fileSize = item.fileSize.takeIf { it > 0L } ?: file.length(),
                modifiedAt = item.modifiedAt.takeIf { it > 0L } ?: file.lastModified()
            )
            val currentItem = mergedItems[path]
            if (currentItem == null || importedItem.lastReadAt >= currentItem.lastReadAt) {
                mergedItems[path] = importedItem
                importedPaths.add(path)
            }
        }

        val retainedItems = mergedItems.values.sortedByDescending { it.lastReadAt }.take(MAX_HISTORY_COUNT)
        saveStoredItems(context, retainedItems, storedItems)
        return retainedItems.count { it.path in importedPaths }
    }

    internal fun validateReadable(context: Context) {
        checkNotNull(readStoredItems(context)) { context.getString(com.example.comiclab.R.string.reading_history_read_failed) }
    }

    fun items(context: Context): List<Item> = itemsOrNull(context).orEmpty()

    internal fun itemsOrNull(context: Context, accept: ((File) -> Boolean)? = null): List<Item>? {
        val storedItems = readStoredItems(context) ?: return null
        if (accept != null && storedItems.size > MAX_HISTORY_COUNT) return null
        val visibleItems = storedItems.mapNotNull { storedItem ->
            val file = File(storedItem.path)
            if (accept != null && !accept(file)) return@mapNotNull null
            if (!ReaderFileDetector.isSupported(file) && !NasCachedArchiveStore.isMissingCacheFile(context, file)) {
                return@mapNotNull null
            }

            Item(
                file = file,
                lastReadAt = storedItem.lastReadAt,
                fileSize = storedItem.fileSize.takeIf { it > 0L } ?: file.length(),
                modifiedAt = storedItem.modifiedAt.takeIf { it > 0L } ?: file.lastModified()
            )
        }

        return visibleItems
    }

    @Synchronized
    internal fun removeOrdinaryItem(
        context: Context,
        target: PrivacyAccessGuard.OrdinaryBookRemovalTarget,
        expectedLastReadAt: Long
    ): Boolean = removeOrdinaryItems(context, listOf(target to expectedLastReadAt)).isNotEmpty()

    @Synchronized
    internal fun removeOrdinaryItems(
        context: Context,
        requests: Collection<Pair<PrivacyAccessGuard.OrdinaryBookRemovalTarget, Long>>
    ): Set<Pair<String, Long>> =
        (removeOrdinaryItemsDetailed(context, requests) as? OrdinaryBatchRemovalResult.Completed)
            ?.removedKeys
            .orEmpty()

    @Synchronized
    internal fun removeOrdinaryItemsDetailed(
        context: Context,
        requests: Collection<Pair<PrivacyAccessGuard.OrdinaryBookRemovalTarget, Long>>
    ): OrdinaryBatchRemovalResult {
        val storedItems = readStoredItems(context) ?: return OrdinaryBatchRemovalResult.StorageReadFailed
        if (storedItems.size > MAX_HISTORY_COUNT) {
            return OrdinaryBatchRemovalResult.StorageReadFailed
        }
        if (requests.isEmpty()) return OrdinaryBatchRemovalResult.Completed(emptySet())
        val storedKeys = storedItems.mapTo(HashSet()) { it.path to it.lastReadAt }
        val removableKeys = HashSet<Pair<String, Long>>()
        for ((target, expectedLastReadAt) in requests) {
            val key = target.file.absolutePath to expectedLastReadAt
            if (key in storedKeys && PrivacyAccessGuard.verifyOrdinaryBookForRemoval(context, target)) {
                removableKeys.add(key)
            }
        }
        if (removableKeys.isEmpty()) return OrdinaryBatchRemovalResult.Completed(emptySet())
        val updatedItems = storedItems.filterNot { (it.path to it.lastReadAt) in removableKeys }
        saveStoredItems(context, updatedItems, storedItems)
        val verified = readStoredItems(context) ?: return OrdinaryBatchRemovalResult.VerificationFailed
        val remainingKeys = verified.mapTo(HashSet()) { it.path to it.lastReadAt }
        val removedKeys = removableKeys.filterNotTo(HashSet()) { it in remainingKeys }
        if (removedKeys.size < removableKeys.size) {
            return OrdinaryBatchRemovalResult.VerificationFailed
        }
        return OrdinaryBatchRemovalResult.Completed(removedKeys)
    }

    @Synchronized
    fun clear(context: Context) {
        saveStoredItems(context, emptyList(), readStoredItems(context).orEmpty())
    }

    fun remove(context: Context, file: File) {
        removeFiles(context, setOf(file.absolutePath))
    }

    @Synchronized
    internal fun removeFiles(context: Context, paths: Set<String>) {
        if (paths.isEmpty()) return
        val storedItems = readStoredItems(context) ?: return
        val updatedItems = storedItems.filterNot { it.path in paths }
        saveStoredItems(context, updatedItems, storedItems)
    }

    @Synchronized
    internal fun removeDirectory(context: Context, directory: File) {
        val storedItems = readStoredItems(context) ?: return
        val path = directory.absolutePath
        val removedItems = mutableListOf<StoredItem>()
        val updatedItems = storedItems.filter { item ->
            val inDirectory = BookcaseFolderPaths.isPathInDirectory(item.path, path)
            if (inDirectory) removedItems += item
            !inDirectory
        }
        if (removedItems.isNotEmpty()) {
            saveStoredItems(context, updatedItems)
            removedItems.forEach { item ->
                EbookProgressStore.removeForFileIdentity(context, File(item.path), item.fileSize, item.modifiedAt)
            }
        }
    }

    /**
     * 重命名单个文件后迁移历史记录。路径完全匹配时 remapPath 返回新路径，
     * 冲突时保留阅读时间较新的记录（决策 D3）。
     */
    fun moveFile(context: Context, oldFile: File, newFile: File): Boolean =
        moveMatching(context, newFile) { if (it == oldFile.absolutePath) newFile.absolutePath else it }

    fun moveDirectory(context: Context, oldDirectory: File, newDirectory: File): Boolean =
        moveMatching(context, newDirectory) { BookcaseFolderPaths.remapPath(it, oldDirectory.absolutePath, newDirectory.absolutePath) }

    @Synchronized
    private fun moveMatching(context: Context, target: File, remapPath: (String) -> String): Boolean {
        val storedItems = readStoredItems(context) ?: return false
        val targetPath = target.absolutePath
        val movedItems = LinkedHashMap<String, StoredItem>()
        var changed = false
        storedItems.forEach { item ->
            val movedPath = remapPath(item.path)
            // 目标路径的旧记录也可能胜出，文件信息以移动后的实际文件为准。
            val version = if (BookcaseFolderPaths.isPathInDirectory(movedPath, targetPath)) {
                ComicLabProgressFileVersion.read(File(movedPath))
            } else null
            val movedItem = item.copy(
                path = movedPath,
                fileSize = version?.fileSize ?: item.fileSize,
                modifiedAt = version?.modifiedAt ?: item.modifiedAt
            )
            if (movedItem != item) changed = true
            val current = movedItems[movedPath]
            if (current == null || movedItem.lastReadAt > current.lastReadAt) {
                movedItems[movedPath] = movedItem
            }
        }

        if (changed) saveStoredItems(context, movedItems.values.sortedByDescending { it.lastReadAt })
        return true
    }

    private fun readStoredItems(context: Context): List<StoredItem>? =
        readStoredCollection(context, PREFS_NAME, KEY_READING_HISTORY) { obj ->
            StoredItem(
                path = obj.storedPath(),
                lastReadAt = obj.optLong(FIELD_LAST_READ_AT, 0L),
                fileSize = obj.optLong(FIELD_FILE_SIZE, 0L),
                modifiedAt = obj.optLong(FIELD_MODIFIED_AT, 0L)
            )
        }

    private fun saveStoredItems(
        context: Context,
        items: List<StoredItem>,
        previousItems: List<StoredItem> = emptyList()
    ) {
        val retained = items.take(MAX_HISTORY_COUNT)
        if (previousItems.isNotEmpty()) {
            val retainedPaths = retained.mapTo(mutableSetOf()) { it.path }
            // Legacy ebook progress must keep its path before the history entry disappears.
            previousItems.filterNot { it.path in retainedPaths }.forEach { item ->
                EbookProgressStore.rememberLegacyPath(context, File(item.path), item.fileSize, item.modifiedAt)
            }
        }

        if (retained.isEmpty()) {
            prefs(context).edit().remove(KEY_READING_HISTORY).apply()
            return
        }
        val array = JSONArray()
        retained.forEach { item ->
            array.put(
                JSONObject()
                    .put(FIELD_PATH, item.path)
                    .put(FIELD_LAST_READ_AT, item.lastReadAt)
                    .put(FIELD_FILE_SIZE, item.fileSize)
                    .put(FIELD_MODIFIED_AT, item.modifiedAt)
            )
        }

        prefs(context).edit()
            .putString(KEY_READING_HISTORY, array.toString())
            .apply()
    }

    private fun prefs(context: Context) =
        PrefsGateway.open(context, PREFS_NAME)

    private data class StoredItem(
        val path: String,
        val lastReadAt: Long,
        val fileSize: Long,
        val modifiedAt: Long
    )

    private const val PREFS_NAME = "reading_history_prefs"
    private const val KEY_READING_HISTORY = "reading_history"
    private const val FIELD_PATH = "path"
    private const val FIELD_LAST_READ_AT = "lastReadAt"
    private const val FIELD_FILE_SIZE = "fileSize"
    private const val FIELD_MODIFIED_AT = "modifiedAt"
    private const val MAX_HISTORY_COUNT = 100
}
