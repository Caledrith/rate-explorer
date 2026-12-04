package explorer.ingest

import explorer.config.AppConfig
import explorer.ingest.csv.ColumnGuesser
import explorer.ingest.csv.CsvFile
import explorer.ingest.csv.CsvFormatException
import explorer.ingest.csv.FieldSuggestion
import explorer.ingest.csv.SavedMappingRepository
import explorer.source.SourceFileInfo
import explorer.source.SourceFileRepository
import org.slf4j.LoggerFactory
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.GZIPInputStream

/** The start of a CSV file with a suggested column for every field. */
data class CsvPreviewResponse(
    val headers: List<String>,
    val sampleRows: List<List<String>>,
    val suggestions: List<FieldSuggestion>,
)

sealed interface UploadResult {
    /** [created] is false when these exact bytes were loaded before and the earlier load is returned. */
    data class Loaded(
        val file: SourceFileInfo,
        val created: Boolean,
    ) : UploadResult

    data object Empty : UploadResult

    data class TooLarge(
        val maxBytes: Long,
    ) : UploadResult

    data object Busy : UploadResult

    /** The bytes arrived but are not a usable in-network file. [message] says where reading stopped. */
    data class Rejected(
        val message: String,
    ) : UploadResult
}

/**
 * Takes a rate file sent from the browser and loads it beside the configured one.
 *
 * The body is streamed to disk and hashed on the way, so its size is bounded by
 * [AppConfig.maxUploadBytes] and not by memory. The saved copy only exists while the file is
 * being read into the database; afterwards the database is the copy.
 */
class UploadService(
    private val config: AppConfig,
    private val ingestion: IngestionService,
    private val sourceFiles: SourceFileRepository,
    private val savedMappings: SavedMappingRepository,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    val enabled: Boolean get() = config.uploadsEnabled
    val maxBytes: Long get() = config.maxUploadBytes

    init {
        // A copy left behind by a server that stopped mid-upload is of no use to anyone.
        runCatching {
            if (Files.isDirectory(config.cacheDir)) {
                Files.newDirectoryStream(config.cacheDir, "$TEMP_PREFIX*").use { leftovers -> leftovers.forEach(Files::deleteIfExists) }
            }
        }.onFailure { log.warn("Could not clear unfinished uploads from {}", config.cacheDir, it) }
    }

    /**
     * Reads the first bytes of a CSV file and proposes a column for each field: the mapping
     * confirmed earlier for the same headers if there is one, otherwise a guess from the
     * header names. Throws [CsvFormatException] when the bytes are not CSV with a header row.
     */
    fun previewCsv(
        firstBytes: ByteArray,
        truncated: Boolean,
    ): CsvPreviewResponse {
        val preview = CsvFile.preview(firstBytes, truncated)
        val remembered = savedMappings.find(preview.headers)
        return CsvPreviewResponse(
            headers = preview.headers,
            sampleRows = preview.sampleRows,
            suggestions = ColumnGuesser.suggest(preview.headers, preview.sampleRows, remembered),
        )
    }

    /**
     * Blocks until the file is loaded or refused. [input] is the request body. A CSV file
     * comes with its [columnMapping] (field key to column header); without one the body is
     * read as JSON.
     */
    fun receive(
        input: InputStream,
        declaredName: String?,
        columnMapping: Map<String, String>? = null,
    ): UploadResult {
        Files.createDirectories(config.cacheDir)
        val plain = config.cacheDir.resolve("$TEMP_PREFIX${UUID.randomUUID()}.json")
        var saved = plain
        try {
            val received = save(input, plain) ?: return UploadResult.TooLarge(maxBytes)
            if (received.bytes == 0L) return UploadResult.Empty
            if (received.gzip) {
                // The loader decides whether to unpack by the name, as it does for downloads.
                saved = Files.move(plain, plain.resolveSibling("${plain.fileName}.gz"))
            }
            return when (val outcome = ingestion.loadUpload(saved, displayName(declaredName), received.sha256, columnMapping)) {
                is UploadOutcome.Loaded -> {
                    if (columnMapping != null) remember(saved, received.gzip, columnMapping)
                    // Null only if someone removed the file in the instant after it loaded.
                    sourceFiles.find(outcome.sourceFileId)?.let { UploadResult.Loaded(it, outcome.created) }
                        ?: UploadResult.Rejected("The file was loaded and then removed.")
                }
                UploadOutcome.Busy -> UploadResult.Busy
                is UploadOutcome.Rejected -> UploadResult.Rejected(outcome.message)
            }
        } finally {
            Files.deleteIfExists(plain)
            Files.deleteIfExists(saved)
        }
    }

    /** Keeps the mapping that just worked as the default for the next file with these headers. */
    private fun remember(
        saved: Path,
        gzip: Boolean,
        columnMapping: Map<String, String>,
    ) {
        runCatching {
            val headers =
                Files.newInputStream(saved).use { file -> CsvFile.open(if (gzip) GZIPInputStream(file) else file).headers }
            savedMappings.save(headers, columnMapping)
        }.onFailure { log.warn("Could not remember the column mapping", it) }
    }

    private class Received(
        val bytes: Long,
        val sha256: String,
        val gzip: Boolean,
    )

    /** Writes the body to [target]. Returns null, having stopped reading, once it passes the size limit. */
    private fun save(
        input: InputStream,
        target: Path,
    ): Received? {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(1 shl 16)
        var total = 0L
        var firstBytes = 0
        Files.newOutputStream(target).use { output ->
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (total == 0L && read >= 2) firstBytes = ((buffer[0].toInt() and 0xff) shl 8) or (buffer[1].toInt() and 0xff)
                total += read
                if (total > maxBytes) return null
                digest.update(buffer, 0, read)
                output.write(buffer, 0, read)
            }
        }
        return Received(total, digest.digest().joinToString("") { "%02x".format(it) }, gzip = firstBytes == GZIP_MAGIC)
    }

    companion object {
        private const val TEMP_PREFIX = "upload-"
        private const val GZIP_MAGIC = 0x1f8b
        private const val NAME_LIMIT = 200

        /**
         * The name shown for an upload. It comes from the sender, so it is treated as a label
         * only: no directories, no control characters, a bounded length. It is never a path.
         */
        fun displayName(declared: String?): String =
            declared
                .orEmpty()
                .substringAfterLast('/')
                .substringAfterLast('\\')
                .filterNot(Char::isISOControl)
                .trim()
                .take(NAME_LIMIT)
                .ifEmpty { "uploaded file" }
    }
}
