package com.example.comiclab.ui.browser

import com.example.comiclab.ui.browser.DirectorySortMetadata
import com.example.comiclab.ui.browser.DirectorySortOrder
import com.example.comiclab.ui.browser.DirectorySortPolicy
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test

class DirectorySortPolicyTest {

    @Test
    fun sizeSortReadsEachEntryMetadataOnceAndKeepsDirectoriesFirst() {
        val directoryZ = File("/library/z")
        val fileB = File("/library/b.cbz")
        val directoryA = File("/library/a")
        val fileA = File("/library/a.cbz")
        val metadataReads = mutableMapOf<File, Int>()
        val metadata = mapOf(
            directoryZ to DirectorySortMetadata(isDirectory = true, name = "z", modifiedAt = 50L, sizeBytes = 0L),
            fileB to DirectorySortMetadata(isDirectory = false, name = "b.cbz", modifiedAt = 10L, sizeBytes = 20L),
            directoryA to DirectorySortMetadata(isDirectory = true, name = "a", modifiedAt = 60L, sizeBytes = 0L),
            fileA to DirectorySortMetadata(isDirectory = false, name = "a.cbz", modifiedAt = 20L, sizeBytes = 30L)
        )

        val sorted = DirectorySortPolicy.sort(
            files = listOf(directoryZ, fileB, directoryA, fileA),
            order = DirectorySortOrder.SIZE_DESC
        ) { file ->
            metadataReads[file] = metadataReads.getOrDefault(file, 0) + 1
            metadata.getValue(file)
        }

        assertEquals(listOf(directoryA, directoryZ, fileA, fileB), sorted)
        assertEquals(mapOf(directoryZ to 1, fileB to 1, directoryA to 1, fileA to 1), metadataReads)
    }

    @Test
    fun modifiedTimeSortUsesNameAsStableTieBreaker() {
        val fileB = File("/library/b.cbz")
        val fileA = File("/library/a.cbz")
        val sorted = DirectorySortPolicy.sort(
            files = listOf(fileB, fileA),
            order = DirectorySortOrder.MODIFIED_DESC
        ) { file ->
            DirectorySortMetadata(
                isDirectory = false,
                name = file.name,
                modifiedAt = 100L,
                sizeBytes = 0L
            )
        }

        assertEquals(listOf(fileA, fileB), sorted)
    }

    @Test
    fun naturalSortOrdersNumbersNumericallyAndKeepsDirectoriesFirst() {
        val dir10 = File("/library/卷10")
        val dir2 = File("/library/卷2")
        val dir1 = File("/library/卷1")
        val file10 = File("/library/第10话.cbz")
        val file2 = File("/library/第2话.cbz")
        val file02 = File("/library/第02话.cbz")
        val fileHugeSmall = File("/library/第999999999999999999999话.cbz")
        val fileHugeLarge = File("/library/第1000000000000000000000话.cbz")
        val input = listOf(fileHugeLarge, dir10, file10, dir2, file2, file02, dir1, fileHugeSmall)
        val metadataReads = mutableMapOf<File, Int>()

        val asc = DirectorySortPolicy.sort(
            files = input,
            order = DirectorySortOrder.NATURAL_ASC
        ) { file ->
            metadataReads[file] = metadataReads.getOrDefault(file, 0) + 1
            DirectorySortMetadata(
                isDirectory = file in setOf(dir1, dir2, dir10),
                name = file.name,
                modifiedAt = 0L,
                sizeBytes = 0L
            )
        }

        assertEquals(
            listOf(dir1, dir2, dir10, file02, file2, file10, fileHugeSmall, fileHugeLarge),
            asc
        )
        assertEquals(input.associateWith { 1 }, metadataReads)

        val desc = DirectorySortPolicy.sort(
            files = input,
            order = DirectorySortOrder.NATURAL_DESC
        ) { file ->
            DirectorySortMetadata(
                isDirectory = file in setOf(dir1, dir2, dir10),
                name = file.name,
                modifiedAt = 0L,
                sizeBytes = 0L
            )
        }

        assertEquals(
            listOf(dir10, dir2, dir1, fileHugeLarge, fileHugeSmall, file10, file2, file02),
            desc
        )
    }

    @Test
    fun naturalSortDiffersFromLexicographicalNameSort() {
        val file2 = File("/library/2.cbz")
        val file10 = File("/library/10.cbz")
        val fileA2 = File("/library/vol2.cbz")
        val fileA10 = File("/library/Vol10.cbz")
        val input = listOf(file10, fileA10, file2, fileA2)
        val reader: (File) -> DirectorySortMetadata = { file ->
            DirectorySortMetadata(isDirectory = false, name = file.name, modifiedAt = 0L, sizeBytes = 0L)
        }

        assertEquals(
            listOf(file10, file2, fileA10, fileA2),
            DirectorySortPolicy.sort(input, DirectorySortOrder.NAME_ASC, reader)
        )
        assertEquals(
            listOf(file2, file10, fileA2, fileA10),
            DirectorySortPolicy.sort(input, DirectorySortOrder.NATURAL_ASC, reader)
        )
        assertEquals(
            listOf(fileA10, fileA2, file10, file2),
            DirectorySortPolicy.sort(input, DirectorySortOrder.NATURAL_DESC, reader)
        )
    }

    @Test
    fun naturalSortNeverViolatesContractOnLargeMixedFullWidthAndAsciiDirectory() {
        val prefixes = listOf("", "A", "a", "第", "卷", "0", "０", "-", ".")
        val cores = listOf("1", "2", "９", "10", "２０", "01", "０１", "A", "b", "１００", "999999999999999999999", "１０００００００００００００００００００００", "٣", "٠٢")
        val files = mutableListOf<File>()
        for (p in prefixes) {
            for (c in cores) {
                files += File("/library/$p$c.cbz")
                files += File("/library/$p$c")
            }
        }
        val reader: (File) -> DirectorySortMetadata = { file ->
            DirectorySortMetadata(isDirectory = !file.name.endsWith(".cbz"), name = file.name, modifiedAt = 0L, sizeBytes = 0L)
        }
        val random = java.util.Random(11L)
        repeat(20) {
            val shuffled = files.shuffled(random)
            val asc = DirectorySortPolicy.sort(shuffled, DirectorySortOrder.NATURAL_ASC, reader)
            val desc = DirectorySortPolicy.sort(shuffled, DirectorySortOrder.NATURAL_DESC, reader)
            val ascDirs = asc.filter { !it.name.endsWith(".cbz") }
            val ascFiles = asc.filter { it.name.endsWith(".cbz") }
            val descDirs = desc.filter { !it.name.endsWith(".cbz") }
            val descFiles = desc.filter { it.name.endsWith(".cbz") }
            assertEquals(ascDirs.reversed(), descDirs)
            assertEquals(ascFiles.reversed(), descFiles)
        }

        val cycleInput = listOf(File("/library/A.cbz"), File("/library/10.cbz"), File("/library/９.cbz"))
        assertEquals(
            listOf("９.cbz", "10.cbz", "A.cbz"),
            DirectorySortPolicy.sort(cycleInput, DirectorySortOrder.NATURAL_ASC, reader).map { it.name }
        )
        assertEquals(
            listOf("A.cbz", "10.cbz", "９.cbz"),
            DirectorySortPolicy.sort(cycleInput, DirectorySortOrder.NATURAL_DESC, reader).map { it.name }
        )
    }
}
