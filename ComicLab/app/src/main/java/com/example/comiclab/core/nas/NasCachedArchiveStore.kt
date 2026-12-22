package com.example.comiclab.core.nas

import android.content.Context
import com.example.comiclab.core.archive.ArchiveFormatDetector
import com.example.comiclab.core.settings.ComicLabProgressFileVersion
import com.example.comiclab.core.store.PrefsGateway
import com.example.comiclab.core.store.PrivacyStore
import com.example.comiclab.core.store.ReaderProgressStore
import com.example.comiclab.ui.privacy.PrivacyAccessGuard
import java.io.File
import java.io.IOException
import org.json.JSONObject

internal data class NasArchiveSource(
    val shareId: String,
    val host: String,
    val shareName: String,
    val relativePath: String
) {
    fun matches(profile: NasShareProfile): Boolean =
        profile.id == shareId && profile.host == host && profile.shareName == shareName
}

/** Keeps the source of a versioned cache file outside the evictable cache. */
internal object NasCachedArchiveStore {
    private const val PREFS_NAME = "nas_cached_archive_sources"
    private val versionDirectory = Regex("[0-9a-f]{64}")
    private val timestampLock = Any()

    internal sealed interface OfflineTimestampResult {
        data class Ready(val version: ComicLabProgressFileVersion) : OfflineTimestampResult
        data object Cancelled : OfflineTimestampResult
        data object VersionChangedOrUnavailable : OfflineTimestampResult
        data class Failed(val cause: Throwable) : OfflineTimestampResult
    }

    fun isCacheFile(context: Context, file: File): Boolean {
        val directory = file.absoluteFile.parentFile ?: return false
        return directory.parentFile == NasShareArchiveDownloader.cacheDirectory(context.cacheDir).absoluteFile &&
            versionDirectory.matches(directory.name) &&
            ArchiveFormatDetector.isSupportedArchiveExtension(file.extension)
    }

    fun isMissingCacheFile(context: Context, file: File): Boolean =
        !file.exists() && isCacheFile(context, file)

    fun expectedProgressTimestamp(context: Context, file: File): Long? {
        if (!isCacheFile(context, file) || !file.isFile) return null
        return ReaderProgressStore.latestArchiveProgressTimestamp(context, file)
    }

    fun source(context: Context, file: File): NasArchiveSource? {
        if (!isCacheFile(context, file)) return null
        return runCatching {
            val value = PrefsGateway.open(context, PREFS_NAME).getString(file.absolutePath, null)
                ?: return null
            val json = JSONObject(value)
            NasArchiveSource(
                json.getString("shareId"),
                json.getString("host"),
                json.getString("shareName"),
                json.getString("relativePath")
            )
        }.getOrNull()
    }

    fun reconcileOfflineTimestampForReading(
        context: Context,
        file: File,
        expectedCanonicalTarget: File,
        expectedVersion: ComicLabProgressFileVersion,
        isActive: () -> Boolean = { true }
    ): OfflineTimestampResult {
        if (!isActive()) return OfflineTimestampResult.Cancelled
        verifyAndReadOfflineVersion(context, file, expectedCanonicalTarget, expectedVersion)
            ?: return OfflineTimestampResult.VersionChangedOrUnavailable

        val targetModifiedAt = try {
            ReaderProgressStore.latestArchiveProgressTimestamp(context, file)
        } catch (error: Exception) {
            return OfflineTimestampResult.Failed(error)
        }
        if (!isActive()) return OfflineTimestampResult.Cancelled

        synchronized(timestampLock) {
            if (!isActive()) return OfflineTimestampResult.Cancelled
            val currentVersion = verifyAndReadOfflineVersion(
                context,
                file,
                expectedCanonicalTarget,
                expectedVersion
            ) ?: return OfflineTimestampResult.VersionChangedOrUnavailable
            if (targetModifiedAt == null || currentVersion.modifiedAt == targetModifiedAt) {
                return OfflineTimestampResult.Ready(currentVersion)
            }
            if (!isActive()) return OfflineTimestampResult.Cancelled
            val updated = try {
                alignTimestampLocked(
                    file = file,
                    expectedCanonicalTarget = expectedCanonicalTarget,
                    expectedSize = currentVersion.fileSize,
                    targetModifiedAt = targetModifiedAt
                ) ?: return OfflineTimestampResult.VersionChangedOrUnavailable
            } catch (error: IOException) {
                return OfflineTimestampResult.Failed(error)
            } catch (error: SecurityException) {
                return OfflineTimestampResult.Failed(error)
            }
            return OfflineTimestampResult.Ready(updated)
        }
    }

