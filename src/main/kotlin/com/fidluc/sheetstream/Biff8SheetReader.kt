package com.fidluc.sheetstream

import java.io.EOFException
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets

/**
 * Streaming reader for binary OLE2 / BIFF8 (.xls) spreadsheets.
 * Uses RandomAccessFile sector-chain traversal for O(1) memory overhead.
 */
internal class Biff8SheetReader(
    file: File,
    private val config: ReaderConfig
) : SpreadsheetBackend {

    private val raf = RandomAccessFile(file, "r")
    private val ole2: Ole2Container
    private val workbookStartSector: Int
    private val workbookSize: Long
    private val workbookIsMini: Boolean

    private val sheetMap = mutableListOf<Biff8SheetMetadata>()
    private val sharedStrings = mutableListOf<String>()
    internal var dateMode1904: Boolean = false
        private set
    private var codepageCharset: Charset = Charset.forName("windows-1252")

    init {
        try {
            ole2 = Ole2Container(raf)
            val wbEntry = ole2.findWorkbookStream()
                ?: throw InvalidSpreadsheetException("OLE2 container does not contain a Workbook or Book stream.")
            workbookStartSector = wbEntry.startSector
            workbookSize = wbEntry.size
            workbookIsMini = wbEntry.size < ole2.miniStreamCutoffSize
            loadWorkbookGlobals()
        } catch (e: Throwable) {
            try {
                raf.close()
            } catch (_: Throwable) {}
            throw e
        }
    }

    override val sheetNames: List<String>
        get() = sheetMap.map { it.name }

    override fun findSheet(name: String): SheetMetadata? {
        return sheetMap.firstOrNull { it.name.equals(name, ignoreCase = true) }?.toSheetMetadata()
    }

    override fun getSheetAt(index: Int): SheetMetadata? {
        return sheetMap.getOrNull(index)?.toSheetMetadata()
    }

    private fun openWorkbookStream(): Ole2StreamInputStream {
        return ole2.openStream(workbookStartSector, workbookSize, workbookIsMini)
    }

    private fun loadWorkbookGlobals() {
        openWorkbookStream().use { stream ->
            val reader = Biff8RecordReader(stream)
            var foundBof = false
            while (reader.nextRecord()) {
                when (reader.recordId) {
                    REC_BOF -> {
                        if (!foundBof) {
                            foundBof = true
                            val version = reader.readUInt16LE()
                            val substreamType = reader.readUInt16LE()
                            if (version != 0x0600 && version != 0x0500) {
                                throw InvalidSpreadsheetException("Unsupported BIFF version: 0x${version.toString(16)}")
                            }
                            if (substreamType != 0x0005) {
                                // Not workbook globals; ignore or continue
                            }
                        } else {
                            // Nested BOF should not appear before EOF in well-formed globals,
                            // but skip safely if encountered.
                        }
                    }
                    REC_CODEPAGE -> {
                        val cp = reader.readUInt16LE()
                        codepageCharset = charsetForCodepage(cp)
                    }
                    REC_DATEMODE -> {
                        val mode = reader.readUInt16LE()
                        dateMode1904 = (mode == 1)
                    }
                    REC_BOUND_SHEET8 -> {
                        val lbPlyPos = reader.readUInt32LE()
                        val grbit = reader.readUInt16LE()
                        val sheetType = (grbit ushr 8) and 0xFF
                        val cch = reader.readUInt8()
                        val flags = reader.readUInt8()
                        val isUnicode = (flags and 0x01) != 0
                        val name = reader.readStringChars(cch, isUnicode, codepageCharset)
                        if (sheetType == 0x00) {
                            val idx = sheetMap.size + 1
                            sheetMap.add(Biff8SheetMetadata(name = name, sheetIndex = idx, streamOffset = lbPlyPos))
                        }
                    }
                    REC_SST -> {
                        parseSst(reader)
                    }
                    REC_EOF -> {
                        if (foundBof) break
                    }
                }
            }
            if (!foundBof) {
                throw InvalidSpreadsheetException("Invalid BIFF8 Workbook stream: missing BOF record.")
            }
        }
    }

    private fun parseSst(reader: Biff8RecordReader) {
        if (reader.remainingInRecord() < 8) return
        reader.readUInt32LE() // cstTotal
        val cstUnique = reader.readUInt32LE().toInt()
        for (i in 0 until cstUnique) {
            if (sharedStrings.size >= config.maxSharedStrings) {
                throw SheetStreamLimitExceededException(
                    limitType = LimitType.SHARED_STRINGS,
                    actualValue = (sharedStrings.size + 1).toLong(),
                    maxValue = config.maxSharedStrings.toLong(),
                    message = "Reading aborted: BIFF8 SST contains more than ${config.maxSharedStrings} unique strings. Configure ReaderConfig.maxSharedStrings to allow larger string tables."
                )
            }
            val str = reader.readSstString(codepageCharset) ?: break
            sharedStrings.add(str)
        }
    }

    override fun readSheet(metadata: SheetMetadata, rowCallback: (RowRecord) -> Unit) {
        val biffMeta = sheetMap.firstOrNull { it.sheetIndex == metadata.sheetIndex } ?: return
        openWorkbookStream().use { stream ->
            stream.seek(biffMeta.streamOffset)
            val reader = Biff8RecordReader(stream)

            var inSheet = false
            var bofDepth = 0
            var currentRowNum = -1 // 0-based BIFF8 row index; -1 means no active row
            val rowValues = mutableMapOf<Int, String?>()

            var pendingFormulaRow = -1
            var pendingFormulaCol = -1

            fun flushCurrentRow() {
                if (currentRowNum >= 0 && rowValues.isNotEmpty()) {
                    val oneBasedRow = currentRowNum + 1
                    if (oneBasedRow > config.maxRowsPerSheet) {
                        throw SheetStreamLimitExceededException(
                            limitType = LimitType.ROW_COUNT,
                            actualValue = oneBasedRow.toLong(),
                            maxValue = config.maxRowsPerSheet.toLong(),
                            message = "Reading aborted: worksheet exceeds maximum row limit of ${config.maxRowsPerSheet} rows. Configure ReaderConfig.maxRowsPerSheet to allow larger sheets."
                        )
                    }
                    rowCallback(RowRecord(oneBasedRow, rowValues.toMap(), emptyMap()))
                }
                rowValues.clear()
            }

            fun recordCell(row0: Int, col0: Int, value: String?) {
                if (row0 != currentRowNum) {
                    flushCurrentRow()
                    currentRowNum = row0
                    val oneBasedRow = row0 + 1
                    if (oneBasedRow > config.maxRowsPerSheet) {
                        throw SheetStreamLimitExceededException(
                            limitType = LimitType.ROW_COUNT,
                            actualValue = oneBasedRow.toLong(),
                            maxValue = config.maxRowsPerSheet.toLong(),
                            message = "Reading aborted: worksheet exceeds maximum row limit of ${config.maxRowsPerSheet} rows. Configure ReaderConfig.maxRowsPerSheet to allow larger sheets."
                        )
                    }
                }
                rowValues[col0 + 1] = value
            }

            while (reader.nextRecord()) {
                val recId = reader.recordId

                // Handle STRING (0x0207) immediately following a FORMULA (0x0006)
                if (recId == REC_STRING && pendingFormulaRow >= 0) {
                    val strVal = reader.readBiff8UnicodeString(codepageCharset)
                    recordCell(pendingFormulaRow, pendingFormulaCol, strVal)
                    pendingFormulaRow = -1
                    pendingFormulaCol = -1
                    continue
                } else {
                    pendingFormulaRow = -1
                    pendingFormulaCol = -1
                }

                when (recId) {
                    REC_BOF -> {
                        bofDepth++
                        inSheet = true
                    }
                    REC_EOF -> {
                        if (bofDepth <= 1) {
                            break
                        }
                        bofDepth--
                    }
                    REC_LABELSST -> {
                        if (inSheet && bofDepth == 1 && reader.remainingInRecord() >= 10) {
                            val row0 = reader.readUInt16LE()
                            val col0 = reader.readUInt16LE()
                            reader.readUInt16LE() // ixfe
                            val isst = reader.readUInt32LE().toInt()
                            val str = if (isst in 0 until sharedStrings.size) sharedStrings[isst] else ""
                            recordCell(row0, col0, str)
                        }
                    }
                    REC_LABEL, REC_RSTRING -> {
                        if (inSheet && bofDepth == 1 && reader.remainingInRecord() >= 9) {
                            val row0 = reader.readUInt16LE()
                            val col0 = reader.readUInt16LE()
                            reader.readUInt16LE() // ixfe
                            val str = reader.readBiff8UnicodeString(codepageCharset)
                            recordCell(row0, col0, str)
                        }
                    }
                    REC_NUMBER -> {
                        if (inSheet && bofDepth == 1 && reader.remainingInRecord() >= 14) {
                            val row0 = reader.readUInt16LE()
                            val col0 = reader.readUInt16LE()
                            reader.readUInt16LE() // ixfe
                            val num = java.lang.Double.longBitsToDouble(reader.readInt64LE())
                            recordCell(row0, col0, formatNumber(num))
                        }
                    }
                    REC_RK -> {
                        if (inSheet && bofDepth == 1 && reader.remainingInRecord() >= 10) {
                            val row0 = reader.readUInt16LE()
                            val col0 = reader.readUInt16LE()
                            reader.readUInt16LE() // ixfe
                            val rk = reader.readInt32LE()
                            recordCell(row0, col0, formatNumber(decodeRk(rk)))
                        }
                    }
                    REC_MULRK -> {
                        if (inSheet && bofDepth == 1 && reader.remainingInRecord() >= 6) {
                            val row0 = reader.readUInt16LE()
                            val colFirst = reader.readUInt16LE()
                            val count = (reader.remainingInRecord() - 2) / 6
                            for (i in 0 until count) {
                                reader.readUInt16LE() // ixfe
                                val rk = reader.readInt32LE()
                                recordCell(row0, colFirst + i, formatNumber(decodeRk(rk)))
                            }
                        }
                    }
                    REC_BOOLERR -> {
                        if (inSheet && bofDepth == 1 && reader.remainingInRecord() >= 8) {
                            val row0 = reader.readUInt16LE()
                            val col0 = reader.readUInt16LE()
                            reader.readUInt16LE() // ixfe
                            val bVal = reader.readUInt8()
                            val fError = reader.readUInt8()
                            val str = if (fError == 0) {
                                if (bVal != 0) "true" else "false"
                            } else {
                                decodeError(bVal)
                            }
                            recordCell(row0, col0, str)
                        }
                    }
                    REC_FORMULA -> {
                        if (inSheet && bofDepth == 1 && reader.remainingInRecord() >= 14) {
                            val row0 = reader.readUInt16LE()
                            val col0 = reader.readUInt16LE()
                            reader.readUInt16LE() // ixfe
                            val valBits = reader.readInt64LE()
                            val top16 = (valBits ushr 48) and 0xFFFFL
                            if (top16 == 0xFFFFL) {
                                val kind = (valBits and 0xFFL).toInt()
                                val byte2 = ((valBits ushr 16) and 0xFFL).toInt()
                                when (kind) {
                                    0x00 -> {
                                        // String result follows in STRING (0x0207) record
                                        pendingFormulaRow = row0
                                        pendingFormulaCol = col0
                                    }
                                    0x01 -> recordCell(row0, col0, if (byte2 != 0) "true" else "false")
                                    0x02 -> recordCell(row0, col0, decodeError(byte2))
                                    0x03 -> recordCell(row0, col0, "")
                                    else -> recordCell(row0, col0, "")
                                }
                            } else {
                                val num = java.lang.Double.longBitsToDouble(valBits)
                                recordCell(row0, col0, formatNumber(num))
                            }
                        }
                    }
                }
            }
            flushCurrentRow()
        }
    }

    override fun close() {
        raf.close()
    }

    companion object {
        private const val REC_BOF = 0x0809
        private const val REC_EOF = 0x000A
        private const val REC_CODEPAGE = 0x0042
        private const val REC_DATEMODE = 0x0022
        private const val REC_BOUND_SHEET8 = 0x0085
        private const val REC_SST = 0x00FC
        private const val REC_CONTINUE = 0x003C
        private const val REC_LABELSST = 0x00FD
        private const val REC_LABEL = 0x0204
        private const val REC_RSTRING = 0x00D6
        private const val REC_NUMBER = 0x0203
        private const val REC_RK = 0x027E
        private const val REC_MULRK = 0x00BD
        private const val REC_BOOLERR = 0x0205
        private const val REC_FORMULA = 0x0006
        private const val REC_STRING = 0x0207

        private fun decodeRk(rk: Int): Double {
            val div100 = (rk and 0x01) != 0
            val isInt = (rk and 0x02) != 0
            var value = if (isInt) {
                (rk shr 2).toDouble()
            } else {
                val bits = (rk.toLong() and 0xFFFFFFFCL) shl 32
                java.lang.Double.longBitsToDouble(bits)
            }
            if (div100) {
                value /= 100.0
            }
            return value
        }

        private fun formatNumber(value: Double): String {
            if (value.isNaN() || value.isInfinite()) return value.toString()
            if (value == 0.0) return "0"
            val asLong = value.toLong()
            if (asLong.toDouble() == value && kotlin.math.abs(value) < 1e15) {
                return asLong.toString()
            }
            return value.toString()
        }

        private fun decodeError(code: Int): String = when (code) {
            0x00 -> "#NULL!"
            0x07 -> "#DIV/0!"
            0x0F -> "#VALUE!"
            0x17 -> "#REF!"
            0x1D -> "#NAME?"
            0x24 -> "#NUM!"
            0x2A -> "#N/A"
            else -> "#ERR!"
        }

        private fun charsetForCodepage(cp: Int): Charset {
            return try {
                when (cp) {
                    1200 -> StandardCharsets.ISO_8859_1
                    1252 -> Charset.forName("windows-1252")
                    65001 -> StandardCharsets.UTF_8
                    else -> Charset.forName("Cp$cp")
                }
            } catch (_: Exception) {
                StandardCharsets.ISO_8859_1
            }
        }
    }
}

