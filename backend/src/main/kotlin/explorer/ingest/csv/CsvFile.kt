package explorer.ingest.csv

import com.fasterxml.jackson.databind.MappingIterator
import com.fasterxml.jackson.dataformat.csv.CsvMapper
import com.fasterxml.jackson.dataformat.csv.CsvParser
import com.fasterxml.jackson.dataformat.csv.CsvSchema
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.Reader
import java.util.zip.GZIPInputStream

/** The start of a CSV file: enough to choose a column mapping before sending the whole file. */
data class CsvPreview(
    val headers: List<String>,
    val sampleRows: List<List<String>>,
    val separator: String,
)

/** The bytes are not a CSV file with a header row. */
class CsvFormatException(
    message: String,
) : RuntimeException(message)

/** Opens CSV text: finds the separator, cleans the header row, and hands out the rows after it. */
object CsvFile {
    private const val FIRST_LINE_LIMIT = 1 shl 16
    private const val SAMPLE_ROWS = 5
    private const val GZIP_FIRST = 0x1f
    private const val GZIP_SECOND = 0x8b
    private val SEPARATORS = charArrayOf(',', '\t', ';', '|')

    private val mapper = CsvMapper().apply { enable(CsvParser.Feature.WRAP_AS_ARRAY) }

    class Rows(
        val headers: List<String>,
        val separator: Char,
        private val iterator: MappingIterator<Array<String>>,
    ) : Iterator<Array<String>> by iterator

    /** Reads the header row and positions the result on the first data row. */
    fun open(input: InputStream): Rows = open(input.bufferedReader(Charsets.UTF_8))

    private fun open(reader: BufferedReader): Rows {
        reader.mark(FIRST_LINE_LIMIT)
        val firstLine = reader.readLine().orEmpty().removePrefix("﻿")
        reader.reset()
        val separator = separator(firstLine)
        val rows = rows(reader, separator)
        val header = if (rows.hasNext()) rows.next() else emptyArray()
        if (header.none { it.isNotBlank() }) throw CsvFormatException("The file has no header row, so its columns cannot be mapped.")
        return Rows(cleanHeaders(header.toList()), separator, rows)
    }

    /**
     * Reads the first rows from the first bytes of a file. [truncated] says the bytes stop
     * before the file does, in which case the last row read may be cut short and is dropped.
     */
    fun preview(
        bytes: ByteArray,
        truncated: Boolean,
    ): CsvPreview {
        val gzip = bytes.size >= 2 && (bytes[0].toInt() and 0xff) == GZIP_FIRST && (bytes[1].toInt() and 0xff) == GZIP_SECOND
        val input = ByteArrayInputStream(bytes).let { if (gzip) GZIPInputStream(it) else it }
        val samples = mutableListOf<List<String>>()
        val rows =
            try {
                open(input)
            } catch (e: CsvFormatException) {
                throw e
            } catch (e: Exception) {
                throw CsvFormatException("The file could not be read as CSV (${e.message ?: e.javaClass.simpleName}).")
            }
        // Running off the end of a cut-off file is expected here; what was read so far is kept.
        runCatching { while (samples.size <= SAMPLE_ROWS && rows.hasNext()) samples += rows.next().toList() }
        if (truncated && samples.isNotEmpty()) samples.removeLast()
        return CsvPreview(rows.headers, samples.take(SAMPLE_ROWS), rows.separator.toString())
    }

    /** The candidate that splits the header row into the most columns; a comma when none appears. */
    fun separator(headerLine: String): Char {
        val counts = IntArray(SEPARATORS.size)
        var quoted = false
        for (ch in headerLine) {
            if (ch == '"') quoted = !quoted
            if (!quoted) SEPARATORS.indexOf(ch).takeIf { it >= 0 }?.let { counts[it]++ }
        }
        val best = counts.indices.maxBy { counts[it] }
        return if (counts[best] == 0) ',' else SEPARATORS[best]
    }

    /** Headers become unique, non-empty names: a blank one is "Column 3", a repeat is "rate (2)". */
    fun cleanHeaders(raw: List<String>): List<String> {
        val seen = mutableMapOf<String, Int>()
        return raw.mapIndexed { index, header ->
            val name = header.removePrefix("﻿").trim().ifEmpty { "Column ${index + 1}" }
            val count = seen.merge(name, 1, Int::plus)!!
            if (count == 1) name else "$name ($count)"
        }
    }

    private fun rows(
        reader: Reader,
        separator: Char,
    ): MappingIterator<Array<String>> =
        mapper
            .readerFor(Array<String>::class.java)
            .with(CsvSchema.emptySchema().withColumnSeparator(separator))
            .readValues(reader)
}
