package explorer.source

import com.fasterxml.jackson.module.kotlin.readValue
import explorer.json.Json
import org.jdbi.v3.core.Handle
import org.jdbi.v3.core.Jdbi
import java.sql.ResultSet
import java.time.Instant
import java.time.LocalDate

/** A loaded rate file as the UI describes it: where it came from and what it contains. */
data class SourceFileInfo(
    val id: Long,
    /** "index" for the file the configured index points to, "upload" for one sent from a browser. */
    val origin: String,
    /** "json" or "csv". */
    val format: String,
    /** For a CSV file, which column each field was read from (field key to column header). */
    val columnMapping: Map<String, String>?,
    /** The index fields are null for an upload, which has no index. */
    val indexUrl: String?,
    val indexFileName: String?,
    val reportingStructureIndex: Int?,
    val planGroupLabel: String?,
    val planCount: Int,
    val fileUrl: String,
    val fileName: String,
    val fileDescription: String?,
    val reportingEntityName: String?,
    val reportingEntityType: String?,
    val schemaVersion: String?,
    val lastUpdatedOn: LocalDate?,
    val byteSize: Long?,
    val ingestedAt: Instant,
    val codeCount: Int,
    val providerCount: Int,
    val stats: Map<String, Any?>,
)

class SourceFileRepository(
    private val jdbi: Jdbi,
) {
    fun find(id: Long): SourceFileInfo? = jdbi.withHandle<SourceFileInfo?, Exception> { handle -> find(handle, id) }

    /** Files sent from a browser, newest first. */
    fun uploads(): List<SourceFileInfo> =
        jdbi.withHandle<List<SourceFileInfo>, Exception> { handle ->
            handle
                .createQuery("$SELECT where sf.origin = 'upload' order by sf.ingested_at desc, sf.id desc")
                .map { rows, _ -> info(rows) }
                .list()
        }

    /**
     * Removes an uploaded file and, by cascade, every row loaded from it. The file the index
     * points to is not removable this way: it would only be loaded again at the next start.
     */
    fun deleteUpload(id: Long): Boolean =
        jdbi.withHandle<Int, Exception> { handle ->
            handle.createUpdate("delete from source_file where id = :id and origin = 'upload'").bind("id", id).execute()
        } > 0

    companion object {
        private val SELECT =
            """
            select sf.*,
                   (select count(*) from code_catalog c where c.source_file_id = sf.id) as code_count,
                   (select count(*) from provider p where p.source_file_id = sf.id)     as provider_count
            from source_file sf
            """.trimIndent()

        /** Reads through an existing handle so callers can stay inside their own transaction. */
        fun find(
            handle: Handle,
            id: Long,
        ): SourceFileInfo? =
            handle
                .createQuery("$SELECT where sf.id = :id")
                .bind("id", id)
                .map { rows, _ -> info(rows) }
                .findOne()
                .orElse(null)

        private fun info(rows: ResultSet): SourceFileInfo {
            val indexUrl: String? = rows.getString("index_url")
            return SourceFileInfo(
                id = rows.getLong("id"),
                origin = rows.getString("origin"),
                format = rows.getString("format"),
                columnMapping = rows.getString("column_mapping")?.let { Json.api.readValue<Map<String, String>>(it) },
                indexUrl = indexUrl,
                indexFileName = indexUrl?.substringBefore('?')?.substringAfterLast('/'),
                reportingStructureIndex = rows.getInt("reporting_structure_index").takeIf { !rows.wasNull() },
                planGroupLabel = rows.getString("plan_group_label"),
                planCount = rows.getInt("plan_count"),
                fileUrl = rows.getString("file_url"),
                fileName = rows.getString("file_name"),
                fileDescription = rows.getString("file_description"),
                reportingEntityName = rows.getString("reporting_entity_name"),
                reportingEntityType = rows.getString("reporting_entity_type"),
                schemaVersion = rows.getString("schema_version"),
                lastUpdatedOn = rows.getObject("last_updated_on", LocalDate::class.java),
                byteSize = rows.getLong("byte_size").takeIf { !rows.wasNull() },
                ingestedAt = rows.getTimestamp("ingested_at").toInstant(),
                codeCount = rows.getInt("code_count"),
                providerCount = rows.getInt("provider_count"),
                stats = Json.api.readValue(rows.getString("stats")),
            )
        }
    }
}