internal data class Biff8SheetMetadata(
    val name: String,
    val sheetIndex: Int,
    val streamOffset: Long
) {
    fun toSheetMetadata(): SheetMetadata = SheetMetadata(
        name = name,
        sheetIndex = sheetIndex,
        entryPath = "biff8:$sheetIndex"
    )
}

/**
 * Low-level OLE2 Compound File Binary Format reader.
 * Traverses FAT, DIFAT, Directory, and MiniFAT/Mini-Stream using RandomAccessFile.
 */
internal class Ole2Container(private val raf: RandomAccessFile) {

    internal data class StreamEntry(
        val name: String,
        val startSector: Int,
        val size: Long
    )

    val sectorSize: Int
    val miniSectorSize: Int
    val miniStreamCutoffSize: Long

    private val fileLength: Long = raf.length()
    private val fatSectorIds: IntArray
    private val miniFatSectorIds: IntArray
    private val rootStartSector: Int
    private val rootSize: Long
    private val dirStartSector: Int

    init {
        if (fileLength < 512) {
            throw InvalidSpreadsheetException("File is too small to be a valid OLE2 Compound File.")
        }
        val header = ByteArray(512)
        raf.seek(0)
        raf.readFully(header)

        val expectedSig = byteArrayOf(
            0xD0.toByte(), 0xCF.toByte(), 0x11.toByte(), 0xE0.toByte(),
            0xA1.toByte(), 0xB1.toByte(), 0x1A.toByte(), 0xE1.toByte()
        )
        for (i in 0 until 8) {
            if (header[i] != expectedSig[i]) {
                throw InvalidSpreadsheetException("Invalid OLE2 file signature.")
            }
        }

        val sectorShift = readUInt16LE(header, 30)
        val miniSectorShift = readUInt16LE(header, 32)
        if (sectorShift != 9 && sectorShift != 12) {
            throw InvalidSpreadsheetException("Unsupported OLE2 sector shift: $sectorShift")
        }
        sectorSize = 1 shl sectorShift
        miniSectorSize = 1 shl miniSectorShift

        val csectFat = readInt32LE(header, 44)
        dirStartSector = readInt32LE(header, 48)
        miniStreamCutoffSize = readUInt32LE(header, 56)
        val sectMiniFatStart = readInt32LE(header, 60)
        val csectMiniFat = readInt32LE(header, 64)
        val sectDifatStart = readInt32LE(header, 68)
        val csectDifat = readInt32LE(header, 72)

        if (csectFat <= 0 || csectFat > (fileLength / sectorSize + 16)) {
            throw InvalidSpreadsheetException("Invalid OLE2 FAT sector count: $csectFat")
        }

        // Collect FAT sector IDs from header (109 entries) + DIFAT chain
        val fatList = IntArray(csectFat)
        var fatIdx = 0
        for (i in 0 until 109) {
            if (fatIdx >= csectFat) break
            val s = readInt32LE(header, 76 + i * 4)
            if (s >= 0) {
                fatList[fatIdx++] = s
            }
        }

        var difatSect = sectDifatStart
        var difatVisited = 0
        val difatBuf = ByteArray(sectorSize)
        val difatEntriesPerSector = (sectorSize / 4) - 1
        while (fatIdx < csectFat && difatSect >= 0 && difatVisited < csectDifat + 1) {
            readSector(difatSect, difatBuf)
            for (i in 0 until difatEntriesPerSector) {
                if (fatIdx >= csectFat) break
                val s = readInt32LE(difatBuf, i * 4)
                if (s >= 0) {
                    fatList[fatIdx++] = s
                }
            }
            difatSect = readInt32LE(difatBuf, difatEntriesPerSector * 4)
            difatVisited++
        }
        fatSectorIds = fatList

        // Collect MiniFAT sector chain if present
        miniFatSectorIds = if (sectMiniFatStart >= 0 && csectMiniFat > 0) {
            collectChain(sectMiniFatStart, csectMiniFat + 16)
        } else {
            IntArray(0)
        }

        // Find Root Entry to get Mini-Stream container sector & size
        val root = findDirectoryEntry { name, type -> type == 5 || name.equals("Root Entry", ignoreCase = true) }
        rootStartSector = root?.startSector ?: ENDOFCHAIN
        rootSize = root?.size ?: 0L
    }

