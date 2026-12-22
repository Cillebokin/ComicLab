package com.example.comiclab.ebook.mobi

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import kotlin.math.min
import com.example.comiclab.core.diagnostics.ReaderFailureLog
import com.example.comiclab.ebook.EbookContentLimits
import com.example.comiclab.ebook.EbookContentLimitException
import com.example.comiclab.ebook.checkEbookCancellation
import java.util.concurrent.CancellationException

class MobiParser internal constructor(
    private val limits: EbookContentLimits = EbookContentLimits.forHeap(),
    private val failureLog: ReaderFailureLog
) {
    constructor(limits: EbookContentLimits = EbookContentLimits.forHeap()) : this(limits, ReaderFailureLog.redacted)

    fun parse(file: File, untitledBookTitle: String = "未命名电子书"): ParsedMobi {
        checkEbookCancellation()
        if (!file.isFile || !file.canRead() || file.length() <= 0L) {
            throw MobiParseException(MobiParseError.INVALID_FILE, "MOBI file is not readable")
        }

        return try {
            RandomAccessFile(file, "r").use { randomAccessFile ->
                parseFile(file, randomAccessFile, untitledBookTitle)
            }
        } catch (error: MobiParseException) {
            throw error
        } catch (error: IOException) {
            throw MobiParseException(
                MobiParseError.TRUNCATED_FILE,
                "Unable to read MOBI records",
                error
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: EbookContentLimitException) {
            throw error
        } catch (error: RuntimeException) {
            throw MobiParseException(
                MobiParseError.INVALID_FILE,
                "Unable to parse MOBI file",
                error
            )
        }
    }

    private fun parseFile(
        file: File,
        randomAccessFile: RandomAccessFile,
        untitledBookTitle: String
    ): ParsedMobi {
        val records = readRecordTable(randomAccessFile)
        val headerRecord = readRecord(randomAccessFile, records.first())
        if (headerRecord.size < MOBI_HEADER_OFFSET + MOBI_MIN_HEADER_LENGTH) {
            throw MobiParseException(
                MobiParseError.TRUNCATED_FILE,
                "MOBI header record is too short"
            )
        }

        val compression = readUnsignedShort(headerRecord, PALMDOC_COMPRESSION_OFFSET)
        val textLength = readUnsignedInt(headerRecord, PALMDOC_TEXT_LENGTH_OFFSET)
        val textRecordCount = readUnsignedShort(headerRecord, PALMDOC_RECORD_COUNT_OFFSET)
        val encryptionType = readUnsignedShort(headerRecord, PALMDOC_ENCRYPTION_OFFSET)

        if (!headerRecord.copyOfRange(MOBI_HEADER_OFFSET, MOBI_HEADER_OFFSET + 4)
                .contentEquals(MOBI_MAGIC.toByteArray(StandardCharsets.US_ASCII))) {
            throw MobiParseException(
                MobiParseError.INVALID_MOBI_HEADER,
                "MOBI magic is missing"
            )
        }

        val mobiHeaderLength = readUnsignedInt(headerRecord, MOBI_HEADER_LENGTH_OFFSET)
        if (mobiHeaderLength < MOBI_MIN_HEADER_LENGTH ||
            MOBI_HEADER_OFFSET + mobiHeaderLength > headerRecord.size
        ) {
            throw MobiParseException(
                MobiParseError.INVALID_MOBI_HEADER,
                "MOBI header length is invalid"
            )
        }

        val mobiFormatVersion = readUnsignedInt(headerRecord, MOBI_FORMAT_VERSION_OFFSET)
        val trailingDataFlags = if (mobiHeaderLength >= 0xE4 && mobiFormatVersion >= 5) {
            readOptionalUnsignedShort(headerRecord, MOBI_TRAILING_DATA_FLAGS_OFFSET) ?: 0
        } else {
            0
        }
        val kf8HeaderRecordIndex = if (mobiFormatVersion >= KF8_FORMAT_VERSION) {
            0
        } else {
            findKf8HeaderRecord(randomAccessFile, records)
        }
        if (kf8HeaderRecordIndex != null) {
            return parseKf8File(
                file = file,
                randomAccessFile = randomAccessFile,
                records = records,
                headerRecordIndex = kf8HeaderRecordIndex,
                untitledBookTitle = untitledBookTitle
            )
        }

        val drmOffset = readOptionalUnsignedInt(headerRecord, MOBI_DRM_OFFSET)
        if (encryptionType != 0 || (drmOffset != null && drmOffset != 0L && drmOffset != UINT32_MAX)) {
            throw MobiParseException(
                MobiParseError.DRM_PROTECTED,
                "DRM protected MOBI files are not supported"
            )
        }

        if (compression != COMPRESSION_NONE && compression != COMPRESSION_PALMDOC) {
            throw MobiParseException(
                MobiParseError.UNSUPPORTED_COMPRESSION,
                "MOBI compression $compression is not supported"
            )
        }

        val declaredFirstImageRecord = readOptionalUnsignedInt(headerRecord, MOBI_FIRST_IMAGE_OFFSET)
            ?.takeUnless { it == UINT32_MAX }
            ?.takeIf { it < records.size.toLong() }
            ?.toInt()
        val firstContentRecord = readOptionalUnsignedShort(
            headerRecord,
            MOBI_FIRST_CONTENT_RECORD_OFFSET
        )?.takeIf { it > 0 } ?: 1
        val encoding = readUnsignedInt(headerRecord, MOBI_ENCODING_OFFSET)
        val charset = mobiCharset(encoding)
        val fullNameOffset = readUnsignedInt(headerRecord, MOBI_FULL_NAME_OFFSET).toInt()
        val fullNameLength = readUnsignedInt(headerRecord, MOBI_FULL_NAME_LENGTH_OFFSET).toInt()

        val exth = readExthMetadata(headerRecord, mobiHeaderLength.toInt(), charset)
        val fallbackTitle = readMetadataString(
            headerRecord,
            fullNameOffset,
            fullNameLength,
            charset
        )
        val title = exth.title?.takeIf { it.isNotBlank() }
            ?: fallbackTitle?.takeIf { it.isNotBlank() }
            ?: file.nameWithoutExtension.ifBlank { untitledBookTitle }
        val author = exth.author?.takeIf { it.isNotBlank() }

        val textRecordsStart = firstContentRecord
        val textRecordsEnd = textRecordsStart + textRecordCount
        if (textRecordsEnd > records.size) {
            throw MobiParseException(
                MobiParseError.TRUNCATED_FILE,
                "MOBI text records are incomplete"
            )
        }
        val firstImageRecord = declaredFirstImageRecord
            ?: textRecordsEnd.takeIf { it in records.indices }

        val boundedTextBytes = readTextContent(
            randomAccessFile = randomAccessFile,
            records = records,
            textRecordsStart = textRecordsStart,
            textRecordCount = textRecordCount,
            compression = compression,
            textLength = textLength,
            trailingDataFlags = trailingDataFlags
        )
        val content = decodeText(boundedTextBytes, charset)
        if (content.isBlank()) {
            throw MobiParseException(MobiParseError.EMPTY_BOOK, "MOBI does not contain readable text")
        }

        val resourcesResult = readResources(
            randomAccessFile = randomAccessFile,
            records = records,
            firstImageRecord = firstImageRecord,
            coverOffset = exth.coverOffset
        )
        val chapters = extractChapters(content, title)
        val book = MobiBook(
            title = title,
            author = author,
            chapters = chapters,
            resources = resourcesResult.resources,
            coverResourceId = resourcesResult.coverResourceId
        )

        return ParsedMobi(
            book = book,
            resourceRecords = resourcesResult.records,
            sourceFile = file
        )
    }

    private fun parseKf8File(
        file: File,
        randomAccessFile: RandomAccessFile,
        records: List<Record>,
        headerRecordIndex: Int,
        untitledBookTitle: String
    ): ParsedMobi {
        val headerRecord = readRecord(randomAccessFile, records[headerRecordIndex])
        if (headerRecord.size < KF8_MIN_HEADER_RECORD_SIZE) {
            throw MobiParseException(
                MobiParseError.TRUNCATED_FILE,
                "KF8 header record is too short"
            )
        }
        if (!headerRecord.copyOfRange(MOBI_HEADER_OFFSET, MOBI_HEADER_OFFSET + 4)
                .contentEquals(MOBI_MAGIC.toByteArray(StandardCharsets.US_ASCII))
        ) {
            throw MobiParseException(
                MobiParseError.INVALID_MOBI_HEADER,
                "KF8 MOBI magic is missing"
            )
        }

        val mobiHeaderLength = readUnsignedInt(headerRecord, MOBI_HEADER_LENGTH_OFFSET)
        if (mobiHeaderLength < MOBI_MIN_HEADER_LENGTH ||
            MOBI_HEADER_OFFSET + mobiHeaderLength > headerRecord.size
        ) {
            throw MobiParseException(
                MobiParseError.INVALID_MOBI_HEADER,
                "KF8 header length is invalid"
            )
        }

        val compression = readUnsignedShort(headerRecord, PALMDOC_COMPRESSION_OFFSET)
        val textLength = readUnsignedInt(headerRecord, PALMDOC_TEXT_LENGTH_OFFSET)
        val textRecordCount = readUnsignedShort(headerRecord, PALMDOC_RECORD_COUNT_OFFSET)
        val encryptionType = readUnsignedShort(headerRecord, PALMDOC_ENCRYPTION_OFFSET)
        val mobiFormatVersion = readUnsignedInt(headerRecord, MOBI_FORMAT_VERSION_OFFSET)
        val trailingDataFlags = if (mobiHeaderLength >= 0xE4 && mobiFormatVersion >= 5) {
            readOptionalUnsignedShort(headerRecord, MOBI_TRAILING_DATA_FLAGS_OFFSET) ?: 0
        } else {
            0
        }
        val drmOffset = readOptionalUnsignedInt(headerRecord, MOBI_DRM_OFFSET)
        if (encryptionType != 0 || (drmOffset != null && drmOffset != 0L && drmOffset != UINT32_MAX)) {
            throw MobiParseException(
                MobiParseError.DRM_PROTECTED,
                "DRM protected KF8 files are not supported"
            )
        }
        if (compression != COMPRESSION_NONE && compression != COMPRESSION_PALMDOC) {
            throw MobiParseException(
                MobiParseError.UNSUPPORTED_COMPRESSION,
                "KF8 compression $compression is not supported"
            )
        }

        val textRecordsStart = headerRecordIndex + 1
        val textRecordsEnd = textRecordsStart + textRecordCount
        if (textRecordsStart !in records.indices || textRecordsEnd > records.size) {
            throw MobiParseException(
                MobiParseError.TRUNCATED_FILE,
                "KF8 text records are incomplete"
            )
        }

        val encoding = readUnsignedInt(headerRecord, MOBI_ENCODING_OFFSET)
        val charset = mobiCharset(encoding)
        val fullNameOffset = readUnsignedInt(headerRecord, MOBI_FULL_NAME_OFFSET).toInt()
        val fullNameLength = readUnsignedInt(headerRecord, MOBI_FULL_NAME_LENGTH_OFFSET).toInt()
        val exth = readExthMetadata(headerRecord, mobiHeaderLength.toInt(), charset)
        val fallbackTitle = readMetadataString(
            headerRecord,
            fullNameOffset,
            fullNameLength,
            charset
        )
        val title = exth.title?.takeIf { it.isNotBlank() }
            ?: fallbackTitle?.takeIf { it.isNotBlank() }
            ?: file.nameWithoutExtension.ifBlank { untitledBookTitle }
        val author = exth.author?.takeIf { it.isNotBlank() }

        val textBytes = readTextContent(
            randomAccessFile = randomAccessFile,
            records = records,
            textRecordsStart = textRecordsStart,
            textRecordCount = textRecordCount,
            compression = compression,
            textLength = textLength,
            trailingDataFlags = trailingDataFlags
        )
        val kf8Content = Kf8Parser(failureLog).parse(
            rawMarkup = textBytes,
            charset = charset,
            header = headerRecord,
            headerRecordIndex = headerRecordIndex,
            totalRecordCount = records.size,
            readRecord = { recordIndex -> readRecord(randomAccessFile, records[recordIndex]) }
        )
        if (kf8Content.documents.none(String::isNotBlank)) {
            throw MobiParseException(
                MobiParseError.EMPTY_BOOK,
                "KF8 does not contain readable text"
            )
        }

        val kf8FirstImageRecord = resolveKf8RecordIndex(
            value = readOptionalUnsignedInt(headerRecord, MOBI_FIRST_IMAGE_OFFSET),
            headerRecordIndex = headerRecordIndex,
            recordCount = records.size
        )
        var resourcesResult = readResources(
            randomAccessFile = randomAccessFile,
            records = records,
            firstImageRecord = kf8FirstImageRecord,
            coverOffset = exth.coverOffset
        )
        if (headerRecordIndex > 0) {
            // Dual-format MOBI files keep the actual image records in the
            // legacy resource section before the KF8 boundary. The KF8
            // first-image field can point to FDST/FLIS/FCIS records instead.
            val legacyHeaderRecord = readRecord(randomAccessFile, records.first())
            val legacyFirstImageRecord = readOptionalUnsignedInt(
                legacyHeaderRecord,
                MOBI_FIRST_IMAGE_OFFSET
            )
                ?.takeUnless { it == UINT32_MAX }
                ?.takeIf { it < records.size.toLong() }
                ?.toInt()
            val legacyResourcesResult = readResources(
                randomAccessFile = randomAccessFile,
                records = records,
                firstImageRecord = legacyFirstImageRecord,
                coverOffset = exth.coverOffset
            )
            if (legacyResourcesResult.resources.size > resourcesResult.resources.size) {
                resourcesResult = legacyResourcesResult
            }
        }
        limits.checkBookChars(kf8Content.documents.sumOf { it.length.toLong() })
        var chapterChars = 0L
        val chapters = kf8Content.documents
            .flatMap { document ->
                extractChapters(document, title).also { chapters ->
                    chapterChars += chapters.sumOf { it.html.length.toLong() }
                    limits.checkBookChars(chapterChars)
                }
            }
            .mapIndexed { index, chapter -> chapter.copy(index = index) }
        if (chapters.isEmpty()) {
            throw MobiParseException(MobiParseError.EMPTY_BOOK, "KF8 contains no readable chapters")
        }

        val book = MobiBook(
            title = title,
            author = author,
            chapters = chapters,
            resources = resourcesResult.resources,
            coverResourceId = resourcesResult.coverResourceId,
            stylesheet = kf8Content.stylesheet
        )
        return ParsedMobi(
            book = book,
            resourceRecords = resourcesResult.records,
            sourceFile = file
        )
    }

    private fun findKf8HeaderRecord(
        randomAccessFile: RandomAccessFile,
        records: List<Record>
    ): Int? {
        for (recordIndex in 1 until records.size) {
            checkEbookCancellation()
            val boundary = readRecord(randomAccessFile, records[recordIndex - 1])
            if (!boundary.contentEquals(KF8_BOUNDARY)) {
                continue
            }
            val candidate = readRecord(randomAccessFile, records[recordIndex])
            if (candidate.size < MOBI_HEADER_OFFSET + MOBI_MIN_HEADER_LENGTH ||
                !candidate.copyOfRange(MOBI_HEADER_OFFSET, MOBI_HEADER_OFFSET + 4)
                    .contentEquals(MOBI_MAGIC.toByteArray(StandardCharsets.US_ASCII))
            ) {
                continue
            }
            val version = readOptionalUnsignedInt(candidate, MOBI_FORMAT_VERSION_OFFSET)
            if (version != null && version >= KF8_FORMAT_VERSION) {
                return recordIndex
            }
        }
        return null
    }

    private fun resolveKf8RecordIndex(
        value: Long?,
        headerRecordIndex: Int,
        recordCount: Int
    ): Int? {
        if (value == null || value == UINT32_MAX || value > Int.MAX_VALUE) {
            return null
        }
        val relativeIndex = headerRecordIndex + value.toInt()
        if (relativeIndex in 0 until recordCount) {
            return relativeIndex
        }
        return value.toInt().takeIf { it in 0 until recordCount }
    }

    private fun readTextContent(
        randomAccessFile: RandomAccessFile,
        records: List<Record>,
        textRecordsStart: Int,
        textRecordCount: Int,
        compression: Int,
        textLength: Long,
        trailingDataFlags: Int
    ): ByteArray {
        val textBytes = ByteArrayOutputStream(
            minOf(textLength.toIntOrMax(), MAX_INITIAL_TEXT_CAPACITY, limits.maxEntryBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        )
        val textRecordsEnd = textRecordsStart + textRecordCount
        for (recordIndex in textRecordsStart until textRecordsEnd) {
            checkEbookCancellation()
            val compressedText = trimTrailingData(
                data = readRecord(randomAccessFile, records[recordIndex]),
                flags = trailingDataFlags
            )
            val decodedText = when (compression) {
                COMPRESSION_NONE -> compressedText
                COMPRESSION_PALMDOC -> PalmDocDecompressor.decompress(compressedText, limits.maxEntryBytes)
                else -> error("validated compression type")
            }
            limits.checkEntryBytes(textBytes.size().toLong() + decodedText.size)
            textBytes.write(decodedText)
        }

        val allTextBytes = textBytes.toByteArray()
        return if (textLength > 0 && textLength < allTextBytes.size.toLong()) {
            allTextBytes.copyOf(textLength.toInt())
        } else {
            allTextBytes
        }
    }

    /**
     * MOBI can append per-record data after the compressed text. The header
     * flags describe how many variable-width trailer entries are present and
     * whether a multibyte trailer is present. These bytes must be removed
     * before PalmDOC decompression; otherwise they become part of the RawML
     * stream and invalidate KF8 skeleton/fragment offsets.
     */
    private fun trimTrailingData(data: ByteArray, flags: Int): ByteArray {
        if (data.isEmpty() || flags == 0) {
            return data
        }

        var trimmed = data
        val trailerCount = (flags ushr 1).countOneBits()
        repeat(trailerCount) {
            val trailerLength = readTrailingDataLength(trimmed) ?: return trimmed
            if (trailerLength > trimmed.size) {
                return trimmed
            }
            trimmed = trimmed.copyOf(trimmed.size - trailerLength)
        }

        if (flags and 1 != 0 && trimmed.isNotEmpty()) {
            val trailerLength = (trimmed.last().toInt() and 0x03) + 1
            if (trailerLength <= trimmed.size) {
                trimmed = trimmed.copyOf(trimmed.size - trailerLength)
            }
        }
        return trimmed
    }

    private fun readTrailingDataLength(data: ByteArray): Int? {
        if (data.size < 4) {
            return null
        }

        var length = 0
        for (index in data.size - 4 until data.size) {
            val value = data[index].toInt() and 0xFF
            if (value and 0x80 != 0) {
                length = 0
            }
            length = (length shl 7) or (value and 0x7F)
        }
        return length.takeIf { it > 0 }
    }

    private fun readRecordTable(randomAccessFile: RandomAccessFile): List<Record> {
        val fileLength = randomAccessFile.length()
        if (fileLength < PALMDB_RECORD_TABLE_OFFSET) {
            throw MobiParseException(MobiParseError.TRUNCATED_FILE, "PalmDB header is incomplete")
        }

        randomAccessFile.seek(PALMDB_RECORD_COUNT_OFFSET.toLong())
        val recordCount = randomAccessFile.readUnsignedShort()
        val tableEnd = PALMDB_RECORD_TABLE_OFFSET.toLong() + recordCount * PALMDB_RECORD_ENTRY_SIZE
        if (recordCount <= 0 || tableEnd > fileLength) {
            throw MobiParseException(MobiParseError.INVALID_RECORD, "PalmDB record table is invalid")
        }

        val offsets = ArrayList<Long>(recordCount)
        randomAccessFile.seek(PALMDB_RECORD_TABLE_OFFSET.toLong())
        repeat(recordCount) {
            checkEbookCancellation()
            val offset = randomAccessFile.readInt().toLong() and UINT32_MAX
            randomAccessFile.skipBytes(4)
            if (offset < tableEnd || offset >= fileLength) {
                throw MobiParseException(MobiParseError.INVALID_RECORD, "PalmDB record offset is invalid")
            }
            if (offsets.lastOrNull()?.let { offset <= it } == true) {
                throw MobiParseException(MobiParseError.INVALID_RECORD, "PalmDB record offsets are not ordered")
            }
            offsets += offset
        }

        return offsets.mapIndexed { index, offset ->
            checkEbookCancellation()
            val end = offsets.getOrNull(index + 1) ?: fileLength
            val length = end - offset
            if (length <= 0L || length > Int.MAX_VALUE) {
                throw MobiParseException(MobiParseError.INVALID_RECORD, "PalmDB record length is invalid")
            }
            Record(index = index, offset = offset, length = length.toInt())
        }
    }

    private fun readRecord(randomAccessFile: RandomAccessFile, record: Record): ByteArray {
        checkEbookCancellation()
        limits.checkEntryBytes(record.length.toLong())
        val bytes = ByteArray(record.length)
        randomAccessFile.seek(record.offset)
        readRecordBytes(randomAccessFile, bytes)
        return bytes
    }

    private fun readRecordBytes(file: RandomAccessFile, bytes: ByteArray) {
        var offset = 0
        while (offset < bytes.size) {
            checkEbookCancellation()
            val count = minOf(8192, bytes.size - offset)
            file.readFully(bytes, offset, count)
            offset += count
        }
        checkEbookCancellation()
    }

    private fun readExthMetadata(
        headerRecord: ByteArray,
        mobiHeaderLength: Int,
        charset: Charset
    ): ExthMetadata {
        val exthFlags = readOptionalUnsignedInt(headerRecord, MOBI_EXTH_FLAGS_OFFSET) ?: return ExthMetadata()
        if (exthFlags and EXTH_PRESENT_FLAG == 0L) {
            return ExthMetadata()
        }

        val start = MOBI_HEADER_OFFSET + mobiHeaderLength
        if (start + EXTH_HEADER_LENGTH > headerRecord.size ||
            !headerRecord.copyOfRange(start, start + 4)
                .contentEquals(EXTH_MAGIC.toByteArray(StandardCharsets.US_ASCII))
        ) {
            return ExthMetadata()
        }

        val count = readUnsignedInt(headerRecord, start + 8).toInt()
            .coerceAtMost((headerRecord.size - (start + EXTH_HEADER_LENGTH)) / 8)
        var offset = start + EXTH_HEADER_LENGTH
        var title: String? = null
        var author: String? = null
        var coverOffset: Int? = null

        repeat(count) {
            checkEbookCancellation()
            if (offset + 8 > headerRecord.size) {
                return@repeat
            }
            val type = readUnsignedInt(headerRecord, offset).toInt()
            val length = readUnsignedInt(headerRecord, offset + 4).toInt()
            if (length < 8 || offset + length > headerRecord.size) {
                return@repeat
            }

            val value = headerRecord.copyOfRange(offset + 8, offset + length)
            when (type) {
                EXTH_AUTHOR -> author = decodeMetadataBytes(value, charset)
                EXTH_TITLE, EXTH_UPDATED_TITLE -> title = decodeMetadataBytes(value, charset)
                EXTH_COVER_OFFSET -> coverOffset = value.takeIf { it.size >= 4 }?.let { readUnsignedInt(it, 0).toInt() }
            }
            offset += length
        }

        return ExthMetadata(title = title, author = author, coverOffset = coverOffset)
    }

    private fun readMetadataString(
        source: ByteArray,
        offset: Int,
        length: Int,
        charset: Charset
    ): String? {
        if (offset < 0 || length <= 0 || offset > source.size || length > source.size - offset) {
            return null
        }
        return decodeMetadataBytes(source.copyOfRange(offset, offset + length), charset)
    }

    private fun readResources(
        randomAccessFile: RandomAccessFile,
        records: List<Record>,
        firstImageRecord: Int?,
        coverOffset: Int?
    ): ResourcesResult {
        if (firstImageRecord == null || firstImageRecord !in records.indices) {
            return ResourcesResult(emptyList(), emptyMap(), null)
        }

        val resources = mutableListOf<MobiResource>()
        val resourceRecords = linkedMapOf<String, ResourceRecord>()
        var coverResourceId: String? = null

        for (recordIndex in firstImageRecord until records.size) {
            checkEbookCancellation()
            val record = records[recordIndex]
            val prefix = readPrefix(randomAccessFile, record, IMAGE_PREFIX_LENGTH)
            val mimeType = imageMimeType(prefix) ?: continue
            val resourceId = "image-${(resources.size + 1).toString().padStart(4, '0')}"
            resources += MobiResource(
                id = resourceId,
                recordIndex = recordIndex,
                mimeType = mimeType,
                resourceIndex = recordIndex - firstImageRecord
            )
            resourceRecords[resourceId] = ResourceRecord(
                id = resourceId,
                recordIndex = recordIndex,
                mimeType = mimeType,
                offset = record.offset,
                length = record.length
            )
            if (coverOffset != null && recordIndex == firstImageRecord + coverOffset) {
                coverResourceId = resourceId
            }
        }

        return ResourcesResult(resources, resourceRecords, coverResourceId)
    }

    private fun readPrefix(
        randomAccessFile: RandomAccessFile,
        record: Record,
        maxLength: Int
    ): ByteArray {
        val length = min(record.length, maxLength)
        val bytes = ByteArray(length)
        randomAccessFile.seek(record.offset)
        readRecordBytes(randomAccessFile, bytes)
        return bytes
    }

    private fun extractChapters(content: String, bookTitle: String): List<MobiChapter> {
        limits.checkBookChars(content.length.toLong())
        val normalized = content.replace("\r\n", "\n").replace('\r', '\n')
        val sections = normalized
            .split(PAGE_BREAK_REGEX)
            .map(String::trim)
            .filter(String::isNotEmpty)
            .ifEmpty { listOf(normalized.trim()) }

        var chapterChars = 0L
        return sections.mapIndexed { index, section ->
            checkEbookCancellation()
            val heading = HEADING_REGEX.find(section)?.groupValues?.getOrNull(1)
                ?.replace(TAG_REGEX, "")
                ?.replace(ENTITY_REGEX, ::decodeEntity)
                ?.trim()
                ?.takeIf(String::isNotEmpty)
            val html = asHtml(section)
            chapterChars += html.length
            limits.checkBookChars(chapterChars)
            MobiChapter(
                index = index,
                title = heading ?: if (sections.size == 1) bookTitle else (index + 1).toString(),
                html = html
            )
        }
    }

    private fun asHtml(content: String): String {
        if (TAG_DETECTOR.containsMatchIn(content)) {
            return content
        }
        return "<p>${escapeHtml(content)}</p>"
    }

    private fun decodeText(bytes: ByteArray, charset: Charset): String = String(bytes, charset)

    private fun decodeMetadataBytes(bytes: ByteArray, charset: Charset): String {
        return String(bytes, charset).trim('\u0000', ' ', '\t', '\r', '\n')
    }

    private fun mobiCharset(encoding: Long): Charset {
        return when (encoding.toInt()) {
            1252 -> Charset.forName("windows-1252")
            65001, 0 -> StandardCharsets.UTF_8
            else -> StandardCharsets.UTF_8
        }
    }

    private fun readUnsignedShort(source: ByteArray, offset: Int): Int {
        checkRange(source, offset, 2)
        return ((source[offset].toInt() and 0xFF) shl 8) or
            (source[offset + 1].toInt() and 0xFF)
    }

    private fun readUnsignedInt(source: ByteArray, offset: Int): Long {
        checkRange(source, offset, 4)
        return ((source[offset].toLong() and 0xFF) shl 24) or
            ((source[offset + 1].toLong() and 0xFF) shl 16) or
            ((source[offset + 2].toLong() and 0xFF) shl 8) or
            (source[offset + 3].toLong() and 0xFF)
    }

    private fun readOptionalUnsignedInt(source: ByteArray, offset: Int): Long? {
        return if (offset + 4 <= source.size) readUnsignedInt(source, offset) else null
    }

    private fun readOptionalUnsignedShort(source: ByteArray, offset: Int): Int? {
        return if (offset + 2 <= source.size) readUnsignedShort(source, offset) else null
    }

    private fun checkRange(source: ByteArray, offset: Int, length: Int) {
        if (offset < 0 || length < 0 || offset > source.size - length) {
            throw MobiParseException(MobiParseError.INVALID_MOBI_HEADER, "MOBI header field is out of bounds")
        }
    }

    private fun escapeHtml(value: String): String {
        val output = StringBuilder()
        value.forEachIndexed { index, character ->
            if (index and 4095 == 0) {
                checkEbookCancellation()
                limits.checkBookChars(output.length.toLong())
            }
            when (character) {
                '&' -> output.append("&amp;")
                '<' -> output.append("&lt;")
                '>' -> output.append("&gt;")
                '"' -> output.append("&quot;")
                '\'' -> output.append("&#39;")
                '\n' -> output.append("<br>")
                else -> output.append(character)
            }
        }
        limits.checkBookChars(output.length.toLong() + 7)
        return output.toString()
    }

    private fun decodeEntity(match: MatchResult): String {
        return when (match.value.lowercase()) {
            "&amp;" -> "&"
            "&lt;" -> "<"
            "&gt;" -> ">"
            "&quot;" -> "\""
            "&#39;", "&apos;" -> "'"
            else -> match.value
        }
    }

    private fun Long.toIntOrMax(): Int {
        return if (this > Int.MAX_VALUE) Int.MAX_VALUE else toInt()
    }

    private data class Record(
        val index: Int,
        val offset: Long,
        val length: Int
    )

    private data class ExthMetadata(
        val title: String? = null,
        val author: String? = null,
        val coverOffset: Int? = null
    )

    private data class ResourcesResult(
        val resources: List<MobiResource>,
        val records: Map<String, ResourceRecord>,
        val coverResourceId: String?
    )

    private companion object {
        const val PALMDB_RECORD_COUNT_OFFSET = 76
        const val PALMDB_RECORD_TABLE_OFFSET = 78
        const val PALMDB_RECORD_ENTRY_SIZE = 8L

        const val PALMDOC_COMPRESSION_OFFSET = 0
        const val PALMDOC_TEXT_LENGTH_OFFSET = 4
        const val PALMDOC_RECORD_COUNT_OFFSET = 8
        const val PALMDOC_ENCRYPTION_OFFSET = 12

        const val MOBI_HEADER_OFFSET = 16
        const val MOBI_HEADER_LENGTH_OFFSET = MOBI_HEADER_OFFSET + 4
        const val MOBI_ENCODING_OFFSET = MOBI_HEADER_OFFSET + 12
        const val MOBI_FORMAT_VERSION_OFFSET = MOBI_HEADER_OFFSET + 20
        const val MOBI_FULL_NAME_OFFSET = MOBI_HEADER_OFFSET + 68
        const val MOBI_FULL_NAME_LENGTH_OFFSET = MOBI_HEADER_OFFSET + 72
        const val MOBI_FIRST_IMAGE_OFFSET = MOBI_HEADER_OFFSET + 92
        const val MOBI_EXTH_FLAGS_OFFSET = MOBI_HEADER_OFFSET + 112
        const val MOBI_DRM_OFFSET = MOBI_HEADER_OFFSET + 152
        const val MOBI_FIRST_CONTENT_RECORD_OFFSET = 192
        const val MOBI_TRAILING_DATA_FLAGS_OFFSET = 0xF2

        const val MOBI_MIN_HEADER_LENGTH = 228L
        const val KF8_MIN_HEADER_RECORD_SIZE = 0x100
        const val KF8_FORMAT_VERSION = 8L
        const val EXTH_PRESENT_FLAG = 0x40L
        const val EXTH_HEADER_LENGTH = 12
        const val EXTH_AUTHOR = 100
        const val EXTH_COVER_OFFSET = 201
        const val EXTH_TITLE = 99
        const val EXTH_UPDATED_TITLE = 503

        const val COMPRESSION_NONE = 1
        const val COMPRESSION_PALMDOC = 2
        const val UINT32_MAX = 0xFFFFFFFFL
        const val IMAGE_PREFIX_LENGTH = 256
        const val MAX_INITIAL_TEXT_CAPACITY = 4 * 1024 * 1024

        const val MOBI_MAGIC = "MOBI"
        const val EXTH_MAGIC = "EXTH"
        val PAGE_BREAK_REGEX = Regex("(?is)<mbp:pagebreak\\s*/?>|<pagebreak\\s*/?>")
        val HEADING_REGEX = Regex("(?is)<h[1-6][^>]*>(.*?)</h[1-6]>")
        val TAG_REGEX = Regex("(?is)<[^>]+>")
        val ENTITY_REGEX = Regex("(?i)&(?:amp|lt|gt|quot|apos);|&#39;")
        val TAG_DETECTOR = Regex("(?is)<[a-z][^>]*>")
        val IMAGE_PREFIX_JPEG = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
        val IMAGE_PREFIX_PNG = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)
        val IMAGE_PREFIX_GIF = byteArrayOf(0x47, 0x49, 0x46, 0x38)
        val IMAGE_PREFIX_WEBP = byteArrayOf(0x52, 0x49, 0x46, 0x46)
        val IMAGE_PREFIX_BMP = byteArrayOf(0x42, 0x4D)
        val KF8_BOUNDARY = "BOUNDARY".toByteArray(StandardCharsets.US_ASCII)

        fun imageMimeType(prefix: ByteArray): String? {
            return when {
                prefix.startsWith(IMAGE_PREFIX_JPEG) -> "image/jpeg"
                prefix.startsWith(IMAGE_PREFIX_PNG) -> "image/png"
                prefix.startsWith(IMAGE_PREFIX_GIF) -> "image/gif"
                prefix.startsWith(IMAGE_PREFIX_WEBP) && prefix.size >= 12 &&
                    prefix.copyOfRange(8, 12).contentEquals(byteArrayOf(0x57, 0x45, 0x42, 0x50)) ->
                    "image/webp"
                prefix.startsWith(IMAGE_PREFIX_BMP) -> "image/bmp"
                String(prefix, StandardCharsets.US_ASCII)
                    .trimStart('\uFEFF', ' ', '\t', '\r', '\n')
                    .let { text ->
                        text.startsWith("<svg", ignoreCase = true) ||
                            (text.startsWith("<?xml", ignoreCase = true) &&
                                text.contains("<svg", ignoreCase = true))
                    } -> "image/svg+xml"
                else -> null
            }
        }

        fun ByteArray.startsWith(prefix: ByteArray): Boolean {
            return size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }
        }
    }
}
