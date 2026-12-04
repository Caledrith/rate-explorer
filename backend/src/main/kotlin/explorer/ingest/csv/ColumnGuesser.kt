package explorer.ingest.csv

/** Which column a field reads from, and how sure the suggestion is. */
data class FieldSuggestion(
    val field: String,
    val label: String,
    val required: Boolean,
    /** The header of the suggested column, or null when nothing fits. */
    val column: String?,
    /** "remembered", "exact", "guessed", or null when there is no suggestion. */
    val confidence: String?,
)

/**
 * Proposes a default column for each field so nobody has to map a whole file by hand.
 *
 * In order of trust: a mapping confirmed earlier for the same headers, a header that is the
 * field's own name, a header that is a known other name for it, and last the look of the
 * values (ten digits is an NPI, nine is a tax ID). A column is suggested for one field only.
 */
object ColumnGuesser {
    private val NPI_VALUE = Regex("^\\d{10}$")
    private val EIN_VALUE = Regex("^\\d{2}-?\\d{7}$")

    /** Headers compare by their letters and digits: "Billing Code", "billing_code" and "BILLING-CODE" are one name. */
    fun normalize(header: String): String = header.lowercase().filter(Char::isLetterOrDigit)

    /** Identifies a set of headers whatever order the columns come in. */
    fun signature(headers: List<String>): String = headers.map(::normalize).sorted().joinToString("|")

    fun suggest(
        headers: List<String>,
        sampleRows: List<List<String>> = emptyList(),
        remembered: Map<String, String> = emptyMap(),
    ): List<FieldSuggestion> {
        val chosen = mutableMapOf<CsvField, Pair<String, String>>()
        val taken = mutableSetOf<String>()

        fun choose(
            field: CsvField,
            column: String,
            confidence: String,
        ) {
            chosen[field] = column to confidence
            taken += column
        }

        fun free(field: CsvField) = field !in chosen

        // A remembered mapping is used only for columns this file still has.
        remembered.forEach { (key, column) ->
            val field = CsvField.fromKey(key) ?: return@forEach
            if (free(field) && column in headers && column !in taken) choose(field, column, "remembered")
        }
        // Every exact name is claimed before any alias, so "code" cannot take a column from "billing_code".
        CsvField.entries.filter(::free).forEach { field ->
            val own = normalize(field.key)
            headers.firstOrNull { it !in taken && normalize(it) == own }?.let { choose(field, it, "exact") }
        }
        CsvField.entries.filter(::free).forEach { field ->
            headers.firstOrNull { it !in taken && normalize(it) in field.aliases }?.let { choose(field, it, "guessed") }
        }
        // Only the two identifiers are recognisable from their values alone.
        mapOf(CsvField.NPI to NPI_VALUE, CsvField.TIN to EIN_VALUE).forEach { (field, pattern) ->
            if (!free(field)) return@forEach
            headers
                .withIndex()
                .firstOrNull { (index, header) ->
                    val values = sampleRows.mapNotNull { it.getOrNull(index)?.trim()?.takeIf(String::isNotEmpty) }
                    header !in taken && values.isNotEmpty() && values.all(pattern::matches)
                }?.let { choose(field, it.value, "guessed") }
        }

        return CsvField.entries.map { field ->
            val (column, confidence) = chosen[field] ?: (null to null)
            FieldSuggestion(field.key, field.label, field.required, column, confidence)
        }
    }
}
