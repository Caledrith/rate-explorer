package explorer.ingest.csv

import com.fasterxml.jackson.module.kotlin.readValue
import explorer.json.Json
import org.jdbi.v3.core.Jdbi

/**
 * Remembers the mapping confirmed for a set of CSV headers, so the next file with the same
 * headers needs no mapping. There are no accounts, so a remembered mapping is shared by
 * everyone using this server; it is only ever a default that can be changed before loading.
 */
class SavedMappingRepository(
    private val jdbi: Jdbi,
) {
    /** The mapping last confirmed for these headers, field key to column header; empty when there is none. */
    fun find(headers: List<String>): Map<String, String> =
        jdbi.withHandle<Map<String, String>, Exception> { handle ->
            handle
                .createQuery("select mapping::text from saved_column_mapping where header_signature = :signature")
                .bind("signature", ColumnGuesser.signature(headers))
                .mapTo(String::class.java)
                .findOne()
                .map { Json.api.readValue<Map<String, String>>(it) }
                .orElse(emptyMap())
        }

    fun save(
        headers: List<String>,
        mapping: Map<String, String>,
    ) {
        jdbi.useHandle<Exception> { handle ->
            handle
                .createUpdate(
                    """
                    insert into saved_column_mapping (header_signature, mapping)
                    values (:signature, :mapping::jsonb)
                    on conflict (header_signature) do update set mapping = excluded.mapping, updated_at = now()
                    """.trimIndent(),
                ).bind("signature", ColumnGuesser.signature(headers))
                .bind("mapping", Json.api.writeValueAsString(mapping))
                .execute()
        }
    }
}
