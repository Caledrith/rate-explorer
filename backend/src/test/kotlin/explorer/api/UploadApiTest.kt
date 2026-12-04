package explorer.api

import com.fasterxml.jackson.databind.JsonNode
import explorer.AppServices
import explorer.Fixtures
import explorer.TestDatabase
import explorer.config.AppConfig
import explorer.db.Database
import explorer.ingest.IngestionService
import explorer.ingest.UploadResult
import explorer.ingest.UploadService
import explorer.ingest.csv.SavedMappingRepository
import explorer.json.Json
import explorer.module
import explorer.source.SourceFileRepository
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.zip.GZIPOutputStream
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Rate files sent from the browser: loaded beside the configured file, searched by id, and refused cleanly. */
class UploadApiTest {
    private lateinit var database: Database
    private lateinit var config: AppConfig

    @BeforeTest
    fun setUp() {
        database = TestDatabase.fresh()
        config = TestDatabase.config(Fixtures.indexUrl)
    }

    @AfterTest
    fun tearDown() = database.close()

    private fun count(table: String): Int =
        database.jdbi.withHandle<Int, Exception> { it.createQuery("select count(*) from $table").mapTo(Int::class.java).one() }

    private fun leftInCache(config: AppConfig): List<String> =
        Files.list(config.cacheDir).use { files -> files.map { it.fileName.toString() }.filter { it.startsWith("upload-") }.toList() }

    /** [loadConfigured] loads the index's file first, as a running server would have. */
    private fun withApp(
        config: AppConfig = this.config,
        loadConfigured: Boolean = true,
        block: suspend ApplicationTestBuilder.() -> Unit,
    ) = testApplication {
        val ingestion = IngestionService(config, database)
        if (loadConfigured) ingestion.runNow()
        val services = AppServices(config, database, ingestion)
        application { module(services) }
        block()
    }

    private suspend fun ApplicationTestBuilder.upload(
        bytes: ByteArray,
        name: String = "mine.json",
    ): HttpResponse = client.post("/api/files?name=$name") { setBody(bytes) }

    private suspend fun HttpResponse.json(): JsonNode = Json.api.readTree(bodyAsText())

    /** The fixture with one name changed, so it is a different file with the same rates. */
    private fun otherPlanFile(): ByteArray = Fixtures.rateFileText().replace("Example Health Plan", "Second Health Plan").toByteArray()

    private fun gzip(bytes: ByteArray): ByteArray =
        ByteArrayOutputStream()
            .also { out ->
                GZIPOutputStream(out).use {
                    it.write(bytes)
                }
            }.toByteArray()

    @Test
    fun `an uploaded file is loaded beside the configured one and searched by its id`() =
        withApp {
            val response = upload(otherPlanFile())
            val file = response.json()

            assertEquals(HttpStatusCode.Created, response.status)
            assertEquals("upload", file["origin"].asText())
            assertEquals("mine.json", file["fileName"].asText())
            assertEquals("Second Health Plan", file["reportingEntityName"].asText())
            assertTrue(file["indexUrl"].isNull)
            assertEquals(4, file["codeCount"].asInt())
            assertEquals(2, count("source_file"))
            assertEquals(emptyList(), leftInCache(config))

            val id = file["id"].asLong()
            val listed = client.get("/api/files").json()
            assertEquals(listOf(id), listed["uploads"].map { it["id"].asLong() })
            assertTrue(listed["uploadsEnabled"].asBoolean())

            // The same search against each file: both answer, each from its own rows.
            val mine = client.get("/api/search?code=99213&file=$id").json()
            val configured = client.get("/api/search?code=99213").json()
            assertEquals(3, mine["summary"]["providers"].asInt())
            assertEquals(3, configured["summary"]["providers"].asInt())
            val mineRate = mine["providers"][0]["rates"][0]["id"].asText()
            assertNotEquals(configured["providers"][0]["rates"][0]["id"].asText(), mineRate)

            val detail = client.get("/api/rates/$mineRate?file=$id").json()
            assertEquals("upload", detail["source"]["origin"].asText())
            assertEquals("mine.json", detail["source"]["fileName"].asText())
            assertTrue(detail["source"]["indexUrl"].isNull)
            // A rate belongs to one file; asking the other file for it finds nothing.
            assertEquals(HttpStatusCode.NotFound, client.get("/api/rates/$mineRate").status)

            assertEquals(listOf("99213", "99214"), client.get("/api/codes?prefix=99&file=$id").json().map { it["code"].asText() })
            assertEquals("in-network.json", client.get("/api/status").json()["file"]["fileName"].asText())
        }