    fun findWorkbookStream(): StreamEntry? {
        return findDirectoryEntry { name, type ->
            type == 2 && (name.equals("Workbook", ignoreCase = true) || name.equals("Book", ignoreCase = true))
        }
    }

    private inline fun findDirectoryEntry(predicate: (name: String, type: Int) -> Boolean): StreamEntry? {
        val dirBuf = ByteArray(sectorSize)
        val entriesPerSector = sectorSize / 128
        var sector = dirStartSector
        val maxSectors = ((fileLength / sectorSize) + 2).toInt()
        var steps = 0

        while (sector >= 0 && steps < maxSectors) {
            readSector(sector, dirBuf)
            for (i in 0 until entriesPerSector) {
                val off = i * 128
                val type = dirBuf[off + 66].toInt() and 0xFF
                if (type == 0) continue
                val cbName = readUInt16LE(dirBuf, off + 64)
                val nameBytes = (cbName - 2).coerceIn(0, 62)
                val name = String(dirBuf, off, nameBytes, StandardCharsets.UTF_16LE)
                if (predicate(name, type)) {
                    val startSector = readInt32LE(dirBuf, off + 116)
                    val size = if (sectorSize == 512) {
                        readUInt32LE(dirBuf, off + 120)
                    } else {
                        readInt64LE(dirBuf, off + 120)
                    }
                    return StreamEntry(name, startSector, size)
                }
            }
            sector = nextFatSector(sector)
            steps++
        }
        return null
    }

