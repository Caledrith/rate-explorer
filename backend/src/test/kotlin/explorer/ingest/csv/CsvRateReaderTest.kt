package explorer.ingest.csv

import explorer.TestDatabase
import explorer.ingest.BillingItemRow
import explorer.ingest.BulkLoader
import explorer.ingest.IngestStats
import explorer.ingest.PriceRow
import explorer.ingest.ProviderGroupRow
import explorer.ingest.RateFileFormatException
import explorer.ingest.RowSink
import java.math.BigDecimal
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class CsvRateReaderTest {
    private class Collected : RowSink {
        val groups = mutableListOf<ProviderGroupRow>()
        val items = mutableListOf<BillingItemRow>()
        val prices = mutableListOf<PriceRow>()

        override fun add(group: ProviderGroupRow) {
            groups += group
        }

        override fun add(item: BillingItemRow) {
            items += item
        }

        override fun add(price: PriceRow) {
            prices += price
        }
    }

    private val mapping =
        mapOf(
            "billing_code" to "code",
            "billing_code_type" to "type",
            "negotiated_rate" to "rate",
            "tin" to "ein",
            "npi" to "npi",
            "business_name" to "provider",
            "billing_class" to "class",
            "billing_code_modifier" to "mods",
            "expiration_date" to "expires",
        )

    private val file =
        """
        code,type,rate,ein,npi,provider,class,mods,expires
        99213,CPT,"${'$'}1,080.50",13-1624096,1881777464,Alpha  Clinic,Professional,tc;26,12/31/2026
        99213,CPT,"${'$'}1,080.50",13-1624096,1932103413,Alpha  Clinic,Professional,tc;26,12/31/2026
        99213,CPT,"${'$'}1,080.50",13-1624096,0,Alpha  Clinic,Professional,tc;26,12/31/2026
        99214,CPT,95,13-1624096,1881777464,Alpha  Clinic,Professional,,2026-12-31
        99214,CPT,-5,13-1624096,1881777464,Alpha Clinic,Professional,,
        ,CPT,95,13-1624096,1881777464,Alpha Clinic,Professional,,
        99214,CPT,95,,1881777464,Alpha Clinic,Professional,,

        99213,cpt,70,987654321,,Beta Health,institutional,,
        """.trimIndent()

    private fun read(
        text: String = file,
        columns: Map<String, String> = mapping,
    ): Pair<Collected, IngestStats> {
        val stats = IngestStats()
        val sink = Collected()
        CsvRateReader(stats).read(text.byteInputStream(), columns, sink)
        return sink to stats
    }

    @Test
    fun `consecutive rows that differ only in NPI become one price for one provider group`() {
        val (sink, stats) = read()

        val first = sink.prices.first()
        assertEquals(0, first.rate.compareTo(BigDecimal("1080.50")))
        assertEquals(2L, first.sourceRow)
        assertEquals(3, first.sourceRowCount)
        assertEquals(listOf("26", "TC"), first.modifiers)
        assertEquals("professional", first.billingClass)
        assertEquals(LocalDate.of(2026, 12, 31), first.expirationDate)
        assertEquals("99213", first.searchCode)

        val group = sink.groups.single { it.refId == first.providerRefId }
        assertEquals("131624096", group.tin)
        assertEquals("ein", group.tinType)
        assertEquals("Alpha Clinic", group.businessName)
        // The NPI of 0 is not an NPI: it is counted and left out, and the price still loads.
        assertEquals(listOf(1881777464L, 1932103413L), group.npis)
        assertEquals(1, stats.skippedNpis)
    }

    @Test
    fun `the whole file turns into the expected rows and counts`() {
        val (sink, stats) = read()

        assertEquals(listOf("99213" to "CPT", "99214" to "CPT", "99213" to "cpt"), sink.items.map { it.code to it.codeType })
        assertEquals(3, sink.prices.size)
        assertEquals(3, sink.groups.size)
        assertEquals(8, stats.csvRows)
        assertEquals(1, stats.skippedPrices)
        assertEquals(1, stats.skippedItems)
        assertEquals(1, stats.skippedProviderGroups)
        assertEquals(3, stats.prices)
        // A price points at an item and a group that were handed over before it.
        assertTrue(sink.prices.all { price -> sink.items.any { it.id == price.itemId } })
        assertEquals(emptyList(), sink.groups.last().npis)
    }

    @Test
    fun `the stored record is the first row as the file wrote it, keyed by its headers`() {
        val raw =
            read()
                .first.prices
                .first()
                .raw

        assertTrue(raw.contains("\"rate\":\"${'$'}1,080.50\""), raw)
        assertTrue(raw.contains("\"provider\":\"Alpha  Clinic\""), raw)
    }

    @Test
    fun `the same provider group is reused when it comes back later in the file`() {
        val text =
            """
            code,type,rate,ein,npi
            99213,CPT,80,131624096,1881777464
            99214,CPT,90,131624096,1881777464
            99213,CPT,80,131624096,1881777464
            """.trimIndent()
        val columns = mapping.filterKeys { it in setOf("billing_code", "billing_code_type", "negotiated_rate", "tin", "npi") }

        val (sink, _) = read(text, columns)

        assertEquals(1, sink.groups.size)
        assertEquals(2, sink.items.size)
        assertEquals(3, sink.prices.size)
    }

    @Test
    fun `a mapping that does not fit the file is refused with the reason`() {
        val missingColumn = assertFailsWith<RateFileFormatException> { read(columns = mapping + ("npi" to "nope")) }
        assertTrue(missingColumn.message!!.contains("nope"))

        val missingField = assertFailsWith<RateFileFormatException> { read(columns = mapping - "tin") }
        assertTrue(missingField.message!!.contains("Tax ID"))
    }

    @Test
    fun `amounts, dates and lists are read the way spreadsheets write them`() {
        assertEquals(BigDecimal("1234.50"), CsvRateReader.parseRate(" $1,234.50 "))
        assertEquals(BigDecimal("45"), CsvRateReader.parseRate("45%"))
        assertEquals(null, CsvRateReader.parseRate("call us"))
        assertEquals(LocalDate.of(2026, 3, 9), CsvRateReader.parseDate("3/9/2026"))
        assertEquals(null, CsvRateReader.parseDate("soon"))
        assertEquals(listOf("11", "22"), CsvRateReader.list("11 | 22"))
    }

    @Test
    fun `the rows load into Postgres with their row numbers`() {
        TestDatabase.fresh().use { database ->
            database.dataSource.connection.use { connection ->
                val id =
                    connection.createStatement().use { statement ->
                        statement
                            .executeQuery(
                                "insert into source_file (index_url, reporting_structure_index, file_url, file_name, format) " +
                                    "values ('test', 0, 'upload:test', 'rates.csv', 'csv') returning id",
                            ).use { rows ->
                                rows.next()
                                rows.getLong(1)
                            }
                    }
                val loader = BulkLoader(connection, id)
                CsvRateReader(IngestStats()).read(file.byteInputStream(), mapping, loader)
                loader.flush()
            }
            val stored =
                database.jdbi.withHandle<List<Pair<Long, Int>>, Exception> { handle ->
                    handle
                        .createQuery("select source_row, source_row_count from price_record order by id")
                        .map { rows, _ -> rows.getLong(1) to rows.getInt(2) }
                        .list()
                }
            val npiRows =
                database.jdbi.withHandle<Int, Exception> { handle ->
                    handle
                        .createQuery(
                            "select count(*) from provider_group_npi where source_file_id is not null",
                        ).mapTo(Int::class.java)
                        .one()
                }

            assertEquals(listOf(2L to 3, 5L to 1, 10L to 1), stored)
            assertEquals(3, npiRows)
        }
    }
}