    @Test
    fun `sending the same bytes again returns the earlier load`() =
        withApp {
            val first = upload(otherPlanFile())
            val second = upload(otherPlanFile(), name = "renamed.json")

            assertEquals(HttpStatusCode.OK, second.status)
            assertEquals(first.json()["id"].asLong(), second.json()["id"].asLong())
            assertEquals(1, client.get("/api/files").json()["uploads"].size())
        }

    @Test
    fun `a gzipped file is recognized by its content, whatever it is called`() =
        withApp {
            val response = upload(gzip(otherPlanFile()), name = "rates.json")

            assertEquals(HttpStatusCode.Created, response.status)
            assertEquals(9, response.json()["stats"]["prices"].asInt())
        }

    @Test
    fun `an upload works when the configured file has not loaded`() =
        withApp(loadConfigured = false) {
            val id = upload(otherPlanFile()).json()["id"].asLong()

            assertEquals(HttpStatusCode.OK, client.get("/api/search?code=99213&file=$id").status)
            assertEquals(HttpStatusCode.ServiceUnavailable, client.get("/api/search?code=99213").status)
        }

    @Test
    fun `a file cut off part way is refused with the place it stopped, and nothing is kept`() =
        withApp {
            val text = Fixtures.rateFileText()
            val response = upload(text.take(text.length / 2).toByteArray())

            assertEquals(HttpStatusCode.UnprocessableEntity, response.status)
            assertTrue(response.json()["message"].asText().contains("line"), response.bodyAsText())
            assertEquals(1, count("source_file"))
            assertEquals(emptyList(), leftInCache(config))
            // The configured file is untouched by someone else's bad upload.
            assertEquals("ready", client.get("/api/status").json()["state"].asText())
            assertEquals(HttpStatusCode.OK, client.get("/api/search?code=99213").status)
        }

    @Test
    fun `JSON that is not a rate file, and an empty body, are refused`() =
        withApp {
            val other = upload("""{"reporting_structure": []}""".toByteArray())
            assertEquals(HttpStatusCode.UnprocessableEntity, other.status)
            assertTrue(other.json()["message"].asText().contains("in_network"))

            assertEquals(HttpStatusCode.BadRequest, upload(ByteArray(0)).status)
            assertEquals(0, client.get("/api/files").json()["uploads"].size())
        }

    @Test
    fun `a file over the size limit is refused`() {
        val small = config.copy(maxUploadBytes = 1_000)
        withApp(small) {
            val response = upload(otherPlanFile())

            assertEquals(HttpStatusCode.PayloadTooLarge, response.status)
            assertEquals(1_000, client.get("/api/files").json()["maxUploadBytes"].asLong())
        }
        // A sender that does not say how big the file is gets cut off at the limit instead.
        val uploads =
            UploadService(
                small,
                IngestionService(small, database),
                SourceFileRepository(database.jdbi),
                SavedMappingRepository(database.jdbi),
            )
        assertIs<UploadResult.TooLarge>(uploads.receive(otherPlanFile().inputStream(), "big.json"))
        assertEquals(emptyList(), leftInCache(small))
    }

    @Test
    fun `an upload can be removed, and the configured file cannot`() =
        withApp {
            val id = upload(otherPlanFile()).json()["id"].asLong()
            val configuredId = client.get("/api/status").json()["file"]["id"].asLong()

            assertEquals(HttpStatusCode.NotFound, client.delete("/api/files/$configuredId").status)
            assertEquals(HttpStatusCode.NoContent, client.delete("/api/files/$id").status)

            assertEquals(HttpStatusCode.NotFound, client.delete("/api/files/$id").status)
            assertEquals(HttpStatusCode.NotFound, client.get("/api/search?code=99213&file=$id").status)
            assertEquals(1, count("source_file"))
            assertEquals(9, count("price_record"))
        }

    @Test
    fun `a server with uploads turned off says so and accepts nothing`() =
        withApp(config.copy(uploadsEnabled = false)) {
            assertEquals(false, client.get("/api/files").json()["uploadsEnabled"].asBoolean())
            assertEquals(HttpStatusCode.Forbidden, upload(otherPlanFile()).status)
            assertEquals(HttpStatusCode.Forbidden, client.delete("/api/files/1").status)
            assertEquals(1, count("source_file"))
        }

    @Test
    fun `the name an upload is shown under is a label, never a path`() {
        assertEquals("rates.json", UploadService.displayName("../../etc/rates.json"))
        assertEquals("rates.json", UploadService.displayName("C:\\Users\\me\\rates.json"))
        assertEquals("uploaded file", UploadService.displayName("  "))
        assertEquals("uploaded file", UploadService.displayName(null))
        assertEquals(200, UploadService.displayName("a".repeat(500)).length)
    }
}
