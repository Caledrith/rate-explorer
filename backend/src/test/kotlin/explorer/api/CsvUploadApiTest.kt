package explorer.api

import com.fasterxml.jackson.databind.JsonNode
import explorer.AppServices
import explorer.Fixtures
import explorer.TestDatabase
import explorer.db.Database
import explorer.ingest.IngestionService
import explorer.json.Json
import explorer.module
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** CSV rate files: previewed for a column mapping, loaded through it, and searched like any other file. */
class CsvUploadApiTest {
    private lateinit var database: Database

    private val csv =
        """
        Billing Code,Code Type,Provider Name,TIN,NPI,Our Price,Billing Class
        99213,CPT,Alpha Clinic,13-1624096,1881777464,80.00,professional
        99213,CPT,Alpha Clinic,13-1624096,1932103413,80.00,professional
        99213,CPT,Beta Health,98-7654321,1730155086,120.00,professional
        99214,CPT,Beta Health,98-7654321,1730155086,150.00,professional
        """.trimIndent().toByteArray()

    private val mapping =
        mapOf(
            "billing_code" to "Billing Code",
            "billing_code_type" to "Code Type",
            "business_name" to "Provider Name",
            "tin" to "TIN",
            "npi" to "NPI",
            "negotiated_rate" to "Our Price",
            "billing_class" to "Billing Class",
        )

    @BeforeTest
    fun setUp() {
        database = TestDatabase.fresh()
        database.jdbi.useHandle<Exception> { it.execute("truncate saved_column_mapping") }
    }

    @AfterTest
    fun tearDown() = database.close()

    private fun withApp(block: suspend ApplicationTestBuilder.() -> Unit) =
        testApplication {
            val config = TestDatabase.config(Fixtures.indexUrl)
            val services = AppServices(config, database, IngestionService(config, database))
            application { module(services) }
            block()
        }

    private suspend fun ApplicationTestBuilder.upload(
        bytes: ByteArray = csv,
        columns: Map<String, String>? = mapping,
    ): HttpResponse =
        client.post("/api/files") {
            parameter("name", "rates.csv")
            columns?.let { parameter("mapping", Json.api.writeValueAsString(it)) }
            setBody(bytes)
        }

    private suspend fun ApplicationTestBuilder.preview(): JsonNode = client.post("/api/files/preview") { setBody(csv) }.json()

    private suspend fun HttpResponse.json(): JsonNode = Json.api.readTree(bodyAsText())

    private fun JsonNode.suggestion(field: String): JsonNode = this["suggestions"].first { it["field"].asText() == field }

    @Test
    fun `the preview suggests a column for every field it can recognise`() =
        withApp {
            val preview = preview()

            assertEquals("Billing Code", preview["headers"][0].asText())
            assertEquals(4, preview["sampleRows"].size())
            assertEquals("exact", preview.suggestion("billing_code")["confidence"].asText())
            assertEquals("Provider Name", preview.suggestion("business_name")["column"].asText())
            assertEquals("guessed", preview.suggestion("business_name")["confidence"].asText())
            // Nothing about "Our Price" says it is the rate, so that one is left to the person.
            assertTrue(preview.suggestion("negotiated_rate")["column"].isNull)
            assertTrue(preview.suggestion("negotiated_rate")["required"].asBoolean())
        }

    @Test
    fun `a csv file loads through its mapping and is searched and traced like any other`() =
        withApp {
            val response = upload()
            val file = response.json()

            assertEquals(HttpStatusCode.Created, response.status)
            assertEquals("csv", file["format"].asText())
            assertEquals("Our Price", file["columnMapping"]["negotiated_rate"].asText())
            assertEquals(2, file["codeCount"].asInt())
            assertEquals(2, file["providerCount"].asInt())
            assertEquals(4, file["stats"]["csvRows"].asInt())
            // Two rows that differ only in NPI are one price.
            assertEquals(3, file["stats"]["prices"].asInt())

            val id = file["id"].asLong()
            val search = client.get("/api/search?code=99213&file=$id").json()
            assertEquals(2, search["summary"]["providers"].asInt())
            val alpha = search["providers"].first { it["name"].asText() == "Alpha Clinic" }
            assertEquals(2, alpha["npiCount"].asInt())

            val byNpi = client.get("/api/search?code=99213&npi=1932103413&file=$id").json()
            assertEquals(listOf("Alpha Clinic"), byNpi["providers"].map { it["name"].asText() })

            val detail = client.get("/api/rates/${alpha["rates"][0]["id"].asText()}?file=$id").json()
            assertEquals("rows 2 to 3", detail["location"]["path"].asText())
            assertEquals(2, detail["location"]["row"].asInt())
            assertEquals("csv", detail["source"]["format"].asText())
            assertEquals("Our Price", detail["source"]["columnMapping"]["negotiated_rate"].asText())
            assertTrue(detail["raw"].asText().contains("\"Our Price\" : \"80.00\""), detail["raw"].asText())
        }

    @Test
    fun `a confirmed mapping is offered as the default for the next file with the same headers`() =
        withApp {
            upload()

            val rate = preview().suggestion("negotiated_rate")
            assertEquals("Our Price", rate["column"].asText())
            assertEquals("remembered", rate["confidence"].asText())
        }

    @Test
    fun `the same csv is not read twice, unless its columns are mapped differently`() =
        withApp {
            val first = upload().json()

            val again = upload()
            assertEquals(HttpStatusCode.OK, again.status)
            assertEquals(first["id"].asLong(), again.json()["id"].asLong())

            val remapped = upload(columns = mapping - "npi")
            assertEquals(HttpStatusCode.Created, remapped.status)
            assertEquals(1, client.get("/api/files").json()["uploads"].size())
        }

    @Test
    fun `a mapping that does not fit the file is refused with the reason, and nothing is loaded`() =
        withApp {
            val missing = upload(columns = mapping - "tin")
            assertEquals(HttpStatusCode.UnprocessableEntity, missing.status)
            assertTrue(missing.json()["message"].asText().contains("Tax ID"))

            val unknown = upload(columns = mapping + ("npi" to "No Such Column"))
            assertEquals(HttpStatusCode.UnprocessableEntity, unknown.status)
            assertTrue(unknown.json()["message"].asText().contains("No Such Column"))

            assertEquals(HttpStatusCode.BadRequest, client.post("/api/files?name=x.csv&mapping=nope") { setBody(csv) }.status)
            assertEquals(0, client.get("/api/files").json()["uploads"].size())
        }

    @Test
    fun `bytes that are not csv cannot be previewed`() =
        withApp {
            assertEquals(HttpStatusCode.UnprocessableEntity, client.post("/api/files/preview") { setBody(ByteArray(0)) }.status)
        }
}
