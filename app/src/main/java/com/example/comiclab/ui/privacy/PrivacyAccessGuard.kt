package com.example.comiclab.ui.privacy

import android.content.Context
import android.os.Environment
import com.example.comiclab.R
import com.example.comiclab.core.nas.NasCachedArchiveStore
import com.example.comiclab.core.nas.NasShareArchiveDownloader
import com.example.comiclab.core.settings.ComicLabProgressFileVersion
import com.example.comiclab.core.store.BookcaseFolderPaths
import com.example.comiclab.core.store.PrivacyStore
import com.example.comiclab.ebook.ReaderFileDetector
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths

internal object PrivacyAccessGuard {
    const val PRIVACY_VIRTUAL_ROOT_PATH = "__comiclab_privacy_root__"

    enum class OrdinaryBookDomain {
        LOCAL,
        NAS_CACHE
    }

    data class OrdinaryBookResolution(
        val canonicalTarget: File,
        val domain: OrdinaryBookDomain
    )

    sealed interface OrdinaryBookRemovalTarget {
        val file: File
        val canonicalTarget: File

        data class RegularFile(
            override val file: File,
            override val canonicalTarget: File,
            val fileVersion: ComicLabProgressFileVersion
        ) : OrdinaryBookRemovalTarget

        data class MissingNasCache(
            override val file: File,
            override val canonicalTarget: File
        ) : OrdinaryBookRemovalTarget
    }

    data class OrdinaryDirectoryRemovalTarget(
        val directory: File,
        val canonicalTarget: File
    )

    fun isOrdinaryBookPath(context: Context, file: File): Boolean =
        resolveOrdinaryBook(context, file) != null

    fun isOrdinaryLocalDirectoryPath(context: Context, directory: File): Boolean =
        resolveOrdinaryLocalDirectory(context, directory) != null

    fun resolveOrdinaryBook(context: Context, file: File): OrdinaryBookResolution? {
        if (!isValidOrdinaryCandidatePath(file.path)) return null
        if (NasCachedArchiveStore.isCacheFile(context, file)) {
            val target = resolveOrdinaryNasCacheBook(context, file) ?: return null
            return OrdinaryBookResolution(target, OrdinaryBookDomain.NAS_CACHE)
        }
        if (!Environment.isExternalStorageManager()) return null
        if (hasPrivacyAncestorPath(context, file)) return null
        val target = resolveLocalPathInMode(context, file, inPrivacySpace = false) ?: return null
        val cacheRoot = canonicalFile(NasShareArchiveDownloader.cacheDirectory(context.cacheDir))
        if (cacheRoot != null && isUnderRoot(target, cacheRoot)) return null
        return OrdinaryBookResolution(target, OrdinaryBookDomain.LOCAL)
    }

    fun resolveOrdinaryLocalDirectory(context: Context, directory: File): File? {
        if (!Environment.isExternalStorageManager()) return null
        if (!isValidOrdinaryCandidatePath(directory.path)) return null
        if (hasPrivacyAncestorPath(context, directory)) return null
        val target = resolveLocalPathInMode(context, directory, inPrivacySpace = false) ?: return null
        val cacheRoot = canonicalFile(NasShareArchiveDownloader.cacheDirectory(context.cacheDir))
        if (cacheRoot != null && isUnderRoot(target, cacheRoot)) return null
        return target
    }

    fun verifyOrdinaryBookForRemoval(context: Context, target: OrdinaryBookRemovalTarget): Boolean {
        val resolved = resolveOrdinaryBook(context, target.file) ?: return false
        if (resolved.canonicalTarget != target.canonicalTarget) return false
        return when (target) {
            is OrdinaryBookRemovalTarget.RegularFile -> {
                ComicLabProgressFileVersion.read(target.file) == target.fileVersion &&
                    ReaderFileDetector.isSupported(target.file)
            }
            is OrdinaryBookRemovalTarget.MissingNasCache -> {
                resolved.domain == OrdinaryBookDomain.NAS_CACHE &&
                    NasCachedArchiveStore.isMissingCacheFile(context, target.file)
            }
        }
    }

    fun verifyOrdinaryDirectoryForRemoval(
        context: Context,
        target: OrdinaryDirectoryRemovalTarget
    ): Boolean {
        val resolved = resolveOrdinaryLocalDirectory(context, target.directory) ?: return false
        return resolved == target.canonicalTarget && target.directory.isDirectory
    }

    private fun hasPrivacyAncestorPath(context: Context, candidate: File): Boolean {
        val marks = PrivacyStore.privacyDirectories(context)
        if (marks.isEmpty()) return false
        val normalized = runCatching {
            candidate.toPath().toAbsolutePath().normalize()
        }.getOrNull() ?: return true
        val lexicalPath = normalized.toString()
        if (marks.any { BookcaseFolderPaths.isPathInDirectory(lexicalPath, it) }) {
            return true
        }
        val root = localRoot()
        var parent = normalized.parent
        while (parent != null) {
            val canonicalParent = canonicalFile(parent.toFile()) ?: return true
            if (PrivacyStore.isCanonicalPathUnderPrivacyDirectory(context, canonicalParent.path)) {
                return true
            }
            if (root != null && !isUnderRoot(canonicalParent, root)) {
                break
            }
            parent = parent.parent
        }
        return false
    }

