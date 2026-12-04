package explorer.ingest

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.JsonNode
import explorer.config.AppConfig
import explorer.db.Database
import explorer.ingest.csv.CsvRateReader
import explorer.json.Json
import explorer.json.parseIsoDateOrNull
import explorer.toc.IndexFormatException
import explorer.toc.IndexUnavailableException
import explorer.toc.NoRateFileException
import explorer.toc.RateFileSelector
import explorer.toc.ReportingPlan
import explorer.toc.TocClient
import org.slf4j.LoggerFactory
import java.io.EOFException
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.SQLException
import java.sql.Types
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import java.util.zip.GZIPInputStream
import java.util.zip.ZipException
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

enum class IngestPhase { FETCHING_INDEX, DOWNLOADING, PARSING, INDEXING }

enum class IngestErrorKind { INDEX, FETCH, PARSE, DATABASE, UNEXPECTED }

sealed interface IngestState {
    data object Idle : IngestState

    data class Loading(
        val phase: IngestPhase,
        val bytesDone: Long,
        val bytesTotal: Long?,
        val fileName: String?,
    ) : IngestState

    data class Ready(
        val sourceFileId: Long,
        /** Set when the app is serving an earlier load because the latest attempt failed. */
        val warning: String? = null,
    ) : IngestState

    data class Failed(
        val kind: IngestErrorKind,
        val message: String,
        val fileName: String?,
    ) : IngestState
}

/** What became of a file sent from the browser. */
sealed interface UploadOutcome {
    /** [created] is false when the same bytes were already loaded and nothing was read again. */
    data class Loaded(
        val sourceFileId: Long,
        val created: Boolean,
    ) : UploadOutcome

    /** Another file is being read into the database; loads run one at a time. */
    data object Busy : UploadOutcome

    data class Rejected(
        val kind: IngestErrorKind,
        val message: String,
    ) : UploadOutcome
}

/** Where a file came from, as recorded with it. An upload has no index, structure or plans. */
private data class FileSource(
    val origin: String,
    val indexUrl: String?,
    val structureIndex: Int?,
    val planGroupLabel: String?,
    val plans: List<ReportingPlan>,
    val fileUrl: String,
    val fileName: String,
    val description: String?,
    /** For a CSV file, which column each field is read from; null for JSON. */
    val columnMapping: Map<String, String>? = null,
) {
    val format: String get() = if (columnMapping == null) "json" else "csv"
}

/**
 * Runs the pipeline index -> rate file -> database and reports where it is.
 *
 * It never throws into the web server: any failure becomes [IngestState.Failed], which the
 * UI shows with a retry button. Loading replaces a file's rows inside one transaction, so
 * searches see either the previous complete data or the new complete data.
 */
