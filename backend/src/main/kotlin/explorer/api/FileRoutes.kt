package explorer.api

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.core.type.TypeReference
import explorer.ingest.UploadResult
import explorer.ingest.UploadService
import explorer.ingest.csv.CsvFormatException
import explorer.json.Json
import explorer.source.SourceFileInfo
import explorer.source.SourceFileRepository
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.header
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.utils.io.jvm.javaio.toInputStream

/** The uploaded files, and what this server allows, so the page knows whether to offer an upload. */
data class FilesResponse(
    val uploads: List<SourceFileInfo>,
    val uploadsEnabled: Boolean,
    val maxUploadBytes: Long,
)

/** The preview reads a slice of the file; this is far more than the first few rows need. */
private const val PREVIEW_LIMIT = 256 * 1024

private const val UPLOADS_OFF = "Uploading files is turned off on this server."

fun Route.fileRoutes(
    uploads: UploadService,
    sourceFiles: SourceFileRepository,
) {
    get("/api/files") {
        call.respond(FilesResponse(blocking { sourceFiles.uploads() }, uploads.enabled, uploads.maxBytes))
    }

    // The body is the first bytes of a CSV file; "truncated=true" says the file goes on past them.
    // Answers with its headers, a few rows and a suggested column for each field.
    post("/api/files/preview") {
        if (!uploads.enabled) {
            call.respond(HttpStatusCode.Forbidden, ErrorResponse(UPLOADS_OFF))
            return@post
        }
        val bytes = call.receiveChannel().toInputStream().use { it.readNBytes(PREVIEW_LIMIT + 1) }
        if (bytes.size > PREVIEW_LIMIT) {
            call.respond(HttpStatusCode.PayloadTooLarge, ErrorResponse("Send only the start of the file to preview it."))
            return@post
        }
        val truncated = call.request.queryParameters["truncated"] == "true"
        try {
            call.respond(blocking { uploads.previewCsv(bytes, truncated) })
        } catch (e: CsvFormatException) {
            call.respond(HttpStatusCode.UnprocessableEntity, ErrorResponse(e.message ?: "The file could not be read as CSV."))
        }
    }

    // The body is the file itself, not a form; "name" is what to call it. JSON (optionally
    // gzipped) needs nothing else. A CSV file also sends "mapping": a JSON object of field to column.
    // Answers once the file is searchable, which for a large file takes as long as reading it does.
    post("/api/files") {
        if (!uploads.enabled) {
            call.respond(HttpStatusCode.Forbidden, ErrorResponse(UPLOADS_OFF))
            return@post
        }
        // Refuse an oversized file before reading any of it when the sender says how big it is.
        val declared = call.request.header(HttpHeaders.ContentLength)?.toLongOrNull()
        if (declared != null && declared > uploads.maxBytes) {
            call.respond(HttpStatusCode.PayloadTooLarge, ErrorResponse(tooLarge(uploads.maxBytes)))
            return@post
        }
        val name = call.request.queryParameters["name"]
        val mapping =
            try {
                call.request.queryParameters["mapping"]?.let { Json.api.readValue(it, object : TypeReference<Map<String, String>>() {}) }
            } catch (_: JsonProcessingException) {
                call.respond(HttpStatusCode.BadRequest, ErrorResponse("The column mapping is not readable."))
                return@post
            }
        val body = call.receiveChannel()
        when (val result = blocking { body.toInputStream().use { uploads.receive(it, name, mapping) } }) {
            is UploadResult.Loaded -> call.respond(if (result.created) HttpStatusCode.Created else HttpStatusCode.OK, result.file)
            UploadResult.Empty -> call.respond(HttpStatusCode.BadRequest, ErrorResponse("The file is empty."))
            is UploadResult.TooLarge -> call.respond(HttpStatusCode.PayloadTooLarge, ErrorResponse(tooLarge(result.maxBytes)))
            UploadResult.Busy ->
                call.respond(
                    HttpStatusCode.Conflict,
                    ErrorResponse("Another file is being loaded right now. Try again when it has finished."),
                )
            is UploadResult.Rejected -> call.respond(HttpStatusCode.UnprocessableEntity, ErrorResponse(result.message))
        }
    }

    delete("/api/files/{id}") {
        if (!uploads.enabled) {
            call.respond(HttpStatusCode.Forbidden, ErrorResponse(UPLOADS_OFF))
            return@delete
        }
        val id = call.parameters["id"]?.toLongOrNull()
        if (id == null || !blocking { sourceFiles.deleteUpload(id) }) throw NotFoundException("That uploaded file does not exist.")
        call.respond(HttpStatusCode.NoContent)
    }
}

private fun tooLarge(maxBytes: Long) = "The file is larger than this server accepts (${maxBytes / (1024 * 1024)} MB)."