    private fun isValidOrdinaryCandidatePath(path: String): Boolean {
        if (path.isBlank() || path == PRIVACY_VIRTUAL_ROOT_PATH || '\u0000' in path) return false
        if (!File(path).isAbsolute) return false
        if (path.split('/', '\\').any { it == "." || it == ".." }) return false
        return runCatching { Paths.get(path) }.isSuccess
    }

    private fun resolveOrdinaryNasCacheBook(context: Context, file: File): File? {
        if (!isValidOrdinaryCandidatePath(file.path) || !NasCachedArchiveStore.isCacheFile(context, file)) {
            return null
        }
        val cacheDirectory = NasShareArchiveDownloader.cacheDirectory(context.cacheDir)
        val cacheRoot = canonicalFile(cacheDirectory) ?: return null
        val target = canonicalFile(file) ?: return null
        if (!isUnderRoot(target, cacheRoot) || target == cacheRoot) return null
        val relative = cacheRoot.toPath().relativize(target.toPath())
        if (relative.nameCount != 2) return null
        val reconstructed = File(cacheDirectory, relative.toString())
        if (!NasCachedArchiveStore.isCacheFile(context, reconstructed)) return null
        val rawFile = file.absoluteFile
        if (rawFile.parentFile?.name != relative.getName(0).toString() ||
            rawFile.name != relative.getName(1).toString()
        ) {
            return null
        }
        if (PrivacyStore.isCanonicalPathUnderPrivacyDirectory(context, target.path)) return null
        return target
    }

    fun canAccessPath(context: Context, path: String): Boolean {
        if (path == PRIVACY_VIRTUAL_ROOT_PATH) return PrivacySessionManager.isUnlocked
        val target = resolveLocalPath(File(path)) ?: return false
        return canAccessCanonicalTarget(context, target)
    }

    fun canAccessFile(context: Context, file: File): Boolean {
        val target = canonicalFile(file) ?: return false
        val root = localRoot()
        if (root != null && isUnderRoot(target, root)) return canAccessCanonicalTarget(context, target)

        val cacheDirectory = NasShareArchiveDownloader.cacheDirectory(context.cacheDir)
        val cacheRoot = canonicalFile(cacheDirectory) ?: return false
        if (!isUnderRoot(target, cacheRoot)) return false
        val relativePath = cacheRoot.toPath().relativize(target.toPath()).toString()
        return NasCachedArchiveStore.isCacheFile(context, File(cacheDirectory, relativePath)) &&
            canAccessCanonicalTarget(context, target)
    }

    fun canMarkDirectory(directory: File): Boolean =
        resolveLocalPath(directory, allowRoot = false)?.isDirectory == true

    fun resolveNormalRestoreDirectory(context: Context, path: String?): File? {
        val root = localRoot() ?: return null
        val target = path?.let { canonicalFile(File(it)) }
        if (target != null && isUnderRoot(target, root) && isNormalDirectory(context, target)) {
            return target
        }
        return root.takeIf { isNormalDirectory(context, it) }
    }

    fun resolveLocalPath(file: File, allowRoot: Boolean = true): File? {
        val root = localRoot() ?: return null
        val target = canonicalFile(file) ?: return null
        return target.takeIf { isUnderRoot(it, root) && (allowRoot || it != root) }
    }

    fun resolveLocalPathInMode(context: Context, file: File, inPrivacySpace: Boolean): File? =
        resolveLocalPath(file)?.takeIf {
            PrivacyStore.isCanonicalPathUnderPrivacyDirectory(context, it.path) == inPrivacySpace
        }

    fun directoryChangeRestriction(context: Context, directory: File, inPrivacySpace: Boolean, deleting: Boolean = false): Int? {
        val target = resolveLocalPath(directory, allowRoot = false) ?: return R.string.privacy_operation_denied
        if (Files.isSymbolicLink(directory.toPath())) return R.string.privacy_operation_denied
        val marks = PrivacyStore.privacyDirectories(context)
        if (marks.any { BookcaseFolderPaths.isPathInDirectory(target.path, it) } != inPrivacySpace) {
            return R.string.privacy_operation_denied
        }
        val containsMark = marks.any { BookcaseFolderPaths.isPathInDirectory(it, target.path) }
        return when {
            !inPrivacySpace && containsMark -> R.string.privacy_parent_operation_denied
            inPrivacySpace && !deleting && PrivacyStore.isOutermostDirectory(target.path, marks) -> R.string.privacy_top_level_operation_denied
            inPrivacySpace && !deleting && containsMark -> R.string.privacy_independent_mark_operation_denied
            else -> null
        }
    }

    fun allowsLocalChild(context: Context, directory: File, child: File, inPrivacySpace: Boolean): Boolean {
        val parent = resolveLocalPathInMode(context, directory, inPrivacySpace) ?: return false
        return resolveLocalPathInMode(context, child, inPrivacySpace)?.parentFile == parent
    }

    private fun canAccessCanonicalTarget(context: Context, target: File): Boolean =
        !PrivacyStore.isCanonicalPathUnderPrivacyDirectory(context, target.path) || PrivacySessionManager.isUnlocked

    private fun isNormalDirectory(context: Context, directory: File): Boolean =
        directory.isDirectory && !PrivacyStore.isCanonicalPathUnderPrivacyDirectory(context, directory.path)

    private fun localRoot(): File? = canonicalFile(Environment.getExternalStorageDirectory())

    private fun canonicalFile(file: File): File? = PrivacyStore.resolveCanonicalPath(file)?.let(::File)

    private fun isUnderRoot(file: File, root: File): Boolean =
        file.toPath().startsWith(root.toPath())
}
