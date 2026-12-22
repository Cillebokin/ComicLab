package com.example.comiclab.core.nas

import android.content.Context
import android.os.Environment
import android.util.Log
import com.example.comiclab.core.store.PrivacyStore
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.msfscc.fileinformation.FileAllInformation
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2CreateOptions
import com.hierynomus.mssmb2.SMB2ShareAccess
import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.EnumSet
import java.util.Locale
import java.util.UUID

internal object NasShareArchiveDownloader {
    private const val CACHE_DIRECTORY_NAME = "nas-comics"
    private const val FREE_SPACE_RESERVE_BYTES = 32L * 1024L * 1024L
    private const val BUFFER_SIZE_BYTES = 128 * 1024
    private const val PARTIAL_FILE_STALE_AGE_MS = 60L * 60L * 1000L

    class InsufficientStorageException(
        val requiredBytes: Long,
        val availableBytes: Long
    ) : IOException("Insufficient cache space")

    class DownloadCancelledException : IOException("NAS download cancelled")

    class RemoteVersionChangedException : IOException("NAS archive version changed")

    class LocalDownloadPathException : IOException("NAS download requires an ordinary local directory")

    private data class RemoteVersion(
        val size: Long,
        val modifiedAt: Long,
        val lastWriteTicks: Long,
        val changeTicks: Long,
        val fileIndex: Long
    )

    private fun FileAllInformation.remoteVersion() = RemoteVersion(
        standardInformation.endOfFile,
        basicInformation.lastWriteTime.toEpochMillis(),
        basicInformation.lastWriteTime.windowsTimeStamp,
        basicInformation.changeTime.windowsTimeStamp,
        internalInformation.indexNumber
    )

    data class CacheSummary(val fileCount: Int, val totalBytes: Long)

    data class CacheClearResult(
        val bytesFreed: Long,
        val bytesRemaining: Long,
        val filesRemaining: Int,
        val completed: Boolean
    )

    data class CachedArchive(val file: File, val sizeBytes: Long) {
        val name: String
            get() = file.name

        val cacheIdentity: String
            get() = file.parentFile?.name.orEmpty()
    }

    fun cacheDirectory(appCacheDirectory: File): File =
        File(appCacheDirectory, CACHE_DIRECTORY_NAME)

    fun cacheSummary(appCacheDirectory: File): CacheSummary {
        val root = checkedCacheRoot(appCacheDirectory)
        if (!root.exists()) return CacheSummary(0, 0L)

        var fileCount = 0
        var totalBytes = 0L
        root.walkTopDown()
            .filter { it.isFile && !it.name.endsWith(".part", ignoreCase = true) }
            .forEach { file ->
                fileCount++
                val fileBytes = file.length()
                totalBytes = if (fileBytes > Long.MAX_VALUE - totalBytes) {
                    Long.MAX_VALUE
                } else {
                    totalBytes + fileBytes
                }
            }
        return CacheSummary(fileCount, totalBytes)
    }

    fun cachedArchives(appCacheDirectory: File): List<CachedArchive> {
        val root = checkedCacheRoot(appCacheDirectory)
        if (!root.isDirectory) return emptyList()

        return root.walkTopDown()
            .filter { it.isFile && !it.name.endsWith(".part", ignoreCase = true) }
            .map { CachedArchive(it, it.length()) }
            .sortedWith(
                compareBy<CachedArchive> { it.name.lowercase(Locale.ROOT) }
                    .thenBy { it.name }
                    .thenBy { it.cacheIdentity }
            )
            .toList()
    }

    fun deleteCachedArchive(appCacheDirectory: File, archive: CachedArchive): Long {
        val canonicalRoot = checkedCacheRoot(appCacheDirectory)
        val file = archive.file.canonicalFile
        check(file.parentFile?.parentFile == canonicalRoot) {
            "NAS cache file resolves outside the cache directory"
        }
        require(!file.name.endsWith(".part", ignoreCase = true)) {
            "Cannot delete an incomplete NAS download as a cached archive"
        }
        if (!file.isFile) throw IOException("NAS cache file no longer exists")

        val bytesFreed = file.length()
        if (!file.delete()) throw IOException("Could not delete NAS cache file")
        file.parentFile?.takeIf { directory ->
            directory.isDirectory && directory.list()?.isEmpty() == true
        }?.delete()
        return bytesFreed
    }