    fun openStream(startSector: Int, size: Long, isMini: Boolean): Ole2StreamInputStream {
        return Ole2StreamInputStream(this, startSector, size, isMini)
    }

    internal fun readSector(sectorId: Int, dest: ByteArray) {
        val offset = (sectorId.toLong() + 1L) * sectorSize.toLong()
        if (offset < 0 || offset + sectorSize > fileLength) {
            throw InvalidSpreadsheetException("OLE2 sector $sectorId out of file bounds.")
        }
        raf.seek(offset)
        raf.readFully(dest, 0, sectorSize)
    }

    internal fun readMiniSector(miniSectorId: Int, dest: ByteArray) {
        val miniByteOffset = miniSectorId.toLong() * miniSectorSize.toLong()
        if (miniByteOffset < 0 || miniByteOffset + miniSectorSize > rootSize) {
            throw InvalidSpreadsheetException("OLE2 mini-sector $miniSectorId out of Root Entry bounds.")
        }
        val containerSectorIndex = (miniByteOffset / sectorSize).toInt()
        val offsetInSector = (miniByteOffset % sectorSize).toInt()

        var sector = rootStartSector
        for (i in 0 until containerSectorIndex) {
            sector = nextFatSector(sector)
            if (sector < 0) {
                throw InvalidSpreadsheetException("Unexpected end of Root Entry mini-stream chain.")
            }
        }
        val fileOffset = (sector.toLong() + 1L) * sectorSize.toLong() + offsetInSector.toLong()
        raf.seek(fileOffset)
        raf.readFully(dest, 0, miniSectorSize)
    }

