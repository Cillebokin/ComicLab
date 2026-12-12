package com.example.comiclab.core.organize

import android.os.Environment
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructTimespec
import com.example.comiclab.core.store.PrivacyStore
import com.example.comiclab.core.transfer.TransferFileMove
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.channels.Channels
import java.nio.channels.ClosedByInterruptException
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.CheckedOutputStream

// 共享存储可能同时拒绝 RENAME_NOREPLACE 和硬链接。在新建的隐藏目录内独占写入，
// 所有图片关闭并复核后才对外发布整个目录，不向已有目录逐张复制。
internal class MergeOutput(
    private val destination: File,
    private val canUsePath: (File) -> Boolean
) : Closeable {
    private val parent = requireNotNull(destination.parentFile)
    val deferred = runCatching {
        Environment.isExternalStorageEmulated(parent) || Environment.isExternalStorageRemovable(parent)
    }.getOrDefault(false)
    private fun temporaryDirectory() = parent.resolve(".comiclab-merge-${UUID.randomUUID()}.tmp")
    private val directory = if (deferred) temporaryDirectory() else destination
    private data class Page(val identity: Pair<Any, Long>, val checksum: Long)
    private data class DirectoryState(
        val key: Pair<Long, Long>,
        val modified: StructTimespec
    )
    private val pages = mutableMapOf<String, Page>()
    private val pending = mutableMapOf<File, Pair<Long, Long>>()
    private var restoreScanInterrupt = false
    private var index = 1

    // Android 的 BasicFileAttributes 可能只返回整秒，无法识别同一秒内的目录项替换。
    private fun state(dir: File): DirectoryState? = try {
        val stat = Os.lstat(dir.path)
        // FUSE 重命名后可能延迟刷新 ctime，目录项变更看 mtime。
        if (OsConstants.S_ISDIR(stat.st_mode)) DirectoryState(stat.st_dev to stat.st_ino, stat.st_mtim) else null
    } catch (_: ErrnoException) {
        null
    }

    fun create(createDirectory: (File) -> Boolean): Boolean {
        // 只暂存扫描阶段已有的中断，后续中断仍能打断发布锁的等待。
        if (deferred) restoreScanInterrupt = Thread.interrupted()
        if (!canUsePath(destination) || (deferred && !canUsePath(directory)) || !createDirectory(directory)) return false
        if (deferred) pending[directory] = state(directory)?.key ?: return false
        return true
    }

    fun next(name: (Int) -> String): File {
        var file = directory.resolve(name(index))
        while (canUsePath(file) && Files.exists(file.toPath(), NOFOLLOW_LINKS)) {
            file = directory.resolve(name(++index))
        }
        return file
    }

    fun copied() { index++ }

    fun allows(file: File) = canUsePath(destination.resolve(file.name))

    private fun snapshot(file: File): Pair<Any, Long>? {
        val attrs = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        if (!attrs.isRegularFile) return null
        return (attrs.fileKey() ?: return null) to attrs.size()
    }

    fun record(file: File, channel: FileChannel, size: Long, checksum: Long): Boolean {
        val page = snapshot(file) ?: return false
        if (page.second != size || !channel.owns(file)) return false
        pages[file.name] = Page(page, checksum)
        return true
    }

    override fun close() {
        try {
            for ((dir, key) in pending) discardPages(dir, key, published = false)
        } finally {
            pending.clear()
            if (restoreScanInterrupt) {
                restoreScanInterrupt = false
                Thread.currentThread().interrupt()
            }
        }
    }

    // 正式目录也可能已有其他写入者。只原地清理已登记且内容未变的页面，不移动整个目录。
    private fun discardPages(dir: File, key: Pair<Long, Long>, published: Boolean) {
        if (state(dir)?.key != key) return
        var emptyPages: File? = null
        for (file in dir.listFiles().orEmpty()) {
            val page = pages[file.name] ?: continue
            try {
                val current = snapshot(file) ?: continue
                if (published && current.second == 0L) {
                    // 已发布的编号页被截断或换成空文件，仍按原规则隔离保留，不删除。
                    val isolated = emptyPages ?: temporaryDirectory()
                    if (emptyPages == null && !isolated.mkdir()) continue
                    emptyPages = isolated
                    if (state(dir)?.key == key && snapshot(file) == current) {
                        Files.move(file.toPath(), isolated.resolve(file.name).toPath())
                    }
                    continue
                }
                if (current != page.identity) continue
                FileChannel.open(file.toPath(), READ, NOFOLLOW_LINKS).use { channel ->
                    if (state(dir)?.key == key && channel.owns(file) && snapshot(file) == page.identity) {
                        channel.discardMergeStage(file, page.checksum)
                    }
                }
            } catch (_: IOException) {
                // 文件已消失或无法确认归属，继续清理其余页面。
            } catch (_: SecurityException) {
                // 已失去系统访问权限，保留文件。
            }
        }
        if (state(dir)?.key == key) dir.delete() // 仅删除空目录
    }

    fun publish(nextDirectory: () -> File): File? {
        if (!deferred) return destination
        return try {
            val key = pending[directory] ?: return null
            if (!canUsePath(directory) || !canUsePath(destination) || state(directory)?.key != key) return null
            val ready = temporaryDirectory()
            if (!canUsePath(ready)) return null
            for ((name, expected) in pages) {
                val page = directory.resolve(name)
                if (!canUsePath(page) || snapshot(page) != expected.identity) return null
            }
            val names = directory.list() ?: return null
            if (names.any { it !in pages }) {
                // 有其他写入者占号，只移走本任务已登记的图片，保留原目录及其他内容。
                if (!ready.mkdir()) return null
                pending[ready] = state(ready)?.key ?: return null
                for ((name, expected) in pages) {
                    val source = directory.resolve(name)
                    val target = ready.resolve(name)
                    if (!canUsePath(source) || !canUsePath(target) || snapshot(source) != expected.identity) return null
                    Files.move(source.toPath(), target.toPath())
                }
            } else {
                Files.move(directory.toPath(), ready.toPath())
                pending.remove(directory)
                pending[ready] = key
            }
            publishReady(ready, nextDirectory)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    private fun publishReady(ready: File, nextDirectory: () -> File): File? {
        var output = destination
        // 只对已确认的同名冲突重选目录，避免其他程序持续抢占导致无限重试。
        repeat(3) {
            if (output.exists()) output = nextDirectory()
            if (!canUsePath(ready) || !canUsePath(output) ||
                pages.keys.any { !canUsePath(ready.resolve(it)) || !canUsePath(output.resolve(it)) }) return null

            val before = state(ready) ?: return null
            if (before.key != pending[ready] || !matchesPages(ready)) return null
            val target = output.toPath()
            try {
                // FUSE 移动大目录可能较慢，只串行化新增隐私标记，不占用偏好读取锁。
                val moved = PrivacyStore.withStableDirectoryAdditions {
                    if (!canUsePath(ready) || !canUsePath(output) || state(ready) != before) return@withStableDirectoryAdditions false
                    if (Thread.currentThread().isInterrupted) return@withStableDirectoryAdditions false
                    Files.move(ready.toPath(), target)
                    true
                }
                if (!moved) return null
            } catch (error: IOException) {
                if (!Files.exists(target, NOFOLLOW_LINKS) || state(ready) != before) throw error
                return@repeat
            }
            pending.remove(ready)
            var accepted = false
            try {
                // 目录改名期间排队的写入可能落到新路径。复核页面身份和长度，不回读图片内容。
                accepted = canUsePath(output) && state(output) == before && matchesPages(output) &&
                    canUsePath(output) && state(output) == before
                return output.takeIf { accepted }
            } finally {
                if (!accepted) discardPages(output, before.key, published = true)
            }
        }
        return null
    }

    private fun matchesPages(dir: File): Boolean {
        val files = dir.listFiles() ?: return false
        if (files.size != pages.size) return false
        for (file in files) {
            val page = pages[file.name] ?: return false
            if (snapshot(file) != page.identity) return false
        }
        return true
    }
}

internal fun writeMergedImage(
    source: File,
    target: File,
    prefix: String,
    canUsePath: (File) -> Boolean,
    modified: Long? = null,
    batch: MergeOutput? = null,
    write: (OutputStream) -> Boolean
): Boolean {
    val deferred = batch?.takeIf { it.deferred }
    var staged = if (deferred != null) target else File(target.parentFile, "$prefix${UUID.randomUUID()}.tmp")
    fun allowed() = canUsePath(source) && canUsePath(staged) && (deferred?.allows(target) ?: canUsePath(target))
    if (!allowed()) return false

    // 保留已有中断标记。写入中发生的新中断仍会立即关闭写通道。
    val interrupted = Thread.interrupted()
    try {
        FileChannel.open(staged.toPath(), CREATE_NEW, READ, WRITE).use { channel ->
            // 以独占创建的句柄为准。只有确认第二个句柄指向同一文件，才用它处理写入中断。
            FileChannel.open(staged.toPath(), READ, NOFOLLOW_LINKS).use { witness ->
                if (!witness.sameFileAs(channel)) return false
                val checksum = CRC32()
                var keepStage = false
                var published = false
                try {
                    if (!write(CheckedOutputStream(Channels.newOutputStream(channel), checksum))) return false
                    val size = channel.position()
                    if (size == 0L || channel.size() != size) return false
                    channel.force(true)
                    if (!allowed() || !witness.owns(staged) || channel.size() != size) return false
                    if (deferred != null) {
                        if (modified != null) staged.setLastModified(modified)
                        keepStage = deferred.record(staged, witness, size, checksum.value)
                        return keepStage
                    }
                    // 先移出写入阶段的路径，复核实际移走的文件后才发布。
                    val destination = target.toPath()
                    val ready = File(target.parentFile, ".comiclab-ready-${UUID.randomUUID()}.tmp")
                    if (!canUsePath(ready) || !witness.owns(staged) || channel.size() != size) return false
                    Files.move(staged.toPath(), ready.toPath())
                    staged = ready
                    if (!witness.owns(ready) || channel.size() != size) return false
                    if (modified != null) ready.setLastModified(modified)
                    when (TransferFileMove.move(staged, target)) {
                        TransferFileMove.Result.MOVED -> keepStage = true
                        TransferFileMove.Result.UNAVAILABLE -> {
                            // 硬链接只发布完整文件，目标已存在或文件系统不支持时安全失败。
                            Files.createLink(destination, ready.toPath())
                        }
                        else -> return false
                    }
                    published = witness.owns(target) && witness.size() == size
                    return published
                } finally {
                    // 正式文件名从不参与清理。移动成功后原临时路径也不再属于本次任务。
                    if (!keepStage) witness.discardMergeStage(staged, if (published) null else checksum.value)
                }
            }
        }
    } catch (_: IOException) {
        return false
    } catch (_: SecurityException) {
        return false
    } catch (_: UnsupportedOperationException) {
        return false
    } finally {
        if (interrupted) Thread.currentThread().interrupt()
    }
}

// JVM 按打开的文件而非路径判断锁重叠，避免创建后按路径登记到另一个同名文件。
private fun FileChannel.sameFileAs(original: FileChannel): Boolean {
    try {
        val lock = tryLock(0L, 1L, true) ?: return false
        lock.use {
            try {
                original.tryLock(0L, 1L, true)?.release()
                return false
            } catch (_: OverlappingFileLockException) {
                // 释放探测锁后再试，排除原文件本来就被其他通道锁定的情况。
            }
        }
        original.tryLock(0L, 1L, true)?.release() ?: return false
        return true
    } catch (_: OverlappingFileLockException) {
        return false
    }
}

private fun FileChannel.owns(file: File, expectedChecksum: Long? = null): Boolean {
    val path = file.toPath()
    if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) return false
    return FileChannel.open(path, READ, NOFOLLOW_LINKS).use { reader ->
        reader.sameFileAs(this) && (expectedChecksum == null || reader.checksum() == expectedChecksum)
    }
}

internal fun FileChannel.discardMergeStage(staged: File, expectedChecksum: Long?) {
    var interrupted = Thread.interrupted()
    try {
        fun verified(file: File): Boolean {
            if (expectedChecksum == null) return owns(file)
            // 中断只会关闭校验用的读通道。保留原句柄，重新核对身份和内容，最多重试一次。
            val matches = try {
                owns(file, expectedChecksum)
            } catch (_: ClosedByInterruptException) {
                interrupted = true
                Thread.interrupted()
                owns(file, expectedChecksum)
            }
            // 校验期间路径也可能被替换。
            return matches && owns(file)
        }
        if (!verified(staged)) return
        // 先将待清理项移出公开的临时路径，再对实际移走的文件验明身份。绝不按原名删除。
        val isolated = File(staged.parentFile, ".comiclab-discard-${UUID.randomUUID()}.tmp")
        Files.move(staged.toPath(), isolated.toPath())
        val matches = runCatching { verified(isolated) }.getOrDefault(false)
        if (matches) {
            Files.delete(isolated.toPath())
        } else {
            // 仅尝试无覆盖移回。原位置已被占用或不支持时，保留隔离文件。
            TransferFileMove.move(isolated, staged)
        }
    } catch (_: IOException) {
        // 无法安全清理时保留临时文件。
    } catch (_: SecurityException) {
        // 目录权限已改变。
    } catch (_: UnsupportedOperationException) {
        // 文件系统不支持安全清理。
    } finally {
        if (interrupted) Thread.currentThread().interrupt()
    }
}

private fun FileChannel.checksum(): Long {
    val crc = CRC32()
    val buffer = java.nio.ByteBuffer.allocate(DEFAULT_BUFFER_SIZE)
    position(0)
    while (read(buffer) > 0) {
        buffer.flip()
        crc.update(buffer)
        buffer.clear()
    }
    return crc.value
}
