package com.example.comiclab.core.store

import com.example.comiclab.ebook.ReaderFileDetector
import com.example.comiclab.core.nas.NasCachedArchiveStore
import com.example.comiclab.core.settings.ComicLabProgressFileVersion
import com.example.comiclab.ui.privacy.PrivacyAccessGuard
import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

object FavoriteComicStore {

    data class Item(
        val file: File,
        val addedAt: Long,
        val fileSize: Long,
        val modifiedAt: Long
    )

    enum class RecordResult {
        ADDED,
        ALREADY_EXISTS,
        LIMIT_REACHED,
        INVALID,
        STORAGE_ERROR
    }

    internal fun registerChangeListener(
        context: Context,
        listener: SharedPreferences.OnSharedPreferenceChangeListener
    ) {
        prefs(context).registerOnSharedPreferenceChangeListener(listener)
    }

    internal fun unregisterChangeListener(
        context: Context,
        listener: SharedPreferences.OnSharedPreferenceChangeListener
    ) {
        prefs(context).unregisterOnSharedPreferenceChangeListener(listener)
    }

    @Synchronized
    fun record(context: Context, file: File): RecordResult {
        if (!file.isFile || !ReaderFileDetector.isSupported(file)) {
            return RecordResult.INVALID
        }

        val path = file.absolutePath
        val storedItems = readStoredItems(context) ?: return RecordResult.STORAGE_ERROR
        if (storedItems.any { it.path == path }) {
            return RecordResult.ALREADY_EXISTS
        }

        if (storedItems.size >= MAX_FAVORITE_COMIC_COUNT) {
            return RecordResult.LIMIT_REACHED
        }

        val updatedItems = (
            storedItems + StoredItem(
                path = path,
                addedAt = System.currentTimeMillis(),
                fileSize = file.length(),
                modifiedAt = file.lastModified()
            )
            )
            .sortedBy { it.addedAt }

        saveStoredItems(context, updatedItems)
        return RecordResult.ADDED
    }

    /** 返回备份中与本地相符或本次新增的唯一路径数，保留原有收藏。 */
    fun merge(context: Context, items: Collection<Item>): Int {
        val importedItems = LinkedHashMap<String, StoredItem>()
        items.forEach { item ->
            val file = item.file
            if (!file.isFile || !ReaderFileDetector.isSupported(file)) {
                return@forEach
            }

            val path = file.absolutePath
            importedItems[path] = StoredItem(
                path = path,
                addedAt = item.addedAt.takeIf { it > 0L } ?: System.currentTimeMillis(),
                fileSize = item.fileSize.takeIf { it > 0L } ?: file.length(),
                modifiedAt = item.modifiedAt.takeIf { it > 0L } ?: file.lastModified()
            )
        }

        val sortedImports = importedItems.values.sortedBy { it.addedAt }
        return synchronized(this) {
            val storedItems = checkNotNull(readStoredItems(context)) {
                context.getString(com.example.comiclab.R.string.favorite_comics_read_failed)
            }
            val storedPaths = storedItems.mapTo(HashSet()) { it.path }
            val availableSlots = (MAX_FAVORITE_COMIC_COUNT - storedItems.size).coerceAtLeast(0)
            val additions = sortedImports.asSequence()
                .filterNot { it.path in storedPaths }
                .take(availableSlots)
                .toList()
            if (additions.isNotEmpty()) {
                saveStoredItems(context, (storedItems + additions).sortedBy { it.addedAt })
            }
            additions.size + storedPaths.count { it in importedItems }
        }
    }

    internal fun validateReadable(context: Context) {
        checkNotNull(readStoredItems(context)) { context.getString(com.example.comiclab.R.string.favorite_comics_read_failed) }
    }

    fun items(context: Context): List<Item> = itemsOrNull(context).orEmpty()

    internal fun itemsOrNull(context: Context, accept: ((File) -> Boolean)? = null): List<Item>? {
        val storedItems = readStoredItems(context) ?: return null
        if (accept != null && storedItems.size > MAX_FAVORITE_COMIC_COUNT) return null
        val visibleItems = storedItems.mapNotNull { storedItem ->
            val file = File(storedItem.path)
            if (accept != null && !accept(file)) return@mapNotNull null
            if (!ReaderFileDetector.isSupported(file) && !NasCachedArchiveStore.isMissingCacheFile(context, file)) {
                return@mapNotNull null
            }

            Item(
                file = file,
                addedAt = storedItem.addedAt,
                fileSize = storedItem.fileSize.takeIf { it > 0L } ?: file.length(),
                modifiedAt = storedItem.modifiedAt.takeIf { it > 0L } ?: file.lastModified()
            )
        }

        return visibleItems
            .sortedBy { it.addedAt }
            .take(MAX_FAVORITE_COMIC_COUNT)
    }