    internal fun nextFatSector(sectorId: Int): Int {
        if (sectorId < 0) return ENDOFCHAIN
        val entriesPerSector = sectorSize / 4
        val fatSectorIdx = sectorId / entriesPerSector
        if (fatSectorIdx >= fatSectorIds.size) return ENDOFCHAIN
        val fatSectorId = fatSectorIds[fatSectorIdx]
        val entryOffset = (sectorId % entriesPerSector) * 4
        val fileOffset = (fatSectorId.toLong() + 1L) * sectorSize.toLong() + entryOffset.toLong()
        if (fileOffset < 0 || fileOffset + 4 > fileLength) return ENDOFCHAIN
        raf.seek(fileOffset)
        return raf.readIntLE()
    }

    internal fun nextMiniFatSector(miniSectorId: Int): Int {
        if (miniSectorId < 0) return ENDOFCHAIN
        val entriesPerSector = sectorSize / 4
        val mfIdx = miniSectorId / entriesPerSector
        if (mfIdx >= miniFatSectorIds.size) return ENDOFCHAIN
        val mfSectorId = miniFatSectorIds[mfIdx]
        val entryOffset = (miniSectorId % entriesPerSector) * 4
        val fileOffset = (mfSectorId.toLong() + 1L) * sectorSize.toLong() + entryOffset.toLong()
        if (fileOffset < 0 || fileOffset + 4 > fileLength) return ENDOFCHAIN
        raf.seek(fileOffset)
        return raf.readIntLE()
    }