    fun cleanupInterruptedPartialFiles(appCacheDirectory: File): Int {
        val root = checkedCacheRoot(appCacheDirectory)
        if (!root.isDirectory) return 0

        var removedFiles = 0
        var failedFiles = 0
        root.walkTopDown()
            .filter { it.isFile && it.name.endsWith(".part", ignoreCase = true) }
            .forEach { file ->
                if (file.delete() || !file.exists()) {
                    removedFiles++
                } else {
                    failedFiles++
                }
            }

        if (failedFiles > 0) {
            throw IOException("Could not remove $failedFiles interrupted NAS partial file(s)")
        }
        return removedFiles
    }

    fun clearCache(appCacheDirectory: File): CacheClearResult {
        val root = checkedCacheRoot(appCacheDirectory)
        val before = cacheSummary(appCacheDirectory)
        val deleted = !root.exists() || root.deleteRecursively()
        val after = cacheSummary(appCacheDirectory)
        return CacheClearResult(
            bytesFreed = (before.totalBytes - after.totalBytes).coerceAtLeast(0L),
            bytesRemaining = after.totalBytes,
            filesRemaining = after.fileCount,
            completed = deleted && after.fileCount == 0
        )
    }

    fun cacheFile(
        cacheRoot: File,
        profile: NasShareProfile,
        entry: NasDirectoryEntry
    ): File {
        require(!entry.isDirectory) { "Cannot cache a directory" }
        validateRemotePath(entry.relativePath)
        validateFileName(entry.name)

        val identity = listOf(
            profile.id,
            profile.host,
            profile.shareName,
            entry.relativePath,
            entry.sizeBytes.toString(),
            entry.modifiedAt.toString()
        ).joinToString("\u0000")
        val directoryName = MessageDigest.getInstance("SHA-256")
            .digest(identity.toByteArray(Charsets.UTF_8))
            .joinToString("") { byte -> "%02x".format(byte) }
        return File(File(cacheRoot, directoryName), entry.name)
    }

    fun resolveLocalDownloadDirectory(context: Context, relativePath: String): File {
        val normalizedPath = relativePath.trim().replace('\\', '/')
        if (normalizedPath.startsWith('/') || ':' in normalizedPath || '\u0000' in normalizedPath ||
            normalizedPath.split('/').any { it.isBlank() || it == "." || it == ".." }
        ) throw LocalDownloadPathException()

        val root = localStorageRoot(Environment.getExternalStorageDirectory())
        val directory = PrivacyStore.resolveCanonicalPath(File(root.toFile(), normalizedPath))?.let(::File)
            ?: throw LocalDownloadPathException()
        requireOrdinaryLocalPath(context, directory, root)
        if (generateSequence(directory) { it.parentFile }.takeWhile { it.toPath() != root }
                .any { Files.exists(it.toPath(), NOFOLLOW_LINKS) && !it.isDirectory }
        ) {
            throw LocalDownloadPathException()
        }
        return directory
    }

    private fun localStorageRoot(root: File): Path =
        PrivacyStore.resolveCanonicalPath(root)?.let { File(it).toPath() }
            ?.takeIf { Files.isDirectory(it) } ?: throw LocalDownloadPathException()

    fun requireOrdinaryLocalPath(
        context: Context,
        file: File,
        root: Path = localStorageRoot(Environment.getExternalStorageDirectory())
    ) {
        val canonical = PrivacyStore.resolveCanonicalPath(file) ?: throw LocalDownloadPathException()
        val path = File(canonical).toPath()
        if (path != file.toPath() || path == root || !path.startsWith(root) ||
            PrivacyStore.isCanonicalPathUnderPrivacyDirectory(context, canonical)
        ) throw LocalDownloadPathException()
    }

    fun <T> withOrdinaryLocalPath(
        context: Context,
        file: File,
        root: Path,
        action: () -> T
    ): T = PrivacyStore.withStableDirectoryMarks {
        requireOrdinaryLocalPath(context, file, root)
        action()
    }