class IngestionService(
    private val config: AppConfig,
    private val database: Database,
    private val fetcher: Fetcher = Fetcher(),
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val running = AtomicBoolean(false)

    private val terminal = AtomicReference<IngestState>(IngestState.Idle)
    private val activeUrl = AtomicReference<String?>(null)
    private val phase = AtomicReference(IngestPhase.FETCHING_INDEX)
    private val bytesDone = AtomicLong()
    private val bytesTotal = AtomicLong(-1)
    private val fileName = AtomicReference<String?>(null)

    /** Row ids are handed out from the highest one in use, so only one file is read in at a time. */
    private val loadLock = ReentrantLock()

    fun state(): IngestState =
        if (running.get()) {
            IngestState.Loading(phase.get(), bytesDone.get(), bytesTotal.get().takeIf { it >= 0 }, fileName.get())
        } else {
            terminal.get()
        }

    /**
     * URL of the rate file this configuration points at, once a load of it has succeeded.
     * Searches and the status page both follow it, so they always describe the same file.
     * It names the file by URL rather than row id because a reload gives the file a new id;
     * a search resolves the id inside its own snapshot and so never sees a half-replaced file.
     */
    fun activeFileUrl(): String? = activeUrl.get()

    /** Starts a load in the background. Returns false when one is already running. */
    fun startAsync(force: Boolean = false): Boolean {
        if (!running.compareAndSet(false, true)) return false
        thread(name = "ingest", isDaemon = true) { runGuarded(force) }
        return true
    }

    /** Runs a load on the calling thread. Used by tests. */
    fun runNow(force: Boolean = false): IngestState {
        if (!running.compareAndSet(false, true)) return state()
        runGuarded(force)
        return state()
    }

    /**
     * Loads a file received from the browser, already saved at [path]. It runs on the calling
     * thread and leaves the status of the configured file alone: an upload that fails says so
     * to the person who sent it and changes nothing for anyone else.
     */
    fun loadUpload(
        path: Path,
        uploadedName: String,
        sha256: String,
        /** Given for a CSV file: field key to column header. Without it the file is read as JSON. */
        columnMapping: Map<String, String>? = null,
    ): UploadOutcome {
        val url = uploadUrl(sha256)
        // The same bytes are not read twice, unless they are a CSV file sent with different columns.
        sourceFileId(url)?.let { if (columnMapping(it) == columnMapping) return UploadOutcome.Loaded(it, created = false) }
        if (!loadLock.tryLock()) return UploadOutcome.Busy
        return try {
            val source =
                FileSource(
                    origin = "upload",
                    indexUrl = null,
                    structureIndex = null,
                    planGroupLabel = null,
                    plans = emptyList(),
                    fileUrl = url,
                    fileName = uploadedName,
                    description = null,
                    columnMapping = columnMapping,
                )
            val id = load(path, source, reportProgress = false)
            log.info("Loaded upload {} as source_file {}", uploadedName, id)
            UploadOutcome.Loaded(id, created = true)
        } catch (e: Throwable) {
            val failure = classify(e, uploadedName)
            log.warn("Upload {} was not loaded ({}): {}", uploadedName, failure.kind, failure.message)
            UploadOutcome.Rejected(failure.kind, failure.message)
        } finally {
            loadLock.unlock()
        }
    }

    private fun runGuarded(force: Boolean) {
        try {
            enter(IngestPhase.FETCHING_INDEX, total = null)
            fileName.set(null)
            terminal.set(run(force))
        } catch (e: Throwable) {
            // Throwable, not Exception: running out of memory on a huge file must also end in
            // a visible failure rather than a status stuck on "loading".
            val failure = classify(e, fileName.get())
            log.error("Ingestion failed ({}): {}", failure.kind, failure.message, e)
            // Keep serving data from an earlier successful load if there is one.
            val previous = terminal.get() as? IngestState.Ready
            terminal.set(previous?.copy(warning = failure.message) ?: failure)
        } finally {
            running.set(false)
        }
    }

    private fun run(force: Boolean): IngestState {
        val indexUrl = URI.create(config.indexUrl)
        val selected =
            try {
                RateFileSelector.select(TocClient(fetcher).fetch(indexUrl), indexUrl, config.planNameContains)
            } catch (e: Exception) {
                val problem = if (e is IOException) IndexUnavailableException("The index file could not be fetched. ${e.message}", e) else e
                // The index is unreachable or unusable. Data loaded from it earlier is still good.
                val existing = latestSourceFileForIndex(config.indexUrl) ?: throw problem
                val warning = "The index could not be checked (${classify(problem, null).message}); showing the file loaded earlier."
                log.warn(warning)
                activeUrl.set(existing.fileUrl)
                return IngestState.Ready(existing.id, warning)
            }
        fileName.set(selected.fileName)
        log.info("Index selected reporting_structure[{}]: {}", selected.structureIndex, selected.url)
        if (selected.filesInStructure > 1) {
            log.warn("That reporting structure lists {} in-network files; only the first is loaded", selected.filesInStructure)
        }

        if (!force) {
            sourceFileId(selected.url.toString())?.let { id ->
                log.info("Rate file already loaded as source_file {}; skipping ingestion", id)
                activeUrl.set(selected.url.toString())
                return IngestState.Ready(id)
            }
        }

        enter(IngestPhase.DOWNLOADING, total = null)
        val path =
            RateFileDownloader(fetcher, config.cacheDir).fetch(selected.url) { done, total ->
                bytesDone.set(done)
                bytesTotal.set(total ?: -1)
            }

        val source =
            FileSource(
                origin = "index",
                indexUrl = config.indexUrl,
                structureIndex = selected.structureIndex,
                planGroupLabel = selected.planGroupLabel,
                plans = selected.plans,
                fileUrl = selected.url.toString(),
                fileName = selected.fileName,
                description = selected.description,
            )
        val id = loadLock.withLock { load(path, source, reportProgress = true) }
        activeUrl.set(selected.url.toString())
        log.info("Loaded {} as source_file {}", selected.fileName, id)
        return IngestState.Ready(id)
    }

    private fun load(
        path: Path,
        source: FileSource,
        reportProgress: Boolean,
    ): Long {
        val sourceFileId =
            database.dataSource.connection.use { connection ->
                connection.autoCommit = false
                try {
                    // Replacing a file is delete-then-insert in one transaction; cascades remove its old rows.
                    connection.update("delete from source_file where file_url = ?", source.fileUrl)
                    val id = insertSourceFile(connection, source, Files.size(path))
                    insertPlans(connection, id, source.plans)
                    copyRates(connection, id, path, reportProgress, source.columnMapping)
                    connection.commit()
                    id
                } catch (e: Throwable) {
                    connection.rollback()
                    throw e
                }
            }
        // Fresh statistics keep the search queries on their indexes. The load has already
        // committed, so a failure here is logged and not reported as a failed load.
        runCatching { database.jdbi.useHandle<Exception> { it.execute("analyze") } }
            .onFailure { log.warn("ANALYZE after the load failed", it) }
        return sourceFileId
    }

    /** Streams the file into the base tables, then derives the per-file lookup tables. */
    private fun copyRates(
        connection: Connection,
        sourceFileId: Long,
        path: Path,
        reportProgress: Boolean,
        columnMapping: Map<String, String>?,
    ) {
        val stats = IngestStats()
        val groupIds = IdAllocator(connection.maxId("provider_group"))
        val itemIds = IdAllocator(connection.maxId("billing_item"))
        val priceIds = IdAllocator(connection.maxId("price_record"))
        val normalizer = Normalizer(stats, groupIds, itemIds, priceIds)
        val loader = BulkLoader(connection, sourceFileId)

        if (reportProgress) enter(IngestPhase.PARSING, total = Files.size(path))
        val parseStarted = System.nanoTime()
        val header =
            open(path, reportProgress).use { input ->
                if (columnMapping != null) {
                    // A CSV file has no header fields of its own: no entity, version or date.
                    CsvRateReader(stats, groupIds, itemIds, priceIds).read(input, columnMapping, loader)
                    return@use RateFileHeader()
                }
                InNetworkStreamParser().parse(
                    input,
                    object : RateFileHandler {
                        override fun providerReference(node: JsonNode) = normalizer.providerReference(node).forEach(loader::add)

                        override fun inNetworkItem(
                            index: Int,
                            node: JsonNode,
                        ) {
                            normalizer.item(index, node)?.let(loader::add)
                        }

                        override fun unknownTopLevelField(name: String) {
                            stats.unknownTopLevelFields += name
                        }
                    },
                )
            }
        loader.flush()
        val indexStarted = System.nanoTime()
        log.info("Parsed and copied {} prices in {} ms", stats.prices, (indexStarted - parseStarted) / 1_000_000)

        if (reportProgress) enter(IngestPhase.INDEXING, total = null)
        // The rows just copied are invisible to the planner until they are analyzed, and the
        // statistics it does have describe the files loaded before. Left alone, a large file
        // loaded after a small one is derived with plans sized for the small one, which takes
        // minutes instead of seconds.
        for (table in listOf("provider_group", "billing_item", "price_record")) {
            connection.update("analyze $table")
        }
        connection.update(DERIVE_PROVIDERS, sourceFileId)
        connection.update(BUILD_CODE_CATALOG, sourceFileId)
        connection.update(
            UPDATE_SOURCE_FILE,
            header.reportingEntityName,
            header.reportingEntityType,
            header.version,
            header.lastUpdatedOn?.let(::parseIsoDateOrNull),
            Json.api.writeValueAsString(stats.toMap()),
            sourceFileId,
        )
        log.info("Derived providers and the code catalog in {} ms", (System.nanoTime() - indexStarted) / 1_000_000)
    }

    /** Opens the saved file, counting compressed bytes read so progress matches the file size. */
    private fun open(
        path: Path,
        reportProgress: Boolean,
    ): InputStream {
        val file = Files.newInputStream(path).buffered(1 shl 16)
        val counting = if (reportProgress) countingBytes(file) else file
        return if (path.fileName.toString().endsWith(".gz")) GZIPInputStream(counting, 1 shl 16) else counting
    }

    private fun countingBytes(file: InputStream): InputStream =
        object : FilterInputStream(file) {
            override fun read(): Int = super.read().also { if (it >= 0) bytesDone.incrementAndGet() }

            override fun read(
                b: ByteArray,
                off: Int,
                len: Int,
            ): Int = super.read(b, off, len).also { if (it > 0) bytesDone.addAndGet(it.toLong()) }
        }

    private fun enter(
        next: IngestPhase,
        total: Long?,
    ) {
        phase.set(next)
        bytesDone.set(0)
        bytesTotal.set(total ?: -1)
    }

    private fun sourceFileId(fileUrl: String): Long? =
        database.jdbi.withHandle<Long?, Exception> { handle ->
            handle
                .createQuery("select id from source_file where file_url = :url")
                .bind("url", fileUrl)
                .mapTo(Long::class.javaObjectType)
                .findOne()
                .orElse(null)
        }

    private fun columnMapping(sourceFileId: Long): Map<String, String>? =
        database.jdbi.withHandle<Map<String, String>?, Exception> { handle ->
            handle
                .createQuery("select column_mapping::text from source_file where id = :id")
                .bind("id", sourceFileId)
                .mapTo(String::class.java)
                .findOne()
                .map { Json.api.readValue(it, object : TypeReference<Map<String, String>>() {}) }
                .orElse(null)
        }

    private data class LoadedFile(
        val id: Long,
        val fileUrl: String,
    )

    private fun latestSourceFileForIndex(indexUrl: String): LoadedFile? =
        database.jdbi.withHandle<LoadedFile?, Exception> { handle ->
            handle
                .createQuery("select id, file_url from source_file where index_url = :url order by ingested_at desc, id desc limit 1")
                .bind("url", indexUrl)
                .map { rows, _ -> LoadedFile(rows.getLong("id"), rows.getString("file_url")) }
                .findOne()
                .orElse(null)
        }

    private fun insertSourceFile(
        connection: Connection,
        source: FileSource,
        byteSize: Long,
    ): Long =
        connection
            .prepareStatement(
                """
                insert into source_file (origin, index_url, reporting_structure_index, plan_group_label, plan_count,
                                         file_url, file_name, file_description, byte_size, format, column_mapping)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb)
                returning id
                """.trimIndent(),
            ).use { statement ->
                statement.setString(1, source.origin)
                statement.setString(2, source.indexUrl)
                statement.setObject(3, source.structureIndex, Types.INTEGER)
                statement.setString(4, source.planGroupLabel)
                statement.setInt(5, source.plans.size)
                statement.setString(6, source.fileUrl)
                statement.setString(7, source.fileName)
                statement.setString(8, source.description)
                statement.setLong(9, byteSize)
                statement.setString(10, source.format)
                statement.setString(11, source.columnMapping?.let(Json.api::writeValueAsString))
                statement.executeQuery().use { rows ->
                    rows.next()
                    rows.getLong(1)
                }
            }

    private fun insertPlans(
        connection: Connection,
        sourceFileId: Long,
        plans: List<ReportingPlan>,
    ) {
        connection
            .prepareStatement(
                "insert into plan (source_file_id, plan_name, plan_id_type, plan_id, plan_market_type) values (?, ?, ?, ?, ?)",
            ).use { statement ->
                plans.filter { !it.planName.isNullOrBlank() }.forEach { plan ->
                    statement.setLong(1, sourceFileId)
                    statement.setString(2, plan.planName)
                    statement.setString(3, plan.planIdType)
                    statement.setString(4, plan.planId)
                    statement.setString(5, plan.planMarketType)
                    statement.addBatch()
                }
                statement.executeBatch()
            }
    }

    private fun classify(
        e: Throwable,
        name: String?,
    ): IngestState.Failed =
        when (e) {
            is NoRateFileException, is IndexFormatException, is IndexUnavailableException ->
                IngestState.Failed(IngestErrorKind.INDEX, e.message ?: "The index file could not be used.", name)
            is FetchException -> IngestState.Failed(IngestErrorKind.FETCH, e.message ?: "The download failed.", name)
            is JsonProcessingException -> IngestState.Failed(IngestErrorKind.PARSE, parseMessage(e), name)
            is RateFileFormatException ->
                IngestState.Failed(
                    IngestErrorKind.PARSE,
                    e.message ?: "The file is not an in-network file.",
                    name,
                )
            // The file arrived but cannot be unpacked: a problem with its contents, not with fetching it.
            is ZipException, is EOFException ->
                IngestState.Failed(
                    IngestErrorKind.PARSE,
                    "The compressed file could not be unpacked (${e.message ?: e.javaClass.simpleName}). It may be damaged or cut off.",
                    name,
                )
            is SQLException -> IngestState.Failed(IngestErrorKind.DATABASE, e.message ?: "The database rejected the load.", name)
            is IOException -> IngestState.Failed(IngestErrorKind.FETCH, e.message ?: e.javaClass.simpleName, name)
            else -> IngestState.Failed(IngestErrorKind.UNEXPECTED, e.message ?: e.javaClass.simpleName, name)
        }

    companion object {
        /** The file_url an upload is stored under: its content, not where it came from, identifies it. */
        fun uploadUrl(sha256: String): String = "upload:$sha256"

        /**
         * One row per tax ID. The name shown is the spelling used by the most provider groups;
         * ties go to the first in byte order so the choice is stable.
         */
        private val DERIVE_PROVIDERS =
            """
            insert into provider (source_file_id, tin, tin_type, name, name_count)
            select distinct on (tin)
                   source_file_id, tin, tin_type, coalesce(business_name, tin),
                   count(*) over (partition by tin)
            from (select source_file_id, tin, min(tin_type) as tin_type, business_name, count(*) as uses
                  from provider_group
                  where source_file_id = ?
                  group by source_file_id, tin, business_name) names
            order by tin, uses desc, business_name collate "C"
            """.trimIndent()

        /** One row per searchable code, with the type and names of the item filed under the code itself, if any. */
        private val BUILD_CODE_CATALOG =
            """
            insert into code_catalog (source_file_id, code, code_type, name, description, provider_count)
            select pr.source_file_id,
                   pr.search_code,
                   min(bi.billing_code_type) filter (where pr.match_kind = 'billing_code'),
                   min(bi.name) filter (where pr.match_kind = 'billing_code' and upper(bi.billing_code_type) <> 'RC'),
                   min(bi.description) filter (where pr.match_kind = 'billing_code' and upper(bi.billing_code_type) <> 'RC'),
                   count(distinct pg.tin)
            from price_record pr
            join billing_item bi on bi.id = pr.billing_item_id
            join provider_group pg on pg.source_file_id = pr.source_file_id and pg.ref_id = pr.provider_ref_id
            where pr.source_file_id = ?
            group by pr.source_file_id, pr.search_code
            """.trimIndent()

        private val UPDATE_SOURCE_FILE =
            """
            update source_file
            set reporting_entity_name = ?, reporting_entity_type = ?, schema_version = ?,
                last_updated_on = ?, stats = ?::jsonb, ingested_at = now()
            where id = ?
            """.trimIndent()
    }
}