    private fun collectChain(startSector: Int, maxCount: Int): IntArray {
        val list = mutableListOf<Int>()
        var s = startSector
        while (s >= 0 && list.size < maxCount) {
            list.add(s)
            s = nextFatSector(s)
        }
        return list.toIntArray()
    }

    private fun RandomAccessFile.readIntLE(): Int {
        val b0 = read()
        val b1 = read()
        val b2 = read()
        val b3 = read()
        if ((b0 or b1 or b2 or b3) < 0) throw EOFException()
        return (b0 and 0xFF) or ((b1 and 0xFF) shl 8) or ((b2 and 0xFF) shl 16) or ((b3 and 0xFF) shl 24)
    }

    companion object {
        private const val ENDOFCHAIN = -2

        fun readUInt16LE(buf: ByteArray, off: Int): Int {
            return (buf[off].toInt() and 0xFF) or ((buf[off + 1].toInt() and 0xFF) shl 8)
        }

        fun readInt32LE(buf: ByteArray, off: Int): Int {
            return (buf[off].toInt() and 0xFF) or
                ((buf[off + 1].toInt() and 0xFF) shl 8) or
                ((buf[off + 2].toInt() and 0xFF) shl 16) or
                ((buf[off + 3].toInt() and 0xFF) shl 24)
        }

        fun readUInt32LE(buf: ByteArray, off: Int): Long {
            return readInt32LE(buf, off).toLong() and 0xFFFFFFFFL
        }

        fun readInt64LE(buf: ByteArray, off: Int): Long {
            val lo = readUInt32LE(buf, off)
            val hi = readInt32LE(buf, off + 4).toLong()
            return (hi shl 32) or lo
        }
    }
}

/**
 * Seekable InputStream over an OLE2 stream (regular FAT or MiniFAT) with O(1) memory.
 */
