package io.github.octaviusframework.driver.query

import io.github.octaviusframework.driver.exception.InvalidOperationException
import io.github.octaviusframework.driver.exception.InvalidOperationExceptionReason
import io.github.octaviusframework.driver.exception.MappingException
import io.github.octaviusframework.driver.exception.MappingExceptionReason
import io.github.octaviusframework.testsupport.AbstractIntegrationTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pins down the two independent questions the field family answers: how many rows came back, which the
 * `Strict` suffix governs, and whether a value had to be there at all, which the nullability of `T` does.
 */
class FieldNullabilityTest : AbstractIntegrationTest() {

    private val noRows = "SELECT 'x'::text WHERE false"
    private val oneNullRow = "SELECT NULL::text"

    // ---------------------------------- T states whether a value is required ----------------------------------

    @Test
    fun `fetchField should take a missing row and a NULL alike, as null under a nullable type and an error under another`() {
        openSession().use { s ->
            for (absent in listOf(noRows, oneNullRow)) {
                val e = assertFailsWith<MappingException>(absent) { s.createNativeQuery(absent).fetchField<String>() }
                assertEquals(MappingExceptionReason.REQUIRED_ATTRIBUTE_MISSING, e.reason)
                assertNull(s.createNativeQuery(absent).fetchField<String?>())
            }
        }
    }

    @Test
    fun `a named query should follow the same rule given a map or pairs`() {
        openSession().use { s ->
            for (absent in listOf("SELECT 'x'::text WHERE NOT @flag", "SELECT NULL::text WHERE @flag")) {
                val query = s.createNamedQuery(absent)
                assertFailsWith<MappingException>(absent) { query.fetchField<String>(mapOf("flag" to true)) }
                assertFailsWith<MappingException>(absent) { query.fetchField<String>("flag" to true) }
                assertNull(query.fetchField<String?>(mapOf("flag" to true)))
                assertNull(query.fetchField<String?>("flag" to true))
            }

            val oneNull = s.createNamedQuery("SELECT NULL::text WHERE @flag")
            assertFailsWith<MappingException> { oneNull.fetchFields<String>(mapOf("flag" to true)) }
            assertFailsWith<MappingException> { oneNull.fetchFields<String>("flag" to true) }
            assertEquals(listOf(null), oneNull.fetchFields<String?>("flag" to true))
        }
    }

    // ---------------------------------- Strict counts rows, and only rows ----------------------------------

    @Test
    fun `a Strict fetch should refuse an empty result whatever the type, and either kind more than one row`() {
        val twoRows = "SELECT i::text FROM generate_series(1, 2) AS i"
        openSession().use { s ->
            val refused = listOf(
                { s.createNativeQuery(noRows).fetchFieldStrict<String?>() },
                { s.createNativeQuery(noRows).fetchRowStrict() },
                { s.createNativeQuery(twoRows).fetchField<String>() },
                { s.createNativeQuery(twoRows).fetchFieldStrict<String>() },
                { s.createNativeQuery(twoRows).fetchRow() }
            )
            for (fetch in refused) {
                val e = assertFailsWith<InvalidOperationException> { fetch() }
                assertEquals(InvalidOperationExceptionReason.INCORRECT_RESULT_SIZE, e.reason)
            }

            assertNull(s.createNativeQuery(oneNullRow).fetchFieldStrict<String?>())
        }
    }

    @Test
    fun `fetchFields should return an empty list, and fetchRow and fetchObject null, when no row matched`() {
        openSession().use { s ->
            assertTrue(s.createNativeQuery(noRows).fetchFields<String>().isEmpty())
            assertNull(s.createNativeQuery(noRows).fetchRow())
            assertNull(s.createNativeQuery(noRows).fetchObject<Map<String, Any?>>())
        }
    }
}