    @Synchronized
    internal fun removeOrdinaryItem(
        context: Context,
        target: PrivacyAccessGuard.OrdinaryBookRemovalTarget,
        expectedAddedAt: Long
    ): Boolean = removeOrdinaryItems(context, listOf(target to expectedAddedAt)).isNotEmpty()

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
        if (storedItems.size > MAX_FAVORITE_COMIC_COUNT) {
            return OrdinaryBatchRemovalResult.StorageReadFailed
        }
        if (requests.isEmpty()) return OrdinaryBatchRemovalResult.Completed(emptySet())
        val storedKeys = storedItems.mapTo(HashSet()) { it.path to it.addedAt }
        val removableKeys = HashSet<Pair<String, Long>>()
        for ((target, expectedAddedAt) in requests) {
            val key = target.file.absolutePath to expectedAddedAt
            if (key in storedKeys && PrivacyAccessGuard.verifyOrdinaryBookForRemoval(context, target)) {
                removableKeys.add(key)
            }
        }
        if (removableKeys.isEmpty()) return OrdinaryBatchRemovalResult.Completed(emptySet())
        val updatedItems = storedItems.filterNot { (it.path to it.addedAt) in removableKeys }
        if (updatedItems.isEmpty()) {
            clear(context)
        } else {
            saveStoredItems(context, updatedItems)
        }
        val verified = readStoredItems(context) ?: return OrdinaryBatchRemovalResult.VerificationFailed
        val remainingKeys = verified.mapTo(HashSet()) { it.path to it.addedAt }
        val removedKeys = removableKeys.filterNotTo(HashSet()) { it in remainingKeys }
        if (removedKeys.size < removableKeys.size) {
            return OrdinaryBatchRemovalResult.VerificationFailed
        }
        return OrdinaryBatchRemovalResult.Completed(removedKeys)
    }

    fun isFavorite(context: Context, file: File): Boolean {
        return file.isFile &&
            ReaderFileDetector.isSupported(file) &&
            storedFilePaths(context).contains(file.absolutePath)
    }

    internal fun storedFilePaths(context: Context): Set<String> =
        readStoredItems(context).orEmpty().mapTo(HashSet()) { it.path }

    internal fun favoriteState(context: Context, file: File): Boolean? =
        readStoredItems(context)?.any { it.path == file.absolutePath }

    fun favoriteFilePaths(context: Context): Set<String> {
        return items(context)
            .map { it.file.absolutePath }
            .toSet()
    }

    @Synchronized
    fun clear(context: Context) {
        prefs(context).edit()
            .remove(KEY_FAVORITE_COMICS)
            .apply()
    }

    @Synchronized
    fun remove(context: Context, file: File) {
        val path = file.absolutePath
        removeMatching(context) { it == path }
    }

    @Synchronized
    internal fun removeFiles(context: Context, paths: Set<String>) {
        if (paths.isNotEmpty()) removeMatching(context) { it in paths }
    }

    @Synchronized
    internal fun removeDirectory(context: Context, directory: File) {
        val path = directory.absolutePath
        removeMatching(context) { BookcaseFolderPaths.isPathInDirectory(it, path) }
    }

    private fun removeMatching(context: Context, matches: (String) -> Boolean) {
        val updatedItems = (readStoredItems(context) ?: return)
            .filterNot { matches(it.path) }

        if (updatedItems.isEmpty()) {
            clear(context)
        } else {
            saveStoredItems(context, updatedItems)
        }
    }

    @Synchronized
    fun moveDirectory(context: Context, oldDirectory: File, newDirectory: File): Boolean =
        moveMatching(context, newDirectory) { BookcaseFolderPaths.remapPath(it, oldDirectory.absolutePath, newDirectory.absolutePath) }

    @Synchronized
    internal fun moveFile(context: Context, oldFile: File, newFile: File): Boolean =
        moveMatching(context, newFile) { if (it == oldFile.absolutePath) newFile.absolutePath else it }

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
            if (current == null || movedItem.addedAt < current.addedAt) {
                movedItems[movedPath] = movedItem
            }
        }

        if (changed) saveStoredItems(context, movedItems.values.sortedBy { it.addedAt })
        return true
    }

    private fun readStoredItems(context: Context): List<StoredItem>? =
        readStoredCollection(context, PREFS_NAME, KEY_FAVORITE_COMICS) { obj ->
            StoredItem(
                path = obj.storedPath(),
                addedAt = obj.optLong(FIELD_ADDED_AT, 0L),
                fileSize = obj.optLong(FIELD_FILE_SIZE, 0L),
                modifiedAt = obj.optLong(FIELD_MODIFIED_AT, 0L)
            )
        }

    private fun saveStoredItems(context: Context, items: List<StoredItem>) {
        val array = JSONArray()
        items.take(MAX_FAVORITE_COMIC_COUNT).forEach { item ->
            array.put(
                JSONObject()
                    .put(FIELD_PATH, item.path)
                    .put(FIELD_ADDED_AT, item.addedAt)
                    .put(FIELD_FILE_SIZE, item.fileSize)
                    .put(FIELD_MODIFIED_AT, item.modifiedAt)
            )
        }

        prefs(context).edit()
            .putString(KEY_FAVORITE_COMICS, array.toString())
            .apply()
    }

    private fun prefs(context: Context) =
        PrefsGateway.open(context, PREFS_NAME)

    private data class StoredItem(
        val path: String,
        val addedAt: Long,
        val fileSize: Long,
        val modifiedAt: Long
    )

    private const val PREFS_NAME = "favorite_comic_prefs"
    private const val KEY_FAVORITE_COMICS = "favorite_comics"
    private const val FIELD_PATH = "path"
    private const val FIELD_ADDED_AT = "addedAt"
    private const val FIELD_FILE_SIZE = "fileSize"
    private const val FIELD_MODIFIED_AT = "modifiedAt"
    private const val MAX_FAVORITE_COMIC_COUNT = 100
}
