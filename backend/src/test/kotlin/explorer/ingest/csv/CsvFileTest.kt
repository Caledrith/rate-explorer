package explorer.ingest.csv

import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class CsvFileTest {
    @Test
    fun `the preview returns cleaned headers and the first rows`() {
        val preview = CsvFile.preview("code, rate ,,rate\n99213,\"1,200.50\",x,y\n99214,90,,\n".toByteArray(), truncated = false)

        assertEquals(listOf("code", "rate", "Column 3", "rate (2)"), preview.headers)
        assertEquals(listOf(listOf("99213", "1,200.50", "x", "y"), listOf("99214", "90", "", "")), preview.sampleRows)
        assertEquals(",", preview.separator)
    }

    @Test
    fun `a slice that stops mid-file drops its last, possibly cut, row`() {
        val preview = CsvFile.preview("code,rate\n99213,80\n99214,9".toByteArray(), truncated = true)

        assertEquals(listOf(listOf("99213", "80")), preview.sampleRows)
    }

    @Test
    fun `tabs, semicolons and pipes are recognised as separators`() {
        assertEquals('\t', CsvFile.separator("code\trate\ttin"))
        assertEquals(';', CsvFile.separator("code;rate;\"a,b,c\""))
        assertEquals('|', CsvFile.separator("code|rate"))
        assertEquals(',', CsvFile.separator("code"))
        assertEquals(listOf("code", "rate"), CsvFile.preview("code;rate\n1;2\n".toByteArray(), truncated = false).headers)
    }

    @Test
    fun `a gzipped slice is unpacked`() {
        val packed =
            ByteArrayOutputStream()
                .also { out ->
                    GZIPOutputStream(out).use { it.write("code,rate\n99213,80\n".toByteArray()) }
                }.toByteArray()

        assertEquals(listOf("code", "rate"), CsvFile.preview(packed, truncated = false).headers)
    }

    @Test
    fun `bytes with no header row are refused`() {
        assertFailsWith<CsvFormatException> { CsvFile.preview(ByteArray(0), truncated = false) }
    }
}