internal class Ole2StreamInputStream(
    private val container: Ole2Container,
    private val startSector: Int,
    private val streamSize: Long,
    private val isMini: Boolean
) : InputStream() {

    private val chunkSize = if (isMini) container.miniSectorSize else container.sectorSize
    private val buffer = ByteArray(chunkSize)
    private var currentSector = startSector
    private var sectorIndex = -1
    private var pos: Long = 0L

    fun seek(targetPos: Long) {
        val clamped = targetPos.coerceIn(0L, streamSize)
        val targetSectorIdx = (clamped / chunkSize).toInt()
        if (targetSectorIdx < sectorIndex || sectorIndex < 0) {
            currentSector = startSector
            sectorIndex = -1
            var steps = 0
            while (steps < targetSectorIdx && currentSector >= 0) {
                currentSector = nextSector(currentSector)
                steps++
            }
            if (currentSector >= 0 && clamped < streamSize) {
                loadSector(currentSector)
                sectorIndex = targetSectorIdx
            }
        } else if (targetSectorIdx > sectorIndex) {
            var steps = sectorIndex
            while (steps < targetSectorIdx && currentSector >= 0) {
                currentSector = nextSector(currentSector)
                steps++
            }
            if (currentSector >= 0 && clamped < streamSize) {
                loadSector(currentSector)
                sectorIndex = targetSectorIdx
            }
        }
        pos = clamped
    }

    override fun read(): Int {
        if (pos >= streamSize) return -1
        ensureLoaded()
        if (currentSector < 0) return -1
        val offsetInChunk = (pos % chunkSize).toInt()
        pos++
        return buffer[offsetInChunk].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (pos >= streamSize) return -1
        if (len == 0) return 0
        var totalRead = 0
        var outOff = off
        var remaining = minOf(len.toLong(), streamSize - pos).toInt()

        while (remaining > 0) {
            ensureLoaded()
            if (currentSector < 0) break
            val offsetInChunk = (pos % chunkSize).toInt()
            val avail = minOf(remaining, chunkSize - offsetInChunk)
            System.arraycopy(buffer, offsetInChunk, b, outOff, avail)
            pos += avail
            outOff += avail
            remaining -= avail
            totalRead += avail
        }
        return if (totalRead == 0) -1 else totalRead
    }

    private fun ensureLoaded() {
        val neededIdx = (pos / chunkSize).toInt()
        if (neededIdx == sectorIndex) return
        if (sectorIndex < 0) {
            currentSector = startSector
            if (currentSector >= 0) {
                loadSector(currentSector)
                sectorIndex = 0
            }
            while (sectorIndex < neededIdx && currentSector >= 0) {
                currentSector = nextSector(currentSector)
                sectorIndex++
                if (sectorIndex == neededIdx && currentSector >= 0) {
                    loadSector(currentSector)
                }
            }
        } else {
            while (sectorIndex < neededIdx && currentSector >= 0) {
                currentSector = nextSector(currentSector)
                sectorIndex++
                if (sectorIndex == neededIdx && currentSector >= 0) {
                    loadSector(currentSector)
                }
            }
        }
    }

    private fun loadSector(sectorId: Int) {
        if (isMini) {
            container.readMiniSector(sectorId, buffer)
        } else {
            container.readSector(sectorId, buffer)
        }
    }

    private fun nextSector(sectorId: Int): Int {
        return if (isMini) container.nextMiniFatSector(sectorId) else container.nextFatSector(sectorId)
    }
}

/**
 * Streams BIFF8 records sequentially, handling CONTINUE (0x003C) boundaries for SST strings.
 */
internal class Biff8RecordReader(private val stream: InputStream) {

    var recordId: Int = 0
        private set
    var recordLength: Int = 0
        private set

    private var payload = ByteArray(8224)
    private var cursor = 0

    // Lookahead header for CONTINUE records
    private var hasPeekedHeader = false
    private var peekedId = 0
    private var peekedLen = 0

    fun remainingInRecord(): Int = recordLength - cursor

    fun nextRecord(): Boolean {
        if (hasPeekedHeader) {
            recordId = peekedId
            recordLength = peekedLen
            hasPeekedHeader = false
        } else {
            val hdr = readHeader() ?: return false
            recordId = hdr.first
            recordLength = hdr.second
        }
        if (recordLength > payload.size) {
            payload = ByteArray(recordLength)
        }
        readFully(payload, recordLength)
        cursor = 0
        return true
    }

