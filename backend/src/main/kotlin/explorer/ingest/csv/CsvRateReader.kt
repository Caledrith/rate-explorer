package explorer.ingest.csv

import explorer.ingest.BillingItemRow
import explorer.ingest.IdAllocator
import explorer.ingest.IngestStats
import explorer.ingest.MatchKind
import explorer.ingest.Normalizer
import explorer.ingest.PriceRow
import explorer.ingest.ProviderGroupRow
import explorer.ingest.RateFileFormatException
import explorer.ingest.RowSink
import explorer.json.Json
import explorer.json.parseIsoDateOrNull
import java.io.InputStream
import java.math.BigDecimal
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

/**
 * Turns a CSV rate file into the same rows the JSON file produces, through a column mapping.
 *
 * The file is one row per price per NPI. Consecutive rows that say the same thing for the
 * same tax ID and differ only in NPI are folded into one price for a provider group holding
 * those NPIs, which is how the JSON file writes it. A file sorted that way therefore loads
 * about as compactly as JSON; an unsorted one still loads correctly, as more, smaller groups.
 *
 * Like the JSON normalizer it is lenient: a row that cannot be used is skipped and counted.
 * Memory holds one entry per distinct code and per distinct provider group, never the rows.
 */
class CsvRateReader(
    private val stats: IngestStats,
    private val groupIds: IdAllocator = IdAllocator(),
    private val itemIds: IdAllocator = IdAllocator(),
    private val priceIds: IdAllocator = IdAllocator(),
) {
    private data class ItemKey(
        val codeType: String,
        val code: String,
        val codeTypeVersion: String?,
        val name: String?,
        val description: String?,
        val negotiationArrangement: String?,
    )

    private data class GroupKey(
        val tinType: String,
        val tin: String,
        val businessName: String?,
        val npis: List<Long>,
    )

    /** Everything about a row except its NPI. Rows with equal keys are one price. */
    private data class PriceKey(
        val item: ItemKey,
        val tinType: String,
        val tin: String,
        val businessName: String?,
        val rate: BigDecimal,
        val negotiatedType: String?,
        val billingClass: String?,
        val setting: String?,
        val serviceCodes: List<String>,
        val modifiers: List<String>,
        val expirationDate: LocalDate?,
        val additionalInformation: String?,
    )

    private class Run(
        val key: PriceKey,
        val firstRow: Long,
        val raw: String,
    ) {
        val npis = sortedSetOf<Long>()
        var rows = 0
    }

    private val items = HashMap<ItemKey, Long>()
    private val groups = HashMap<GroupKey, Long>()

    /**
     * Reads every row of [input] into [sink]. [mapping] is field key to column header.
     * Throws [RateFileFormatException] when the mapping does not fit the file.
     */
    fun read(
        input: InputStream,
        mapping: Map<String, String>,
        sink: RowSink,
    ) {
        val rows =
            try {
                CsvFile.open(input)
            } catch (e: CsvFormatException) {
                throw RateFileFormatException(e.message ?: "The file is not a CSV file.")
            }
        val columns = columnIndexes(mapping, rows.headers)

        var rowNumber = 1L
        var run: Run? = null
        while (rows.hasNext()) {
            val cells = rows.next()
            rowNumber++
            if (cells.all { it.isBlank() }) continue
            stats.csvRows++

            fun cell(field: CsvField): String? = columns[field]?.let(cells::getOrNull)?.trim()?.takeIf(String::isNotEmpty)

            val key = priceKey(::cell)
            val finished = run
            if (finished != null && finished.key != key) {
                emit(finished, sink)
                run = null
            }
            if (key == null) continue
            val current = run ?: Run(key, rowNumber, raw(rows.headers, cells))
            run = current
            current.rows++
            cell(CsvField.NPI)?.let { written ->
                val npi = written.toLongOrNull()?.takeIf { it in NPI_RANGE }
                if (npi == null) stats.skippedNpis++ else current.npis += npi
            }
        }
        run?.let { emit(it, sink) }
    }

    private fun columnIndexes(
        mapping: Map<String, String>,
        headers: List<String>,
    ): Map<CsvField, Int> {
        val columns =
            mapping.entries.associate { (key, header) ->
                val field = CsvField.fromKey(key) ?: throw RateFileFormatException("\"$key\" is not a field a column can be mapped to.")
                val index = headers.indexOf(header)
                if (index < 0) throw RateFileFormatException("The file has no column named \"$header\" (mapped to ${field.label}).")
                field to index
            }
        val missing = CsvField.requiredFields.filter { it !in columns }
        if (missing.isNotEmpty()) {
            throw RateFileFormatException("Choose a column for: ${missing.joinToString(", ") { it.label }}.")
        }
        return columns
    }

    /** The row as a price, or null (and counted) when a value it cannot do without is missing or unusable. */
    private fun priceKey(cell: (CsvField) -> String?): PriceKey? {
        val codeType = cell(CsvField.BILLING_CODE_TYPE)
        val code = cell(CsvField.BILLING_CODE)?.uppercase()
        if (codeType == null || code == null) {
            stats.skippedItems++
            return null
        }
        val tinValue = cell(CsvField.TIN)
        if (tinValue == null) {
            stats.skippedProviderGroups++
            return null
        }
        val rate = cell(CsvField.NEGOTIATED_RATE)?.let(::parseRate)?.takeIf(Normalizer::isUsableRate)
        if (rate == null) {
            stats.skippedPrices++
            return null
        }
        val tinType = cell(CsvField.TIN_TYPE)?.lowercase() ?: "ein"
        return PriceKey(
            item =
                ItemKey(
                    codeType = codeType,
                    code = code,
                    codeTypeVersion = cell(CsvField.BILLING_CODE_TYPE_VERSION),
                    name = cell(CsvField.NAME),
                    description = cell(CsvField.DESCRIPTION),
                    negotiationArrangement = cell(CsvField.NEGOTIATION_ARRANGEMENT),
                ),
            tinType = tinType,
            tin = Normalizer.normalizeTin(tinType, tinValue),
            businessName = cell(CsvField.BUSINESS_NAME)?.let(Normalizer::normalizeName),
            rate = rate,
            negotiatedType = cell(CsvField.NEGOTIATED_TYPE),
            billingClass = cell(CsvField.BILLING_CLASS)?.lowercase(),
            setting = cell(CsvField.SETTING)?.lowercase(),
            serviceCodes = list(cell(CsvField.SERVICE_CODE)).sorted(),
            modifiers = list(cell(CsvField.BILLING_CODE_MODIFIER)).map(String::uppercase).sorted(),
            expirationDate = cell(CsvField.EXPIRATION_DATE)?.let(::parseDate),
            additionalInformation = cell(CsvField.ADDITIONAL_INFORMATION),
        )
    }

    private fun emit(
        run: Run,
        sink: RowSink,
    ) {
        val key = run.key
        val itemId =
            items.getOrPut(key.item) {
                val item =
                    BillingItemRow(
                        id = itemIds.next(),
                        itemIndex = items.size,
                        codeType = key.item.codeType,
                        codeTypeVersion = key.item.codeTypeVersion,
                        code = key.item.code,
                        name = key.item.name,
                        description = key.item.description,
                        negotiationArrangement = key.item.negotiationArrangement,
                    )
                stats.items++
                sink.add(item)
                item.id
            }
        val npis = run.npis.toList()
        val refId =
            groups.getOrPut(GroupKey(key.tinType, key.tin, key.businessName, npis)) {
                val refId = groups.size + 1L
                stats.providerGroups++
                stats.npis += npis.size
                sink.add(ProviderGroupRow(groupIds.next(), refId, 0, key.tinType, key.tin, key.businessName, npis))
                refId
            }
        // Each price gets its own position, so the same rate written in two places counts as two.
        val position = stats.prices++
        sink.add(
            PriceRow(
                id = priceIds.next(),
                itemId = itemId,
                rateIndex = 0,
                priceIndex = position,
                providerRefId = refId,
                negotiatedType = key.negotiatedType,
                rate = key.rate,
                expirationDate = key.expirationDate,
                billingClass = key.billingClass,
                setting = key.setting,
                serviceCodes = key.serviceCodes,
                modifiers = key.modifiers,
                additionalInformation = key.additionalInformation,
                // The revenue-code rule that reads additional_information belongs to one JSON
                // publisher; a CSV row is searchable by the code in its code column.
                searchCode = key.item.code,
                matchKind = MatchKind.BILLING_CODE,
                raw = run.raw,
                sourceRow = run.firstRow,
                sourceRowCount = run.rows,
            ),
        )
    }

    companion object {
        private val NPI_RANGE = 1_000_000_000L..9_999_999_999L
        private val LIST_SEPARATORS = Regex("[;|,\\s]+")
        private val US_DATE = DateTimeFormatter.ofPattern("M/d/uuuu")

        /** The row as the file wrote it, keyed by its own headers, for the detail view. */
        private fun raw(
            headers: List<String>,
            cells: Array<String>,
        ): String {
            val node = Json.exact.createObjectNode()
            headers.forEachIndexed { index, header -> node.put(header, cells.getOrNull(index).orEmpty()) }
            return node.toString()
        }

        /** Amounts as spreadsheets write them: "$1,234.50" and "45%" are 1234.50 and 45. */
        fun parseRate(text: String): BigDecimal? =
            text
                .filterNot { it == '$' || it == ',' || it.isWhitespace() }
                .removeSuffix("%")
                .toBigDecimalOrNull()

        /** 2026-12-31 or 12/31/2026; anything else is no date. */
        fun parseDate(text: String): LocalDate? =
            parseIsoDateOrNull(text) ?: try {
                LocalDate.parse(text.trim(), US_DATE)
            } catch (_: DateTimeParseException) {
                null
            }

        /** A cell holding several values, such as modifiers "26;TC" or places of service "11 22". */
        fun list(cell: String?): List<String> = cell?.split(LIST_SEPARATORS)?.filter(String::isNotEmpty).orEmpty()
    }
}
