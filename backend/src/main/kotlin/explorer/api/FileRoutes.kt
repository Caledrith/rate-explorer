package explorer.api

import explorer.ingest.UploadResult
import explorer.ingest.UploadService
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

private const val UPLOADS_OFF = "Uploading files is turned off on this server."

fun Route.fileRoutes(
    uploads: UploadService,
    sourceFiles: SourceFileRepository,
) {
    get("/api/files") {
        call.respond(FilesResponse(blocking { sourceFiles.uploads() }, uploads.enabled, uploads.maxBytes))
    }

    // The body is the file itself (JSON, optionally gzipped), not a form; "name" is what to call it.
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
        val body = call.receiveChannel()
        when (val result = blocking { body.toInputStream().use { uploads.receive(it, name) } }) {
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
