package com.example.comiclab.core.archive

import android.os.Environment
import android.system.Os
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.comiclab.core.organize.ComicArchiveMergeProgress
import com.example.comiclab.core.organize.ComicMergeOperations
import com.example.comiclab.core.organize.ComicMergeResult
import com.example.comiclab.core.organize.ImageFileMergeOperations
import com.example.comiclab.core.organize.ImageFileMergeProgress
import com.example.comiclab.core.organize.ImageFileMergeResult
import com.example.comiclab.core.organize.MergeOutput
import java.io.File
import java.io.InterruptedIOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SharedMergeTest {
    @Test fun comicMergeOnSharedStorage() = exerciseMerge(comic = true)
    @Test fun imageMergeOnSharedStorage() = exerciseMerge(comic = false)
    @Test fun comicMergePreservesScanInterrupt() = exerciseMerge(comic = true, interruptScan = true)
    @Test fun imageMergePreservesScanInterrupt() = exerciseMerge(comic = false, interruptScan = true)

    @Test fun laterInterruptAfterScanStillCancelsPublication() = inDownloads { root ->
        val source = root.resolve("images").apply { mkdir() }.resolve("1.jpg").apply { writeText("source") }
        var afterCopy = false
        val result = try {
            ImageFileMergeOperations.merge(root) { progress ->
                if (progress.stage == ImageFileMergeProgress.Stage.SCANNING_DIRECTORIES) {
                    Thread.currentThread().interrupt()
                }
                if (progress.stage == ImageFileMergeProgress.Stage.COPYING_IMAGES && progress.completed == 1) {
                    afterCopy = true
                    Thread.currentThread().interrupt()
                }
            }.also { assertTrue(Thread.currentThread().isInterrupted) }
        } finally {
            Thread.interrupted()
        }
        assertTrue(afterCopy)
        assertTrue(result is ImageFileMergeResult.Failed)
        assertEquals(listOf(source.parentFile), root.listFiles()!!.toList())
        assertEquals("source", source.readText())
    }

    @Test fun withdrawalLeavesForeignFilesAtTheirPublishedPaths() = inDownloads { root ->
        val source = root.resolve("images").apply { mkdir() }
        for (i in 1..3) source.resolve("$i.jpg").writeText("page$i")
        var output: File? = null
        val result = ImageFileMergeOperations.merge(root, canUsePath = { file ->
            if (output == null && file.name.startsWith("ComicLab_file_merged_") && file.isDirectory) {
                output = file
                file.resolve("unrelated.txt").writeText("user data")
                file.resolve("other").apply { mkdir() }.resolve("notes").writeText("notes")
            }
            true
        }) {}
        assertTrue(result is ImageFileMergeResult.Failed)
        val published = checkNotNull(output)
        assertEquals("user data", published.resolve("unrelated.txt").readText())
        assertEquals("notes", published.resolve("other/notes").readText())
        assertEquals(listOf("other", "unrelated.txt"), published.list()!!.sorted())
        assertEquals(2, root.list()!!.size)
        for (i in 1..3) assertEquals("page$i", source.resolve("$i.jpg").readText())
    }

    @Test fun withdrawalAfterAccessLossPreservesReplacedAndEditedPagesInPlace() = inDownloads { root ->
        val source = root.resolve("images").apply { mkdir() }
        for (i in 1..3) source.resolve("$i.jpg").writeText("page$i")
        val replacement = root.resolve("replacement").apply { writeText("other") }
        var output: File? = null
        val result = ImageFileMergeOperations.merge(root, canUsePath = { file ->
            if (output == null && file.name.startsWith("ComicLab_file_merged_") && file.isDirectory) {
                output = file
                Os.rename(replacement.path, file.resolve("0001.jpg").path)
                file.resolve("0002.jpg").writeText("edits")
            }
            output == null
        }) {}
        assertTrue(result is ImageFileMergeResult.Failed)
        val published = checkNotNull(output)
        assertEquals("other", published.resolve("0001.jpg").readText())
        assertEquals("edits", published.resolve("0002.jpg").readText())
        assertEquals(listOf("0001.jpg", "0002.jpg"), published.list()!!.sorted())
        assertEquals(2, root.list()!!.size)
    }

    // 在整批目录即将改名时插入操作，不依赖线程休眠或设备速度。
    private fun atPublication(
        change: (ready: File, output: File) -> Boolean,
        beforeMove: () -> Unit = {},
        verify: (root: File, published: File?) -> Unit
    ) = inDownloads { root ->
        var ready: File? = null
        var writing: File? = null
        var allowed = true
        var triggered = false
        val output = object : File(root, "merged") {
            override fun toPath(): Path {
                val path = super.toPath()
                val pending = ready
                if (!triggered && pending != null) {
                    triggered = true
                    allowed = change(pending, this)
                }
                return path
            }
        }
        val batch = MergeOutput(output) { file ->
            if (file.name.startsWith(".comiclab-") && file != writing && file.isDirectory) ready = file
            // 目标路径已取得，锁内最后一次检查尚未创建的正式目录。
            if (triggered && file === output && !file.exists()) beforeMove()
            allowed
        }
        check(batch.deferred && batch.create(File::mkdir))
        val source = root.resolve("source.jpg").apply { writeText("page") }
        repeat(2) {
            val target = batch.next { "000$it.jpg" }
            writing = target.parentFile
            check(ImageFileMergeOperations.copyImageFileToTarget(source, target, batch))
            batch.copied()
        }
        val published = batch.use { it.publish { root.resolve("retry") } }
        assertTrue(triggered)
        assertEquals("page", source.readText())
        verify(root, published)
    }

    @Test fun replacedFirstPageAfterLastScanIsNotPublished() = atPublication({ ready, _ ->
        val empty = ready.parentFile.resolve("empty").apply { createNewFile() }
        Os.rename(empty.path, ready.resolve("0001.jpg").path)
        true
    }) { root, published ->
        assertEquals(null, published)
        assertTrue(!root.resolve("merged").exists())
        val foreign = root.listFiles()!!.single { it.isDirectory }.listFiles()!!.single()
        assertEquals("0001.jpg", foreign.name)
        assertEquals(0L, foreign.length())
    }

    @Test fun accessRevokedAtMoveCancelsAndCleansBatch() = atPublication({ _, _ -> false }) { root, published ->
        assertEquals(null, published)
        assertEquals(listOf("source.jpg"), root.list()!!.toList())
    }

    @Test fun newInterruptAtPublicationStillStopsTheMove() {
        try {
            atPublication({ _, _ ->
                Thread.currentThread().interrupt()
                true
            }) { root, published ->
                assertTrue(Thread.currentThread().isInterrupted)
                assertEquals(null, published)
                assertEquals(listOf("source.jpg"), root.list()!!.toList())
            }
        } finally {
            Thread.interrupted()
        }
    }

    @Test fun interruptInsidePublicationLockStopsMove() {
        var interrupted = false
        try {
            atPublication({ _, _ -> true }, beforeMove = {
                interrupted = true
                Thread.currentThread().interrupt()
            }) { root, published ->
                assertTrue(interrupted)
                assertTrue(Thread.currentThread().isInterrupted)
                assertEquals(null, published)
                assertEquals(listOf("source.jpg"), root.list()!!.toList())
            }
        } finally {
            Thread.interrupted()
        }
    }

    @Test fun replacementAtMoveCompletionIsNotReportedAsSuccess() = inDownloads { root ->
        val source = root.resolve("images").apply { mkdir() }.resolve("1.jpg").apply { writeText("source") }
        val empty = root.resolve("empty").apply { createNewFile() }
        var replaced = false
        val result = ImageFileMergeOperations.merge(root, canUsePath = { file ->
            if (!replaced && file.name.startsWith("ComicLab_file_merged_") && file.isDirectory) {
                Os.rename(empty.path, file.resolve("0001.jpg").path)
                replaced = true
            }
            true
        }) {}
        assertTrue(replaced)
        assertTrue(result is ImageFileMergeResult.Failed)
        assertTrue(root.list()!!.none { it.startsWith("ComicLab_file_merged_") })
        val pending = root.listFiles()!!.single { it.name.startsWith(".comiclab-") }
        assertEquals(0L, pending.listFiles()!!.single().length())
        assertEquals("source", source.readText())
    }

    @Test fun accessLostDuringMoveWithdrawsOnlyOurOwnDirectory() = inDownloads { root ->
        val source = root.resolve("images").apply { mkdir() }.resolve("1.jpg").apply { writeText("source") }
        val result = ImageFileMergeOperations.merge(root, canUsePath = { file ->
            !(file.name.startsWith("ComicLab_file_merged_") && file.isDirectory)
        }) {}
        assertTrue(result is ImageFileMergeResult.Failed)
        assertEquals(listOf(source.parentFile), root.listFiles()!!.toList())
        assertEquals("source", source.readText())
    }

    @Test fun truncatedPageAtMoveCompletionDoesNotCountAsSuccessful() = inDownloads { root ->
        val source = root.resolve("pages").apply { mkdir() }.resolve("1.jpg").apply { writeText("source") }
        var truncated = false
        val result = ImageFileMergeOperations.merge(root, canUsePath = { file ->
            if (!truncated && file.name.startsWith("ComicLab_file_merged_") && file.isDirectory) {
                file.resolve("0001.jpg").writeBytes(byteArrayOf())
                truncated = true
            }
            true
        }) {}
        assertTrue(truncated)
        assertTrue(result is ImageFileMergeResult.Failed)
        assertTrue(root.list()!!.none { it.startsWith("ComicLab_file_merged_") })
        assertEquals("source", source.readText())
    }

    @Test fun withdrawalPreservesDirectoryReplacedByAnotherWriter() = inDownloads { root ->
        root.resolve("images").apply { mkdir() }.resolve("1.jpg").writeText("source")
        var other: File? = null
        val result = ImageFileMergeOperations.merge(root, canUsePath = { file ->
            if (other == null && file.name.startsWith("ComicLab_file_merged_") && file.isDirectory) {
                Files.move(file.toPath(), root.resolve("relocated").toPath())
                check(file.mkdir())
                other = file.resolve("0001.jpg").apply { writeText("other") }
                false
            } else true
        }) {}
        assertTrue(result is ImageFileMergeResult.Failed)
        assertEquals("other", checkNotNull(other).readText())
        assertEquals("source", root.resolve("relocated/0001.jpg").readText())
    }

    @Test fun moveConflictUsesAnotherOutputWithoutOverwriting() = atPublication({ _, output ->
        check(output.mkdir())
        output.resolve("0001.jpg").writeText("other")
        true
    }) { root, published ->
        assertEquals("other", root.resolve("merged/0001.jpg").readText())
        assertEquals(root.resolve("retry"), published)
        assertEquals(listOf("page", "page"), published!!.listFiles()!!.map { it.readText() })
        assertEquals(3, root.list()!!.size)
    }

    @Test fun cancellationRemovesOnlyUnchangedOwnedPages() = inDownloads { root ->
        val source = root.resolve("pages").apply { mkdir() }
        for (i in 1..3) source.resolve("$i.jpg").writeText("page$i")
        var allowed = true
        val result = ImageFileMergeOperations.merge(root, canUsePath = { allowed }) { progress ->
            if (progress.sourceDirectoryName != null && progress.completed == 2) {
                val pending = root.listFiles()!!.single { it.name.startsWith(".comiclab-") }
                pending.resolve("0001.jpg").writeText("other")
                pending.resolve("neighbor").writeText("unrelated")
                allowed = false
            }
        }
        assertTrue(result is ImageFileMergeResult.Failed)
        val pending = root.listFiles()!!.single { it != source }
        assertEquals("other", pending.resolve("0001.jpg").readText())
        assertEquals("unrelated", pending.resolve("neighbor").readText())
        assertEquals(2, pending.list()!!.size)
        assertEquals("page2", source.resolve("2.jpg").readText())
    }

    @Test fun abortedComicMergeRemovesCompletedPages() = inDownloads { root ->
        val archive = root.resolve("pages.cbz")
        ZipOutputStream(archive.outputStream()).use { zip ->
            for (i in 1..3) {
                zip.putNextEntry(ZipEntry("$i.jpg"))
                zip.write("page$i".toByteArray())
            }
        }
        val before = archive.readBytes()
        var allowed = true
        val result = ComicMergeOperations.merge(root, canUsePath = { allowed }) { progress ->
            if (progress.sourceArchiveName != null && progress.completed == 2) allowed = false
        }
        assertTrue(result is ComicMergeResult.Failed)
        assertArrayEquals(before, archive.readBytes())
        assertEquals(listOf(archive), root.listFiles()!!.toList())
    }

    @Test fun exceptionBeforePublicationReleasesWorkingDirectory() = inDownloads { root ->
        val source = root.resolve("images").apply { mkdir() }.resolve("1.jpg").apply { writeText("source") }
        val failure = InterruptedIOException("progress interrupted")
        val thrown = runCatching {
            ImageFileMergeOperations.merge(root) { progress ->
                if (progress.sourceDirectoryName != null) throw failure
            }
        }.exceptionOrNull()
        assertEquals(failure, thrown)
        assertEquals("source", source.readText())
        assertEquals(listOf(source.parentFile), root.listFiles()!!.toList())
    }

    @Test fun publicDirectoryClaimedDuringMergeIsPreserved() = inDownloads { root ->
        val source = root.resolve("pages").apply { mkdir() }
        source.resolve("1.jpg").writeText("first")
        source.resolve("2.jpg").writeText("second")
        var other: File? = null
        val result = ImageFileMergeOperations.merge(root, canUsePath = { path ->
            if (other == null && path.name == "0001.jpg" && path.parentFile.name.startsWith("ComicLab_file_merged_")) {
                check(path.parentFile.mkdir())
                other = path.apply { writeText("unrelated") }
            }
            true
        }) {}
        assertEquals("unrelated", checkNotNull(other).readText())
        assertTrue(result.toString(), result is ImageFileMergeResult.Completed)
        val output = checkNotNull((result as ImageFileMergeResult.Completed).outputDirectory)
        assertEquals("first", output.resolve("0001.jpg").readText())
        assertEquals("second", output.resolve("0002.jpg").readText())
        assertEquals(3, root.list()!!.size)
    }

    @Test fun interruptedEntryDoesNotExposePartialFileOrBlockNextPage() = inDownloads { root ->
        val source = root.resolve("pages.cbz")
        ZipOutputStream(source.outputStream()).use { zip ->
            for (i in 1..2) {
                zip.putNextEntry(ZipEntry("$i.jpg"))
                zip.write("page$i".toByteArray())
            }
        }
        val before = source.readBytes()
        val result = ComicMergeOperations.merge(root, extractEntry = { file, name, stream ->
            if (name == "1.jpg") {
                stream.write(42)
                assertTrue(root.list()!!.none { it.startsWith("ComicLab_merged_") })
                throw InterruptedIOException()
            }
            PreparedArchiveExtractor.extractImageEntryToStream(file, name, stream)
        }) {} as ComicMergeResult.Completed
        assertArrayEquals(before, source.readBytes())
        assertEquals(1, result.copiedCount)
        assertEquals(1, result.failedCount)
        assertEquals(2, root.list()!!.size)
        val page = checkNotNull(result.outputDirectory).listFiles()!!.single()
        assertEquals("0001.jpg", page.name)
        assertEquals("page2", page.readText())
    }

    @Test fun replacedPageCannotBePublishedWithTheDirectory() = inDownloads { root ->
        root.resolve("images").apply { mkdir() }.resolve("1.jpg").writeText("image")
        val replacement = root.resolve("empty")
        replacement.createNewFile()
        val result = ImageFileMergeOperations.merge(root) { progress ->
            if (progress.sourceDirectoryName != null) {
                val pending = root.listFiles()!!.single { it.name.startsWith(".comiclab-") }
                Os.rename(replacement.path, pending.resolve("0001.jpg").path)
            }
        }
        assertTrue(result is ImageFileMergeResult.Failed)
        assertTrue(root.list()!!.none { it.startsWith("ComicLab_file_merged_") })
        val pending = root.listFiles()!!.single { it.name.startsWith(".comiclab-") }
        assertEquals(0L, pending.listFiles()!!.single().length())
    }

    @Test fun occupiedPageInWorkingDirectoryDoesNotBlockRemainingPages() = inDownloads { root ->
        val source = root.resolve("images").apply { mkdir() }
        for (i in 1..3) source.resolve("$i.jpg").writeText("page$i")
        var occupied: File? = null
        val result = ImageFileMergeOperations.merge(root, canUsePath = { file ->
            if (occupied == null && file.name == "0001.jpg" && file.parentFile.name.startsWith(".comiclab-")) {
                occupied = file.apply { writeText("other") }
            }
            true
        }) {} as ImageFileMergeResult.Completed
        assertEquals("other", checkNotNull(occupied).readText())
        assertEquals(3, result.copiedCount)
        assertEquals(0, result.failedCount)
        val output = checkNotNull(result.outputDirectory)
        assertEquals(listOf("0002.jpg", "0003.jpg", "0004.jpg"), output.list()!!.sorted())
        assertEquals(listOf("page1", "page2", "page3"), output.listFiles()!!.sortedBy { it.name }.map { it.readText() })
    }

    @Suppress("DEPRECATION")
    private fun inDownloads(test: (File) -> Unit) {
        assumeTrue("Requires all files access", Environment.isExternalStorageManager())
        val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val root = Files.createTempDirectory(downloads.toPath(), "ComicLabMergeTest-").toFile()
        try {
            test(root)
        } finally {
            assertTrue("Cannot remove test directory $root", root.deleteRecursively())
        }
    }

    private fun exerciseMerge(comic: Boolean, interruptScan: Boolean = false) = inDownloads { root ->
        val pages = listOf(ByteArray(131073) { it.toByte() }, "second".toByteArray())
        val output: File
        if (comic) {
            val archive = root.resolve("pages.cbz")
            ZipOutputStream(archive.outputStream()).use { zip ->
                pages.forEachIndexed { i, bytes ->
                    zip.putNextEntry(ZipEntry("$i.jpg"))
                    zip.write(bytes)
                }
            }
            val before = archive.readBytes()
            val result = try {
                ComicMergeOperations.merge(root) {
                    if (interruptScan && it.stage == ComicArchiveMergeProgress.Stage.SCANNING_ARCHIVES) {
                        Thread.currentThread().interrupt()
                    }
                }.also { assertEquals(interruptScan, Thread.currentThread().isInterrupted) }
            } finally {
                Thread.interrupted()
            } as ComicMergeResult.Completed
            assertArrayEquals(before, archive.readBytes())
            assertEquals(result.toString(), 2, result.copiedCount)
            assertEquals(0, result.failedCount)
            output = checkNotNull(result.outputDirectory)
        } else {
            val source = root.resolve("images").apply { check(mkdir()) }
            pages.forEachIndexed { i, bytes -> source.resolve("$i.jpg").writeBytes(bytes) }
            val result = try {
                ImageFileMergeOperations.merge(root) {
                    if (interruptScan && it.stage == ImageFileMergeProgress.Stage.SCANNING_DIRECTORIES) {
                        Thread.currentThread().interrupt()
                    }
                }.also { assertEquals(interruptScan, Thread.currentThread().isInterrupted) }
            } finally {
                Thread.interrupted()
            } as ImageFileMergeResult.Completed
            pages.forEachIndexed { i, bytes -> assertArrayEquals(bytes, source.resolve("$i.jpg").readBytes()) }
            assertEquals(result.toString(), 2, result.copiedCount)
            assertEquals(0, result.failedCount)
            output = checkNotNull(result.outputDirectory)
        }
        assertEquals(2, root.listFiles()!!.size)
        assertEquals(listOf("0001.jpg", "0002.jpg"), output.list()!!.sorted())
        pages.forEachIndexed { i, bytes -> assertArrayEquals(bytes, output.resolve("000${i + 1}.jpg").readBytes()) }
    }
}