    private fun readHeader(): Pair<Int, Int>? {
        val b0 = stream.read()
        if (b0 == -1) return null
        val b1 = stream.read()
        val b2 = stream.read()
        val b3 = stream.read()
        if ((b1 or b2 or b3) < 0) return null
        val id = (b0 and 0xFF) or ((b1 and 0xFF) shl 8)
        val len = (b2 and 0xFF) or ((b3 and 0xFF) shl 8)
        return id to len
    }

    private fun peekNextIsContinue(): Boolean {
        if (!hasPeekedHeader) {
            val hdr = readHeader() ?: return false
            peekedId = hdr.first
            peekedLen = hdr.second
            hasPeekedHeader = true
        }
        return peekedId == REC_CONTINUE
    }

    private fun consumeContinue(): Boolean {
        if (!peekNextIsContinue()) return false
        hasPeekedHeader = false
        recordId = peekedId
        recordLength = peekedLen
        if (recordLength > payload.size) {
            payload = ByteArray(recordLength)
        }
        readFully(payload, recordLength)
        cursor = 0
        return true
    }

    private fun readFully(dest: ByteArray, len: Int) {
        var off = 0
        while (off < len) {
            val n = stream.read(dest, off, len - off)
            if (n < 0) throw EOFException("Unexpected end of BIFF8 record.")
            off += n
        }
    }

    fun readUInt8(): Int {
        if (cursor >= recordLength && !consumeContinue()) throw EOFException()
        return payload[cursor++].toInt() and 0xFF
    }

    fun readUInt16LE(): Int {
        val b0 = readUInt8()
        val b1 = readUInt8()
        return b0 or (b1 shl 8)
    }

    fun readInt32LE(): Int {
        val b0 = readUInt8()
        val b1 = readUInt8()
        val b2 = readUInt8()
        val b3 = readUInt8()
        return b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)
    }

    fun readUInt32LE(): Long {
        return readInt32LE().toLong() and 0xFFFFFFFFL
    }

    fun readInt64LE(): Long {
        val lo = readUInt32LE()
        val hi = readInt32LE().toLong()
        return (hi shl 32) or lo
    }

    fun skipBytes(count: Int) {
        var rem = count
        while (rem > 0) {
            if (cursor >= recordLength) {
                if (!consumeContinue()) return
            }
            val avail = minOf(rem, recordLength - cursor)
            cursor += avail
            rem -= avail
        }
    }

    fun readStringChars(cch: Int, isUnicode: Boolean, charset: Charset): String {
        if (cch == 0) return ""
        val sb = StringBuilder(cch)
        var rem = cch
        var unicode = isUnicode
        while (rem > 0) {
            if (cursor >= recordLength) {
                if (!consumeContinue()) break
                // In CONTINUE records within SST, first byte is new grbit
                val contFlags = readUInt8()
                unicode = (contFlags and 0x01) != 0
            }
            val bytesPerChar = if (unicode) 2 else 1
            val availChars = minOf(rem, (recordLength - cursor) / bytesPerChar)
            if (availChars == 0) {
                // Edge case: 1 byte left at end of record for a 2-byte char
                break
            }
            if (unicode) {
                val str = String(payload, cursor, availChars * 2, StandardCharsets.UTF_16LE)
                sb.append(str)
                cursor += availChars * 2
            } else {
                val str = String(payload, cursor, availChars, charset)
                sb.append(str)
                cursor += availChars
            }
            rem -= availChars
        }
        return sb.toString()
    }

    fun readBiff8UnicodeString(charset: Charset): String {
        val cch = readUInt16LE()
        val flags = readUInt8()
        val isUnicode = (flags and 0x01) != 0
        val hasExt = (flags and 0x04) != 0
        val hasRich = (flags and 0x08) != 0
        val cRun = if (hasRich) readUInt16LE() else 0
        val cbExtRst = if (hasExt) readInt32LE() else 0
        val result = readStringChars(cch, isUnicode, charset)
        if (cRun > 0) skipBytes(cRun * 4)
        if (cbExtRst > 0) skipBytes(cbExtRst)
        return result
    }

    fun readSstString(charset: Charset): String? {
        if (cursor >= recordLength && !consumeContinue()) {
            return null
        }
        return readBiff8UnicodeString(charset)
    }

    companion object {
        private const val REC_CONTINUE = 0x003C
    }
}
