package explorer.ingest.csv

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ColumnGuesserTest {
    private fun suggest(
        headers: List<String>,
        samples: List<List<String>> = emptyList(),
        remembered: Map<String, String> = emptyMap(),
    ) = ColumnGuesser.suggest(headers, samples, remembered).associateBy { it.field }

    @Test
    fun `a header that is the field's own name maps exactly, however it is punctuated`() {
        val result = suggest(listOf("Billing Code", "BILLING-CODE-TYPE", "negotiated_rate", "TIN"))

        assertEquals("Billing Code", result.getValue("billing_code").column)
        assertEquals("exact", result.getValue("billing_code").confidence)
        assertEquals("BILLING-CODE-TYPE", result.getValue("billing_code_type").column)
        assertEquals("negotiated_rate", result.getValue("negotiated_rate").column)
        assertEquals("TIN", result.getValue("tin").column)
    }

    @Test
    fun `known other names are guessed, and an exact name is never taken by an alias`() {
        val result = suggest(listOf("code", "billing_code", "Rate", "EIN", "Provider Name", "POS", "Modifier"))

        // "code" is an alias of billing_code, but the exact header wins it.
        assertEquals("billing_code", result.getValue("billing_code").column)
        assertEquals("Rate", result.getValue("negotiated_rate").column)
        assertEquals("guessed", result.getValue("negotiated_rate").confidence)
        assertEquals("EIN", result.getValue("tin").column)
        assertEquals("Provider Name", result.getValue("business_name").column)
        assertEquals("POS", result.getValue("service_code").column)
        assertEquals("Modifier", result.getValue("billing_code_modifier").column)
    }

    @Test
    fun `a field with no matching column is left for the person to map`() {
        val result = suggest(listOf("cpt", "amount"))

        assertNull(result.getValue("tin").column)
        assertNull(result.getValue("tin").confidence)
        assertEquals(true, result.getValue("tin").required)
    }

    @Test
    fun `identifiers are recognised from their values when the header says nothing`() {
        val result =
            suggest(
                headers = listOf("cpt", "amount", "id_a", "id_b"),
                samples = listOf(listOf("99213", "80.00", "1881777464", "13-1624096"), listOf("99214", "90.00", "1932103413", "")),
            )

        assertEquals("id_a", result.getValue("npi").column)
        assertEquals("id_b", result.getValue("tin").column)
        assertEquals("guessed", result.getValue("tin").confidence)
    }

    @Test
    fun `a remembered mapping wins, but only for columns the file still has`() {
        val result =
            suggest(
                headers = listOf("code", "price", "our_price"),
                remembered = mapOf("negotiated_rate" to "our_price", "tin" to "gone"),
            )

        assertEquals("our_price", result.getValue("negotiated_rate").column)
        assertEquals("remembered", result.getValue("negotiated_rate").confidence)
        assertNull(result.getValue("tin").column)
    }

    @Test
    fun `the signature of a header set ignores column order and punctuation`() {
        assertEquals(ColumnGuesser.signature(listOf("Rate", "Billing Code")), ColumnGuesser.signature(listOf("billing_code", "RATE")))
    }
}
