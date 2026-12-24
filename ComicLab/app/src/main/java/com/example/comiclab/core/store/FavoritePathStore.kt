package com.example.comiclab.core.store

import android.content.Context
import android.content.SharedPreferences
import com.example.comiclab.ui.privacy.PrivacyAccessGuard
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

object FavoritePathStore {

    data class Item(
        val directory: File,
        val addedAt: Long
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
    fun record(context: Context, directory: File): RecordResult {
        if (!directory.isDirectory) {
            return RecordResult.INVALID
        }

        val path = directory.absolutePath
        val storedItems = readStoredItems(context) ?: return RecordResult.STORAGE_ERROR
        if (storedItems.any { it.path == path }) {
            return RecordResult.ALREADY_EXISTS
        }

        if (storedItems.size >= MAX_FAVORITE_PATH_COUNT) {
            return RecordResult.LIMIT_REACHED
        }

        val updatedItems = (storedItems + StoredItem(path, System.currentTimeMillis()))
            .sortedBy { it.addedAt }

        saveStoredItems(context, updatedItems)
        return RecordResult.ADDED
    }

    /** 返回备份中与本地相符或本次新增的唯一路径数，保留原有收藏。 */
    fun merge(context: Context, items: Collection<Item>): Int {
        val importedItems = LinkedHashMap<String, StoredItem>()
        items.forEach { item ->
            val directory = item.directory
            if (!directory.isDirectory) {
                return@forEach
            }

            val path = directory.absolutePath
            importedItems[path] = StoredItem(
                path = path,
                addedAt = item.addedAt.takeIf { it > 0L } ?: System.currentTimeMillis()
            )
        }

        val sortedImports = importedItems.values.sortedBy { it.addedAt }
        return synchronized(this) {
            val storedItems = checkNotNull(readStoredItems(context)) {
                context.getString(com.example.comiclab.R.string.favorite_paths_read_failed)
            }
            val storedPaths = storedItems.mapTo(HashSet()) { it.path }
            val availableSlots = (MAX_FAVORITE_PATH_COUNT - storedItems.size).coerceAtLeast(0)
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
        checkNotNull(readStoredItems(context)) { context.getString(com.example.comiclab.R.string.favorite_paths_read_failed) }
    }

    fun items(context: Context): List<Item> = itemsOrNull(context).orEmpty()

    internal fun itemsOrNull(context: Context, accept: ((File) -> Boolean)? = null): List<Item>? {
        val storedItems = readStoredItems(context) ?: return null
        if (accept != null && storedItems.size > MAX_FAVORITE_PATH_COUNT) return null
        val visibleItems = storedItems.mapNotNull { storedItem ->
            val directory = File(storedItem.path)
            if (accept != null && !accept(directory)) return@mapNotNull null
            if (!directory.isDirectory) {
                return@mapNotNull null
            }

            Item(
                directory = directory,
                addedAt = storedItem.addedAt
            )
        }

        return visibleItems
            .sortedBy { it.addedAt }
            .take(MAX_FAVORITE_PATH_COUNT)
    }

    @Synchronized
    internal fun removeOrdinaryItem(
        context: Context,
        target: PrivacyAccessGuard.OrdinaryDirectoryRemovalTarget,
        expectedAddedAt: Long
    ): Boolean = removeOrdinaryItems(context, listOf(target to expectedAddedAt)).isNotEmpty()

    @Synchronized
    internal fun removeOrdinaryItems(
        context: Context,
        requests: Collection<Pair<PrivacyAccessGuard.OrdinaryDirectoryRemovalTarget, Long>>
    ): Set<Pair<String, Long>> =
        (removeOrdinaryItemsDetailed(context, requests) as? OrdinaryBatchRemovalResult.Completed)
            ?.removedKeys
            .orEmpty()

    @Synchronized
    internal fun removeOrdinaryItemsDetailed(
        context: Context,
        requests: Collection<Pair<PrivacyAccessGuard.OrdinaryDirectoryRemovalTarget, Long>>
    ): OrdinaryBatchRemovalResult {
        val storedItems = readStoredItems(context) ?: return OrdinaryBatchRemovalResult.StorageReadFailed
        if (storedItems.size > MAX_FAVORITE_PATH_COUNT) {
            return OrdinaryBatchRemovalResult.StorageReadFailed
        }
        if (requests.isEmpty()) return OrdinaryBatchRemovalResult.Completed(emptySet())
        val storedKeys = storedItems.mapTo(HashSet()) { it.path to it.addedAt }
        val removableKeys = HashSet<Pair<String, Long>>()
        for ((target, expectedAddedAt) in requests) {
            val key = target.directory.absolutePath to expectedAddedAt
            if (key in storedKeys && PrivacyAccessGuard.verifyOrdinaryDirectoryForRemoval(context, target)) {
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

    fun isFavorite(context: Context, directory: File): Boolean {
        return directory.isDirectory &&
            storedDirectoryPaths(context).contains(directory.absolutePath)
    }

    internal fun storedDirectoryPaths(context: Context): Set<String> =
        readStoredItems(context).orEmpty().mapTo(HashSet()) { it.path }

    fun favoriteDirectoryPaths(context: Context): Set<String> {
        return items(context)
            .map { it.directory.absolutePath }
            .toSet()
    }

    @Synchronized
    fun clear(context: Context) {
        prefs(context).edit()
            .remove(KEY_FAVORITE_PATHS)
            .apply()
    }

    @Synchronized
    fun remove(context: Context, directory: File) {
        val path = directory.absolutePath
        removeMatching(context) { it == path }
    }

    @Synchronized
    internal fun removeDirectories(context: Context, paths: Set<String>) {
        if (paths.isNotEmpty()) removeMatching(context) { it in paths }
    }

    @Synchronized
    internal fun removeAbsentDirectories(context: Context, directories: Set<File>) {
        if (directories.isEmpty()) return
        val paths = directories.mapTo(mutableSetOf()) { it.absolutePath }
        removeMatching(context) { it in paths && Files.notExists(File(it).toPath(), NOFOLLOW_LINKS) }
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
    fun moveDirectory(context: Context, oldDirectory: File, newDirectory: File): Boolean {
        val storedItems = readStoredItems(context) ?: return false
        val oldPath = oldDirectory.absolutePath
        val newPath = newDirectory.absolutePath
        val movedItems = LinkedHashMap<String, StoredItem>()
        storedItems.forEach { item ->
            val movedPath = BookcaseFolderPaths.remapPath(item.path, oldPath, newPath)
            val movedItem = item.copy(path = movedPath)
            val current = movedItems[movedPath]
            if (current == null || movedItem.addedAt < current.addedAt) {
                movedItems[movedPath] = movedItem
            }
        }

        if (movedItems.isEmpty()) {
            clear(context)
        } else {
            saveStoredItems(context, movedItems.values.sortedBy { it.addedAt })
        }
        return true
    }

    private fun readStoredItems(context: Context): List<StoredItem>? =
        readStoredCollection(context, PREFS_NAME, KEY_FAVORITE_PATHS) { obj ->
            StoredItem(
                path = obj.storedPath(),
                addedAt = obj.optLong(FIELD_ADDED_AT, 0L)
            )
        }

    private fun saveStoredItems(context: Context, items: List<StoredItem>) {
        val array = JSONArray()
        items.take(MAX_FAVORITE_PATH_COUNT).forEach { item ->
            array.put(
                JSONObject()
                    .put(FIELD_PATH, item.path)
                    .put(FIELD_ADDED_AT, item.addedAt)
            )
        }

        prefs(context).edit()
            .putString(KEY_FAVORITE_PATHS, array.toString())
            .apply()
    }

    private fun prefs(context: Context) =
        PrefsGateway.open(context, PREFS_NAME)

    private data class StoredItem(
        val path: String,
        val addedAt: Long
    )

    private const val PREFS_NAME = "favorite_path_prefs"
    private const val KEY_FAVORITE_PATHS = "favorite_paths"
    private const val FIELD_PATH = "path"
    private const val FIELD_ADDED_AT = "addedAt"
    private const val MAX_FAVORITE_PATH_COUNT = 100
}
