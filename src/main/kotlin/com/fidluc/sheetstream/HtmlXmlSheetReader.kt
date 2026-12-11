package com.fidluc.sheetstream

import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets

/**
 * Streaming reader for XML Spreadsheet 2003 (SpreadsheetML) files exported with a .xls extension.
 * Uses SAX parsing for O(1) memory overhead.
 */
internal class SpreadsheetMlSheetReader(
    private val file: File,
    private val config: ReaderConfig
) : SpreadsheetBackend {

    private val sheetMap = mutableListOf<SheetMetadata>()

    init {
        loadMetadata()
    }

    private fun openBomSkippedStream(): InputStream {
        val bis = BufferedInputStream(FileInputStream(file), 8192)
        bis.mark(4)
        val b0 = bis.read()
        val b1 = bis.read()
        val b2 = bis.read()
        if (!(b0 == 0xEF && b1 == 0xBB && b2 == 0xBF)) {
            bis.reset()
        }
        return bis
    }

    private fun loadMetadata() {
        openBomSkippedStream().use { stream ->
            val parser = SheetReader.createSecureSaxParser()
            parser.parse(InputSource(stream), object : DefaultHandler() {
                var index = 1
                override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
                    val tag = localName?.takeIf { it.isNotEmpty() } ?: qName ?: ""
                    if (tag.equals("Worksheet", ignoreCase = true) || tag.endsWith(":Worksheet", ignoreCase = true)) {
                        val name = attributes?.getValue("ss:Name")
                            ?: attributes?.getValue("Name")
                            ?: "Sheet$index"
                        sheetMap.add(SheetMetadata(name = name, sheetIndex = index, entryPath = "xml:$index"))
                        index++
                    }
                }
            })
        }
    }

    override val sheetNames: List<String> get() = sheetMap.map { it.name }

    override fun findSheet(name: String): SheetMetadata? {
        return sheetMap.firstOrNull { it.name.equals(name, ignoreCase = true) }
    }

    override fun getSheetAt(index: Int): SheetMetadata? {
        return sheetMap.getOrNull(index)
    }

    override fun readSheet(metadata: SheetMetadata, rowCallback: (RowRecord) -> Unit) {
        openBomSkippedStream().use { stream ->
            val parser = SheetReader.createSecureSaxParser()
            parser.parse(InputSource(stream), object : DefaultHandler() {
                private var worksheetIndex = 0
                private var inTargetSheet = false
                private var currentRowNum = 0
                private var currentColIndex = 0
                private var inData = false
                private var sawData = false
                private val currentValue = StringBuilder()
                private val rowValues = mutableMapOf<Int, String?>()

                override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
                    val tag = localName?.takeIf { it.isNotEmpty() } ?: qName ?: ""
                    when {
                        tag.equals("Worksheet", ignoreCase = true) || tag.endsWith(":Worksheet", ignoreCase = true) -> {
                            worksheetIndex++
                            inTargetSheet = (worksheetIndex == metadata.sheetIndex)
                            currentRowNum = 0
                        }
                        inTargetSheet && (tag.equals("Row", ignoreCase = true) || tag.endsWith(":Row", ignoreCase = true)) -> {
                            val idxAttr = attributes?.getValue("ss:Index") ?: attributes?.getValue("Index")
                            currentRowNum = idxAttr?.toIntOrNull() ?: (currentRowNum + 1)
                            if (currentRowNum > config.maxRowsPerSheet) {
                                throw SheetStreamLimitExceededException(
                                    limitType = LimitType.ROW_COUNT,
                                    actualValue = currentRowNum.toLong(),
                                    maxValue = config.maxRowsPerSheet.toLong(),
                                    message = "Reading aborted: worksheet exceeds maximum row limit of ${config.maxRowsPerSheet} rows. Configure ReaderConfig.maxRowsPerSheet to allow larger sheets."
                                )
                            }
                            currentColIndex = 0
                            rowValues.clear()
                        }
                        inTargetSheet && (tag.equals("Cell", ignoreCase = true) || tag.endsWith(":Cell", ignoreCase = true)) -> {
                            val idxAttr = attributes?.getValue("ss:Index") ?: attributes?.getValue("Index")
                            currentColIndex = idxAttr?.toIntOrNull() ?: (currentColIndex + 1)
                            currentValue.setLength(0)
                            sawData = false
                        }
                        inTargetSheet && (tag.equals("Data", ignoreCase = true) || tag.endsWith(":Data", ignoreCase = true)) -> {
                            inData = true
                            sawData = true
                            currentValue.setLength(0)
                        }
                    }
                }

                override fun characters(ch: CharArray, start: Int, length: Int) {
                    if (inTargetSheet && inData) {
                        currentValue.append(ch, start, length)
                    }
                }

                override fun endElement(uri: String?, localName: String?, qName: String?) {
                    val tag = localName?.takeIf { it.isNotEmpty() } ?: qName ?: ""
                    when {
                        tag.equals("Data", ignoreCase = true) || tag.endsWith(":Data", ignoreCase = true) -> {
                            inData = false
                        }
                        inTargetSheet && (tag.equals("Cell", ignoreCase = true) || tag.endsWith(":Cell", ignoreCase = true)) -> {
                            if (sawData) {
                                rowValues[currentColIndex] = currentValue.toString()
                            }
                        }
                        inTargetSheet && (tag.equals("Row", ignoreCase = true) || tag.endsWith(":Row", ignoreCase = true)) -> {
                            if (rowValues.isNotEmpty()) {
                                rowCallback(RowRecord(currentRowNum, rowValues.toMap(), emptyMap()))
                            }
                        }
                        tag.equals("Worksheet", ignoreCase = true) || tag.endsWith(":Worksheet", ignoreCase = true) -> {
                            inTargetSheet = false
                        }
                    }
                }
            })
        }
    }

    override fun close() {
        // Streams are opened and closed per operation
    }
}

