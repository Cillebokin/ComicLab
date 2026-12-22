package com.example.comiclab.core.organize

import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MergeFileSafetyTest {
    @get:Rule val files = TemporaryFolder()

    private fun merge(comic: Boolean, guard: (File) -> Boolean): File {
        val root = files.newFolder("source")
        val source = if (comic) {
            File(root, "pages.cbz").apply {
                ZipOutputStream(outputStream()).use {
                    it.putNextEntry(ZipEntry("page.jpg"))
                    it.write("image".toByteArray())
                }
            }
        } else {
            File(root, "pages").apply { mkdir() }.resolve("page.jpg").apply { writeText("image") }
        }
        val before = source.readBytes()
        val result = if (comic) {
            val r = ComicMergeOperations.merge(root, canUsePath = guard) {} as ComicMergeResult.Completed
            Triple(r.outputDirectory, r.copiedCount, r.failedCount)
        } else {
            val r = ImageFileMergeOperations.merge(root, canUsePath = guard) {} as ImageFileMergeResult.Completed
            Triple(r.outputDirectory, r.copiedCount, r.failedCount)
        }
        assertArrayEquals(before, source.readBytes())
        assertEquals(0, result.second)
        assertEquals(1, result.third)
        return checkNotNull(result.first)
    }

    private fun replaceStage(comic: Boolean, afterWrite: Boolean, allow: Boolean) {
        val other = files.newFile("unrelated").apply { writeText("other") }
        var replacement: File? = null
        val output = merge(comic) { path ->
            if (replacement == null && path.extension == "tmp" && (path.length() > 0) == afterWrite) {
                Files.move(other.toPath(), path.toPath(), StandardCopyOption.REPLACE_EXISTING)
                replacement = path
                allow
            } else true
        }
        val preserved = checkNotNull(replacement)
        assertTrue("replacement deleted", preserved.isFile)
        assertEquals("other", preserved.readText())
        assertEquals(listOf(preserved), output.listFiles()!!.toList())
    }

    @Test fun comicDoesNotOverwriteOccupiedStage() = replaceStage(true, false, true)
    @Test fun imageDoesNotOverwriteOccupiedStage() = replaceStage(false, false, true)
    @Test fun comicDoesNotPublishReplacement() = replaceStage(true, true, true)
    @Test fun imageDoesNotPublishReplacement() = replaceStage(false, true, true)
    @Test fun comicDoesNotDeleteReplacementOnDenial() = replaceStage(true, true, false)
    @Test fun imageDoesNotDeleteReplacementOnDenial() = replaceStage(false, true, false)

    private fun existingTarget(comic: Boolean) {
        var staged = false
        val output = merge(comic) { path ->
            if (path.extension == "tmp" && path.length() > 0 && !staged) {
                val target = path.parentFile.resolve("0001.jpg")
                check(target.createNewFile())
                target.writeText("other")
                staged = true
            }
            true
        }
        assertTrue(staged)
        assertEquals("other", output.listFiles()!!.single().readText())
        assertEquals("0001.jpg", output.listFiles()!!.single().name)
    }

    @Test fun comicPreservesTargetCreatedAtPublication() = existingTarget(true)
    @Test fun imagePreservesTargetCreatedAtPublication() = existingTarget(false)

    @Test fun comicContinuesAfterOccupiedNumber() = occupiedNumber(true)
    @Test fun imageContinuesAfterOccupiedNumber() = occupiedNumber(false)

    private fun occupiedNumber(comic: Boolean) {
        val root = files.newFolder("numbering")
        if (comic) {
            ZipOutputStream(root.resolve("pages.cbz").outputStream()).use { zip ->
                for (i in 1..3) {
                    zip.putNextEntry(ZipEntry("$i.jpg"))
                    zip.write("page$i".toByteArray())
                }
            }
        } else {
            val pages = root.resolve("pages").apply { mkdir() }
            for (i in 1..3) pages.resolve("$i.jpg").writeText("page$i")
        }
        var occupied = false
        val guard: (File) -> Boolean = { file ->
            if (!occupied && file.extension == "tmp" && file.length() > 0) {
                occupied = true
                file.parentFile.resolve("0001.jpg").writeText("other")
                file.parentFile.resolve("0002.jpg").writeText("also other")
            }
            true
        }
        val (output, copied, failed) = if (comic) {
            val result = ComicMergeOperations.merge(root, canUsePath = guard) {} as ComicMergeResult.Completed
            Triple(result.outputDirectory!!, result.copiedCount, result.failedCount)
        } else {
            val result = ImageFileMergeOperations.merge(root, canUsePath = guard) {} as ImageFileMergeResult.Completed
            Triple(result.outputDirectory!!, result.copiedCount, result.failedCount)
        }
        assertTrue(occupied)
        assertEquals(2, copied)
        assertEquals(1, failed)
        assertEquals(listOf("other", "also other", "page2", "page3"),
            output.listFiles()!!.sortedBy { it.name }.map { it.readText() })
        assertEquals(listOf("0001.jpg", "0002.jpg", "0003.jpg", "0004.jpg"), output.list()!!.sorted())
    }

    @Test fun stageSwappedAtPublicationDoesNotExposeEmptyFile() {
        val dir = files.newFolder("swap-before-link")
        val source = files.newFile("source.jpg").apply { writeText("image") }
        val other = files.newFile("empty")
        var swapped = false
        var replacement: File? = null
        val target = object : File(dir, "0001.jpg") {
            override fun toPath(): Path {
                val path = super.toPath()
                val stage = dir.listFiles()!!.singleOrNull()
                if (!swapped && !exists() && stage != null && stage.length() > 0) {
                    Files.move(other.toPath(), stage.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    replacement = stage
                    swapped = true
                }
                return path
            }
        }
        assertFalse(ImageFileMergeOperations.copyImageFileToTarget(source, target))
        assertTrue(swapped)
        assertFalse(target.exists())
        assertEquals(replacement, dir.listFiles()!!.single())
        assertEquals(0L, dir.listFiles()!!.single().length())
        assertEquals("image", source.readText())
    }

    @Test fun comicDoesNotClearAdjacentPartFiles() {
        var part: File? = null
        val output = merge(true) { path ->
            if (path.extension == "tmp" && part == null) {
                part = File(path.path + ".part").apply { writeText("unrelated") }
            }
            path.extension != "tmp" || path.length() == 0L
        }
        assertEquals("unrelated", checkNotNull(part).readText())
        assertEquals(listOf(part), output.listFiles()!!.toList())
    }

    private fun failDuringWrite(failure: IOException) {
        val source = files.newFile("source.jpg").apply { writeText("source bytes") }
        val directory = files.newFolder("output")
        val target = directory.resolve("0001.jpg")
        val success = writeMergedImage(source, target, ".comiclab-merge-", { true }) { stream ->
            stream.write("partial".toByteArray())
            throw failure
        }
        assertFalse(success)
        assertEquals("source bytes", source.readText())
        assertTrue(directory.listFiles()!!.isEmpty())
    }

    @Test fun interruptedWriteCleansOnlyItsPartialOutput() = failDuringWrite(InterruptedIOException())

    @Test fun outOfSpaceDoesNotPublishPartialOutput() = failDuringWrite(IOException("ENOSPC"))

    @Test fun failedWriterCannotCleanUpAReplacementAtTheSamePath() {
        val directory = files.newFolder("failure")
        val other = files.newFile("unrelated").apply { writeText("other") }
        val source = files.newFile("source.jpg").apply { writeText("image") }
        val target = directory.resolve("0001.jpg")
        val success = writeMergedImage(source, target, ".comiclab-merge-", { true }) {
            it.write("image".toByteArray())
            Files.move(other.toPath(), directory.listFiles()!!.single().toPath(), StandardCopyOption.REPLACE_EXISTING)
            throw IOException("ENOSPC")
        }
        assertFalse(success)
        assertFalse(target.exists())
        assertEquals("image", source.readText())
        assertEquals("other", directory.listFiles()!!.single().readText())
    }

    @Test fun fallbackDoesNotOverwriteTargetReplacedBeforePublication() {
        val directory = files.newFolder("publication")
        val source = files.newFile("source.jpg").apply { writeText("image") }
        val other = files.newFile("unrelated").apply { writeText("other") }
        val target = directory.resolve("0001.jpg")
        var replaced = false
        val copied = ImageFileMergeOperations.copyImageFileToTarget(source, target) {
            if (it == target && !replaced &&
                directory.listFiles()!!.any { entry -> entry.extension == "tmp" && entry.length() > 0 }
            ) {
                if (!target.exists()) target.writeText("previous occupant")
                Files.move(other.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                replaced = true
            }
            true
        }
        assertTrue(replaced)
        assertFalse(copied)
        assertEquals("image", source.readText())
        assertEquals("other", directory.listFiles()!!.single().readText())
    }

    @Test fun neverExposesFinalNameDuringCopyOrCallsCleanupOnIt() {
        val directory = files.newFolder("complete-only")
        val source = files.newFile("source.jpg").apply { writeText("image") }
        var exposed = false
        val target = object : File(directory, "0001.jpg") {
            override fun delete(): Boolean = error("cleanup must never touch the final pathname")
        }
        val copied = ImageFileMergeOperations.copyImageFileToTarget(source, target) {
            if (it == target && it.exists()) exposed = true
            !exposed
        }
        assertFalse(exposed)
        assertTrue(copied)
        assertEquals("image", target.readText())
        assertEquals(listOf(target), directory.listFiles()!!.toList())
    }

    @Test fun failedFinalCheckPreservesReplacementAndChangesToTheLinkedStage() {
        val directory = files.newFolder("after-link")
        val source = files.newFile("source.jpg").apply { writeText("image") }
        val other = files.newFile("other").apply { writeText("newer") }
        var swapped = false
        val target = object : File(directory, "0001.jpg") {
            override fun toPath(): Path {
                val path = super.toPath()
                if (!swapped && exists()) {
                    appendText("more")
                    Files.move(other.toPath(), path, StandardCopyOption.REPLACE_EXISTING)
                    swapped = true
                }
                return path
            }
        }
        assertFalse(ImageFileMergeOperations.copyImageFileToTarget(source, target))
        assertTrue(swapped)
        assertEquals("image", source.readText())
        assertEquals("newer", target.readText())
        assertEquals("imagemore", directory.listFiles()!!.single { it != target }.readText())
    }

    @Test fun otherChannelLockDoesNotAbortTheMergeOrDeleteItsFile() {
        val directory = files.newFolder("locked-stage")
        val source = files.newFile("source.jpg").apply { writeText("image") }
        val target = directory.resolve("0001.jpg")
        var locked: FileChannel? = null
        try {
            val copied = ImageFileMergeOperations.copyImageFileToTarget(source, target) {
                if (it.extension == "tmp" && it.length() > 0 && locked == null) {
                    locked = FileChannel.open(it.toPath()).also { ch -> ch.lock(0L, 1L, true) }
                }
                true
            }
            assertFalse(copied)
        } finally {
            locked?.close()
        }
        assertFalse(target.exists())
        assertEquals("image", directory.listFiles()!!.single().readText())
    }

    @Test fun failedWritePreservesOtherWritersBytesEvenOnTheSameFile() {
        val dir = files.newFolder("changed-stage")
        val source = files.newFile("source.jpg").apply { writeText("image") }
        val target = dir.resolve("0001.jpg")
        val success = writeMergedImage(source, target, ".comiclab-merge-", { true }) { out ->
            out.write("image".toByteArray())
            dir.listFiles()!!.single().writeText("other")
            throw IOException("write failed")
        }
        assertFalse(success)
        assertFalse(target.exists())
        assertEquals("other", dir.listFiles()!!.single().readText())
    }

    @Test fun interruptedChecksumStillRemovesOwnedPage() = interruptCleanup(afterMove = false)

    @Test fun interruptedSecondChecksumDoesNotLeaveIsolatedPage() = interruptCleanup(afterMove = true)

    @Test fun interruptedChecksumRechecksIdentityEvenForIdenticalReplacement() =
        interruptCleanup(afterMove = false, replace = true)

    private fun interruptCleanup(afterMove: Boolean, replace: Boolean = false) {
        val directory = files.newFolder("withdraw")
        val original = directory.resolve("0001.jpg").apply { writeText("page") }
        val checksum = CRC32().apply { update(original.readBytes()) }.value
        val replacement = if (replace) files.newFile("other").apply { writeText("page") } else null
        var firstLookup = true
        val page = object : File(original.path) {
            override fun getParentFile(): File {
                // 构造隔离路径时，原页已完成第一次校验。
                if (afterMove) Thread.currentThread().interrupt()
                return directory
            }

            override fun toPath(): Path {
                val path = super.toPath()
                if (firstLookup) {
                    firstLookup = false
                    if (!afterMove) Thread.currentThread().interrupt()
                } else if (replacement != null && replacement.exists()) {
                    Files.move(replacement.toPath(), path, StandardCopyOption.REPLACE_EXISTING)
                }
                return path
            }
        }
        try {
            FileChannel.open(original.toPath()).use { it.discardMergeStage(page, checksum) }
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
        if (replacement == null) {
            assertTrue(directory.list()!!.isEmpty())
        } else {
            assertFalse(replacement.exists())
            assertEquals(listOf(original), directory.listFiles()!!.toList())
            assertEquals("page", original.readText())
        }
    }

    @Test fun cleanupRechecksFileReplacedBetweenOwnershipCheckAndMove() {
        val directory = files.newFolder("cleanup-race")
        val other = files.newFile("other").apply { writeText("replacement") }
        val original = directory.resolve("pending.tmp").apply { writeText("image") }
        var calls = 0
        val stage = object : File(original.path) {
            override fun toPath(): Path {
                val path = super.toPath()
                if (++calls == 2) Files.move(other.toPath(), path, StandardCopyOption.REPLACE_EXISTING)
                return path
            }
        }
        FileChannel.open(original.toPath()).use { it.discardMergeStage(stage, null) }
        assertFalse(other.exists())
        assertEquals("replacement", directory.listFiles()!!.single().readText())
    }

    @Test fun existingLockOnOriginalDoesNotProveOwnershipOfReplacement() {
        val stage = files.newFile("page.tmp").apply { writeText("image") }
        val other = files.newFile("other").apply { writeText("other") }
        FileChannel.open(stage.toPath()).use { original ->
            original.lock(0L, 1L, true).use {
                Files.move(other.toPath(), stage.toPath(), StandardCopyOption.REPLACE_EXISTING)
                original.discardMergeStage(stage, null)
            }
        }
        assertEquals("other", stage.readText())
    }

    @Test fun denialDoesNotDeleteBytesAppendedByAnotherWriter() {
        val directory = files.newFolder("changed-after-write")
        val source = files.newFile("source.jpg").apply { writeText("image") }
        val target = directory.resolve("0001.jpg")
        val copied = ImageFileMergeOperations.copyImageFileToTarget(source, target) {
            if (it.extension == "tmp" && it.length() > 0) {
                it.appendText("more")
                false
            } else true
        }
        assertFalse(copied)
        assertFalse(target.exists())
        assertEquals("imagemore", directory.listFiles()!!.single().readText())
    }

    @Test fun threadInterruptedDuringWriteKeepsFlagAndRemovesPartialFile() {
        val source = files.newFile("source.jpg").apply { writeText("bytes") }
        val directory = files.newFolder("output")
        try {
            val success = writeMergedImage(source, directory.resolve("0001.jpg"), ".comiclab-merge-", { true }) {
                it.write(1)
                Thread.currentThread().interrupt()
                it.write(2)
                true
            }
            assertFalse(success)
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
        assertEquals("bytes", source.readText())
        assertTrue(directory.listFiles()!!.isEmpty())
    }

    @Test fun emptyOutputIsNotPublished() {
        val dir = files.newFolder("empty-output")
        assertFalse(writeMergedImage(files.newFile("source"), dir.resolve("0001.jpg"), ".comiclab-merge-", { true }) { true })
        assertTrue(dir.listFiles()!!.isEmpty())
    }
}