    fun prepareForReading(
        context: Context,
        file: File,
        profile: NasShareProfile,
        entry: NasDirectoryEntry,
        downloaded: Boolean
    ) {
        check(isCacheFile(context, file) && file.isFile)
        val initialCanonical = PrivacyStore.resolveCanonicalPath(file)?.let(::File)
            ?: throw IOException("Could not resolve NAS cache file")
        val initialVersion = ComicLabProgressFileVersion.read(file)
            ?: throw IOException("Could not read NAS cache file version")
        // The cache directory identifies the remote version. Reuse the existing progress
        // timestamp for that version when available, including copies made by older builds.
        val progressTimestamp = ReaderProgressStore.latestArchiveProgressTimestamp(context, file)

        synchronized(timestampLock) {
            if (!isCacheFile(context, file) || !file.isFile) {
                throw IOException("NAS cache file is no longer available")
            }
            val currentCanonical = PrivacyStore.resolveCanonicalPath(file)?.let(::File)
            val currentVersion = ComicLabProgressFileVersion.read(file)
            val expectedTargetModifiedAt = progressTimestamp
                ?: if (downloaded) entry.modifiedAt.coerceAtLeast(1L) else initialVersion.modifiedAt
            if (currentCanonical != initialCanonical ||
                currentVersion == null ||
                currentVersion.fileSize != initialVersion.fileSize ||
                (currentVersion.modifiedAt != initialVersion.modifiedAt &&
                    currentVersion.modifiedAt != expectedTargetModifiedAt)
            ) {
                throw IOException("NAS cache file changed during preparation")
            }
            if (currentVersion.modifiedAt != expectedTargetModifiedAt) {
                alignTimestampLocked(
                    file = file,
                    expectedCanonicalTarget = initialCanonical,
                    expectedSize = currentVersion.fileSize,
                    targetModifiedAt = expectedTargetModifiedAt
                ) ?: throw IOException("NAS cache file changed while aligning timestamp")
            }
        }
        if (source(context, file) == NasArchiveSource(profile.id, profile.host, profile.shareName, entry.relativePath)) {
            return
        }
        val json = JSONObject()
            .put("shareId", profile.id)
            .put("host", profile.host)
            .put("shareName", profile.shareName)
            .put("relativePath", entry.relativePath)
        PrefsGateway.open(context, PREFS_NAME).edit().putString(file.absolutePath, json.toString()).apply()
    }

    private fun verifyAndReadOfflineVersion(
        context: Context,
        file: File,
        expectedCanonicalTarget: File,
        expectedVersion: ComicLabProgressFileVersion
    ): ComicLabProgressFileVersion? {
        val resolved = PrivacyAccessGuard.resolveOrdinaryBook(context, file) ?: return null
        if (resolved.domain != PrivacyAccessGuard.OrdinaryBookDomain.NAS_CACHE ||
            resolved.canonicalTarget != expectedCanonicalTarget
        ) {
            return null
        }
        if (!file.isFile || !file.canRead()) return null
        val currentVersion = ComicLabProgressFileVersion.read(file) ?: return null
        return currentVersion.takeIf { it == expectedVersion }
    }

    private fun alignTimestampLocked(
        file: File,
        expectedCanonicalTarget: File,
        expectedSize: Long,
        targetModifiedAt: Long
    ): ComicLabProgressFileVersion? {
        if (!file.setLastModified(targetModifiedAt)) {
            throw IOException("Could not restore the NAS cache timestamp")
        }
        val verifiedCanonical = PrivacyStore.resolveCanonicalPath(file)?.let(::File)
        val verifiedVersion = ComicLabProgressFileVersion.read(file)
        if (verifiedCanonical != expectedCanonicalTarget ||
            verifiedVersion == null ||
            verifiedVersion.fileSize != expectedSize
        ) {
            return null
        }
        if (verifiedVersion.modifiedAt != targetModifiedAt) {
            throw IOException("Could not restore the NAS cache timestamp")
        }
        return verifiedVersion
    }
}
