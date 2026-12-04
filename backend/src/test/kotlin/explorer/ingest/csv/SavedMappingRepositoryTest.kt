package explorer.ingest.csv

import explorer.TestDatabase
import kotlin.test.Test
import kotlin.test.assertEquals

class SavedMappingRepositoryTest {
    @Test
    fun `a confirmed mapping comes back for the same headers in any order, and the latest one wins`() {
        TestDatabase.fresh().use { database ->
            database.jdbi.useHandle<Exception> { it.execute("truncate saved_column_mapping") }
            val saved = SavedMappingRepository(database.jdbi)

            assertEquals(emptyMap(), saved.find(listOf("Code", "Our Price")))

            saved.save(listOf("Code", "Our Price"), mapOf("billing_code" to "Code"))
            saved.save(listOf("Code", "Our Price"), mapOf("billing_code" to "Code", "negotiated_rate" to "Our Price"))

            assertEquals(mapOf("billing_code" to "Code", "negotiated_rate" to "Our Price"), saved.find(listOf("our_price", "CODE")))
            assertEquals(emptyMap(), saved.find(listOf("Code")))
        }
    }
}