/**
 * Streaming reader for HTML <table> files exported with a .xls extension.
 * Maps each top-level <table> to Sheet1, Sheet2, ... with O(1) row buffering.
 */
internal class HtmlTableSheetReader(
    private val file: File,
    private val config: ReaderConfig
) : SpreadsheetBackend {

    private val sheetMap = mutableListOf<SheetMetadata>()

    init {
        discoverTables()
    }

    private fun openReader(): BufferedReader {
        val bis = BufferedInputStream(FileInputStream(file), 8192)
        bis.mark(4)
        val b0 = bis.read()
        val b1 = bis.read()
        val b2 = bis.read()
        if (!(b0 == 0xEF && b1 == 0xBB && b2 == 0xBF)) {
            bis.reset()
        }
        return BufferedReader(InputStreamReader(bis, StandardCharsets.UTF_8), 8192)
    }

    private fun discoverTables() {
        openReader().use { reader ->
            var tableDepth = 0
            var tableCount = 0
            streamHtmlTokens(reader) { isTag, content ->
                if (isTag) {
                    val tagName = extractTagName(content)
                    if (tagName.equals("table", ignoreCase = true) && !isSelfClosing(content)) {
                        if (tableDepth == 0) {
                            tableCount++
                            sheetMap.add(SheetMetadata(name = "Sheet$tableCount", sheetIndex = tableCount, entryPath = "html:$tableCount"))
                        }
                        tableDepth++
                    } else if (tagName.equals("/table", ignoreCase = true)) {
                        if (tableDepth > 0) tableDepth--
                    }
                }
            }
        }
    }

    override val sheetNames: List<String> get() = sheetMap.map { it.name }

    override fun findSheet(name: String): SheetMetadata? {
        return sheetMap.firstOrNull { it.name.equals(name, ignoreCase = true) }
    }

    override fun getSheetAt(index: Int): SheetMetadata? {
        return sheetMap.getOrNull(index)
    }

    override fun readSheet(metadata: SheetMetadata, rowCallback: (RowRecord) -> Unit) {
        openReader().use { reader ->
            var tableDepth = 0
            var tableCount = 0
            var inTargetTable = false
            var inIgnoredBlock = false
            var inRow = false
            var inCell = false
            var currentRowNum = 0
            var currentColIndex = 0
            var currentColSpan = 1
            val cellText = StringBuilder()
            val rowValues = mutableMapOf<Int, String?>()

            fun flushCell() {
                val raw = unescapeHtmlEntities(cellText.toString()).trim()
                rowValues[currentColIndex] = raw
                if (currentColSpan > 1) {
                    currentColIndex += (currentColSpan - 1)
                }
                inCell = false
                cellText.setLength(0)
            }

            fun flushRow() {
                if (inCell) flushCell()
                if (rowValues.isNotEmpty()) {
                    rowCallback(RowRecord(currentRowNum, rowValues.toMap(), emptyMap()))
                }
                rowValues.clear()
                inRow = false
            }

            streamHtmlTokens(reader) { isTag, content ->
                if (isTag) {
                    val tagName = extractTagName(content).lowercase()
                    when (tagName) {
                        "script", "style" -> {
                            if (!isSelfClosing(content)) inIgnoredBlock = true
                        }
                        "/script", "/style" -> {
                            inIgnoredBlock = false
                        }
                        "table" -> {
                            if (!isSelfClosing(content)) {
                                if (tableDepth == 0) {
                                    tableCount++
                                    inTargetTable = (tableCount == metadata.sheetIndex)
                                }
                                tableDepth++
                            }
                        }
                        "/table" -> {
                            if (tableDepth == 1 && inTargetTable) {
                                if (inRow) flushRow()
                                inTargetTable = false
                            }
                            if (tableDepth > 0) tableDepth--
                        }
                        "tr" -> {
                            if (inTargetTable && tableDepth == 1) {
                                if (inRow) flushRow()
                                currentRowNum++
                                if (currentRowNum > config.maxRowsPerSheet) {
                                    throw SheetStreamLimitExceededException(
                                        limitType = LimitType.ROW_COUNT,
                                        actualValue = currentRowNum.toLong(),
                                        maxValue = config.maxRowsPerSheet.toLong(),
                                        message = "Reading aborted: worksheet exceeds maximum row limit of ${config.maxRowsPerSheet} rows. Configure ReaderConfig.maxRowsPerSheet to allow larger sheets."
                                    )
                                }
                                inRow = true
                                currentColIndex = 0
                                rowValues.clear()
                            }
                        }
                        "/tr" -> {
                            if (inTargetTable && tableDepth == 1 && inRow) {
                                flushRow()
                            }
                        }
                        "td", "th" -> {
                            if (inTargetTable && tableDepth == 1 && inRow) {
                                if (inCell) flushCell()
                                inCell = true
                                currentColIndex++
                                currentColSpan = parseColSpan(content)
                                cellText.setLength(0)
                            }
                        }
                        "/td", "/th" -> {
                            if (inTargetTable && tableDepth == 1 && inRow && inCell) {
                                flushCell()
                            }
                        }
                        "br" -> {
                            if (inTargetTable && inCell && !inIgnoredBlock) {
                                cellText.append('\n')
                            }
                        }
                    }
                } else {
                    if (inTargetTable && inCell && !inIgnoredBlock) {
                        cellText.append(content)
                    }
                }
            }
            if (inTargetTable && inRow) {
                flushRow()
            }
        }
    }

    override fun close() {
        // Streams are opened and closed per operation
    }

    companion object {
        private inline fun streamHtmlTokens(
            reader: BufferedReader,
            onToken: (isTag: Boolean, content: String) -> Unit
        ) {
            val buf = StringBuilder()
            var inTag = false
            var quoteChar: Char = '\u0000'
            var chInt = reader.read()
            while (chInt != -1) {
                val ch = chInt.toChar()
                if (!inTag) {
                    if (ch == '<') {
                        if (buf.isNotEmpty()) {
                            onToken(false, buf.toString())
                            buf.setLength(0)
                        }
                        inTag = true
                        quoteChar = '\u0000'
                    } else {
                        buf.append(ch)
                    }
                } else {
                    if (quoteChar != '\u0000') {
                        buf.append(ch)
                        if (ch == quoteChar) {
                            quoteChar = '\u0000'
                        }
                    } else {
                        when (ch) {
                            '"', '\'' -> {
                                quoteChar = ch
                                buf.append(ch)
                            }
                            '>' -> {
                                onToken(true, buf.toString())
                                buf.setLength(0)
                                inTag = false
                            }
                            else -> buf.append(ch)
                        }
                    }
                }
                chInt = reader.read()
            }
            if (buf.isNotEmpty() && !inTag) {
                onToken(false, buf.toString())
            }
        }

        private fun extractTagName(tagContent: String): String {
            var start = 0
            while (start < tagContent.length && tagContent[start].isWhitespace()) start++
            var end = start
            while (end < tagContent.length && !tagContent[end].isWhitespace() && tagContent[end] != '/') {
                end++
            }
            if (end == start && start < tagContent.length && tagContent[start] == '/') {
                end = start + 1
                while (end < tagContent.length && !tagContent[end].isWhitespace()) {
                    end++
                }
            }
            return if (start < end) tagContent.substring(start, end) else ""
        }

        private fun isSelfClosing(tagContent: String): Boolean {
            val trimmed = tagContent.trimEnd()
            return trimmed.endsWith("/")
        }

        private fun parseColSpan(tagContent: String): Int {
            val lower = tagContent.lowercase()
            val idx = lower.indexOf("colspan")
            if (idx < 0) return 1
            var i = idx + 7
            while (i < lower.length && lower[i].isWhitespace()) i++
            if (i >= lower.length || lower[i] != '=') return 1
            i++
            while (i < lower.length && (lower[i].isWhitespace() || lower[i] == '"' || lower[i] == '\'')) i++
            val numStart = i
            while (i < lower.length && lower[i].isDigit()) i++
            return if (i > numStart) lower.substring(numStart, i).toIntOrNull()?.coerceAtLeast(1) ?: 1 else 1
        }

        internal fun unescapeHtmlEntities(input: String): String {
            if ('&' !in input) return input
            val sb = StringBuilder(input.length)
            var i = 0
            while (i < input.length) {
                val ch = input[i]
                if (ch == '&') {
                    val semi = input.indexOf(';', i + 1)
                    if (semi > i + 1 && semi - i <= 12) {
                        val entity = input.substring(i + 1, semi)
                        val decoded = decodeEntity(entity)
                        if (decoded != null) {
                            sb.append(decoded)
                            i = semi + 1
                            continue
                        }
                    }
                }
                sb.append(ch)
                i++
            }
            return sb.toString()
        }

        private fun decodeEntity(entity: String): String? {
            if (entity.startsWith("#")) {
                val codePoint = if (entity.length > 1 && (entity[1] == 'x' || entity[1] == 'X')) {
                    entity.substring(2).toIntOrNull(16)
                } else {
                    entity.substring(1).toIntOrNull(10)
                }
                if (codePoint != null && codePoint in 1..0x10FFFF) {
                    return String(Character.toChars(codePoint))
                }
                return null
            }
            return when (entity.lowercase()) {
                "amp" -> "&"
                "lt" -> "<"
                "gt" -> ">"
                "quot" -> "\""
                "apos", "#39" -> "'"
                "nbsp" -> " "
                else -> null
            }
        }
    }
}