    fun nonConflictingDestination(directory: File, fileName: String): File {
        validateFileName(fileName)
        val original = File(directory, fileName)
        if (!original.exists()) return original

        val extensionSeparator = fileName.lastIndexOf('.').takeIf { it > 0 }
        val baseName = if (extensionSeparator == null) {
            fileName
        } else {
            fileName.substring(0, extensionSeparator)
        }
        val extension = if (extensionSeparator == null) {
            ""
        } else {
            fileName.substring(extensionSeparator)
        }
        var suffix = 1
        while (suffix < Int.MAX_VALUE) {
            val candidate = File(directory, "$baseName ($suffix)$extension")
            if (!candidate.exists()) return candidate
            suffix++
        }
        throw IOException("Could not create a unique local download name")
    }

    fun checkAvailableSpace(directory: File, archiveSizeBytes: Long) {
        require(archiveSizeBytes > 0L) { "Invalid archive size" }
        if (!directory.isDirectory && !directory.mkdirs()) {
            throw IOException("Could not prepare NAS download directory")
        }
        ensureAvailableSpace(directory, archiveSizeBytes)
    }

    fun download(
        profile: NasShareProfile,
        password: String,
        entry: NasDirectoryEntry,
        destination: File,
        cancellation: NasDownloadCancellation,
        cleanupRoot: File?,
        replaceExisting: Boolean,
        publicParts: NasPublicDownloadPartJournal? = null,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit
    ): File {
        require(!entry.isDirectory) { "Cannot download a directory" }
        validateRemotePath(entry.relativePath)
        return writeDownload(
            destination, entry.sizeBytes, cancellation, cleanupRoot, replaceExisting, onProgress, publicParts
        ) { receive ->
            NasShareDirectoryBrowser.withDiskShare(profile, password, cancellation) { share ->
                val path = entry.relativePath.replace('/', '\\')
                share.openFile(
                    path,
                    EnumSet.of(AccessMask.GENERIC_READ),
                    EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL),
                    SMB2ShareAccess.ALL,
                    SMB2CreateDisposition.FILE_OPEN,
                    EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE)
                ).useNasResource(cancellation) { source ->
                    val initial = source.getFileInformation(FileAllInformation::class.java).remoteVersion()
                    if (initial.size != entry.sizeBytes || initial.modifiedAt != entry.modifiedAt) {
                        throw RemoteVersionChangedException()
                    }
                    source.inputStream.use { input ->
                        receive(initial.size, input) {
                            // Check the path as well as the open handle: a rename can replace the path
                            // while the reader still holds a valid handle to the previous file.
                            val currentHandle = source.getFileInformation(FileAllInformation::class.java).remoteVersion()
                            if (initial != currentHandle || initial != share.getFileInformation(path).remoteVersion()) {
                                throw RemoteVersionChangedException()
                            }
                        }
                    }
                }
            }
        }
    }

    internal fun writeDownload(
        destination: File,
        expectedSize: Long,
        cancellation: NasDownloadCancellation,
        cleanupRoot: File?,
        replaceExisting: Boolean,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
        publicParts: NasPublicDownloadPartJournal? = null,
        withInput: ((Long, InputStream, () -> Unit) -> Unit) -> Unit
    ): File = cancellation.run {
        val parent = destination.parentFile
            ?: throw IOException("NAS cache destination has no parent")
        publicParts?.requireOrdinaryDestination(destination)
        if (!parent.isDirectory && !parent.mkdirs()) {
            throw IOException("Could not prepare NAS download directory")
        }
        if (destination.exists() && !replaceExisting) {
            throw IOException("NAS download destination already exists")
        }
        cleanupRoot?.let(::cleanupPartialFiles)
        val temporary = File(parent, ".comiclab-nas-${UUID.randomUUID()}.part")
        var ready = false
        var staged = false
        var partLease: Closeable? = null
        try {
            cancellation.checkActive()
            withInput { totalBytes, input, verifyRemoteVersion ->
                if (totalBytes <= 0L) throw EOFException("NAS archive is empty")
                if (replaceExisting && destination.isFile && destination.length() == expectedSize && expectedSize > 0L) {
                    cancellation.beginPublication()
                    ready = true
                    return@withInput
                }
                ensureAvailableSpace(parent, totalBytes)
                onProgress(0L, totalBytes)
                var downloadedBytes = 0L
                if (publicParts != null) {
                    publicParts.requireOrdinaryDestination(destination)
                    partLease = publicParts.createPart(temporary)
                } else {
                    Files.createFile(temporary.toPath())
                }
                staged = true
                FileOutputStream(temporary).use { output ->
                    val buffer = ByteArray(BUFFER_SIZE_BYTES)
                    while (true) {
                        cancellation.checkActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (count == 0) continue
                        if (downloadedBytes > totalBytes - count) {
                            throw RemoteVersionChangedException()
                        }
                        cancellation.checkActive()
                        output.write(buffer, 0, count)
                        downloadedBytes += count
                        onProgress(downloadedBytes, totalBytes)
                    }
                    output.fd.sync()
                }
                if (downloadedBytes != totalBytes) {
                    throw RemoteVersionChangedException()
                }
                cancellation.checkActive()
                verifyRemoteVersion()
                cancellation.beginPublication()
                val movePart = {
                    if (replaceExisting) {
                        Files.move(temporary.toPath(), destination.toPath(),
                            StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                    } else {
                        Files.move(temporary.toPath(), destination.toPath())
                    }
                }
                if (publicParts == null) movePart()
                else publicParts.withOrdinaryDestination(destination, movePart)
                ready = true
            }
        } catch (exception: Exception) {
            if (!ready) throw exception
            Log.w(
                "ComicLabNAS",
                "SMB cleanup failed after NAS download was published (${exception.javaClass.simpleName})"
            )
        } finally {
            try {
                if (staged && !ready) temporary.delete()
            } finally {
                partLease?.close()
            }
        }
        check(ready)
        destination
    }

    fun cleanupPartialFiles(cacheRoot: File) {
        if (!cacheRoot.isDirectory) return
        val staleBefore = System.currentTimeMillis() - PARTIAL_FILE_STALE_AGE_MS
        cacheRoot.walkTopDown()
            .filter {
                it.isFile && isNasPartialFile(it) &&
                    it.lastModified() < staleBefore
            }
            .forEach(File::delete)
    }

    private fun ensureAvailableSpace(directory: File, archiveSizeBytes: Long) {
        val requiredBytes = if (archiveSizeBytes > Long.MAX_VALUE - FREE_SPACE_RESERVE_BYTES) {
            Long.MAX_VALUE
        } else {
            archiveSizeBytes + FREE_SPACE_RESERVE_BYTES
        }
        val availableBytes = directory.usableSpace
        if (availableBytes < requiredBytes) {
            throw InsufficientStorageException(requiredBytes, availableBytes)
        }
    }

    private fun checkedCacheRoot(appCacheDirectory: File): File {
        val canonicalAppCacheDirectory = appCacheDirectory.canonicalFile
        val canonicalRoot = cacheDirectory(canonicalAppCacheDirectory).canonicalFile
        check(canonicalRoot.parentFile == canonicalAppCacheDirectory) {
            "NAS cache directory resolves outside the app cache"
        }
        return canonicalRoot
    }

    private fun validateRemotePath(path: String) {
        val segments = path.split('/', '\\').filter(String::isNotBlank)
        require(segments.isNotEmpty()) { "NAS file path is empty" }
        require(segments.none { it == "." || it == ".." || it.contains(':') }) {
            "Invalid path inside the SMB share"
        }
    }

    private fun validateFileName(name: String) {
        require(name.isNotBlank() && name != "." && name != "..") {
            "Invalid NAS file name"
        }
        require(!name.contains('/') && !name.contains('\\') && '\u0000' !in name) {
            "Invalid NAS file name"
        }
    }

    private fun isNasPartialFile(file: File): Boolean =
        file.name.startsWith(".comiclab-nas-") && file.name.endsWith(".part", ignoreCase = true)

}