private fun Connection.update(
    sql: String,
    vararg values: Any?,
) {
    prepareStatement(sql).use { statement ->
        values.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
        statement.executeUpdate()
    }
}

private fun Connection.maxId(table: String): Long =
    createStatement().use { statement ->
        statement.executeQuery("select coalesce(max(id), 0) from $table").use { rows ->
            rows.next()
            rows.getLong(1)
        }
    }

private val JACKSON_SOURCE = Regex("""\[Source: [^\]]*?; line: (\d+), column: (\d+)]""")
private val JACKSON_SETTING = Regex(""", from `[^`]*`""")

/**
 * Where and why parsing stopped, in the parser's words but without its internals: Jackson
 * describes positions as "[Source: REDACTED (...); line: 130, column: 13]" and names its
 * own settings, neither of which helps the person reading the page.
 */
internal fun parseMessage(e: JsonProcessingException): String {
    val what =
        e.originalMessage
            .replace(JACKSON_SOURCE) { "line ${it.groupValues[1]}, column ${it.groupValues[2]}" }
            .replace(JACKSON_SETTING, "")
    // Some failures (a limit exceeded, for one) are raised without a position.
    val where =
        e.location
            ?.takeIf { it.lineNr > 0 && it.byteOffset >= 0 }
            ?.let { " (line ${it.lineNr}, byte ${it.byteOffset})" }
            .orEmpty()
    return what + where
}
