package io.github.octaviusframework.driver.query

import io.github.octaviusframework.driver.exception.MappingException
import io.github.octaviusframework.driver.exception.MappingExceptionReason
import io.github.octaviusframework.driver.exception.OctaviusException
import io.github.octaviusframework.driver.session.OctaviusSession
import io.github.octaviusframework.testsupport.AbstractIntegrationTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** What a failed query looks like in the log. */
class QueryContextRenderingTest : AbstractIntegrationTest() {

    private val rule = "-".repeat(80)

    private fun failureOf(block: (OctaviusSession) -> Unit): OctaviusException =
        openSession().use { session -> assertFailsWith<OctaviusException> { block(session) } }

    @Test
    fun `the whole block holds the statement once and no section for parameters it does not have`() {
        // The driver's own failure: a server's message would come in the language of its `lc_messages`.
        val failure = failureOf { it.createNativeQuery("SELECT NULL::int AS tribute").fetchFieldStrict<Int>() }

        assertEquals(
            """

            $rule
            MESSAGE: MAPPING_EXCEPTION:REQUIRED_ATTRIBUTE_MISSING
            EXCEPTION DETAILS:
            Reason: A required non-nullable attribute is missing or null.
            Details: Cannot deserialize null to non-nullable type kotlin.Int
            PATH: tribute
            $rule
            SQL:
            SELECT NULL::int AS tribute
            $rule
            """.trimIndent(),
            failure.toString()
        )
    }

    @Test
    fun `a named value is listed under the position it was bound at, and one the statement does not use after them`() {
        val failure = failureOf {
            it.createNamedQuery("SELECT nullif(@province::text, @excluded::text) || @province::text")
                .fetchFieldStrict<String>("unused" to 5, "excluded" to "Gallia", "province" to "Gallia")
        }

        assertEquals(
            """
            SQL:
            SELECT nullif(@province::text, @excluded::text) || @province::text
            $rule
            PARAMETERS:
            $1 @province = Gallia
            $2 @excluded = Gallia
            not bound: @unused = 5
            """.trimIndent(),
            failure.queryContext.toString()
        )
    }

    @Test
    fun `a positional value is listed under its position alone`() {
        val failure = failureOf {
            it.createNativeQuery("SELECT nullif($1::text, $2::text)").fetchFieldStrict<String>("Gallia", "Gallia")
        }

        assertEquals(
            """
            SQL:
            SELECT nullif($1::text, $2::text)
            $rule
            PARAMETERS:
            $1 = Gallia
            $2 = Gallia
            """.trimIndent(),
            failure.queryContext.toString()
        )
    }

    @Test
    fun `values given to a statement that was never bound are listed by name alone`() {
        val failure = failureOf {
            it.createNamedQuery("SELECT @province::text").fetchFieldStrict<String>("provincia" to "Gallia")
        }

        assertEquals(
            """
            SQL:
            SELECT @province::text
            $rule
            PARAMETERS:
            @provincia = Gallia
            """.trimIndent(),
            failure.queryContext.toString()
        )
    }

    @Test
    fun `the values left after one is taken out keep their positions, and an unused one stays not bound`() {
        val failure = failureOf {
            it.createNamedQuery("SELECT nullif(@province::text, @excluded::text) || @province::text")
                .fetchFieldStrict<String>("unused" to 5, "excluded" to "Gallia", "province" to "Gallia")
        }
        val context = failure.queryContext!!

        assertEquals(
            """
            SQL:
            SELECT nullif(@province::text, @excluded::text) || @province::text
            $rule
            PARAMETERS:
            $2 @excluded = Gallia
            not bound: @unused = 5
            """.trimIndent(),
            context.copy(parameters = context.parameters.filter { it.name != "province" }).toString()
        )
    }

    @Test
    fun `a script the server refuses leaves the statement it was sent`() {
        val failure = failureOf { it.createNativeQuery("SELEC 1").execute() }

        assertEquals("SELEC 1", failure.queryContext?.dbSql)
    }

    @Test
    fun `a stack trace holds the statement of a cause once`() {
        val cause = failureOf { it.createNativeQuery("SELECT NULL::int AS tribute").fetchFieldStrict<Int>() }
        val outer = MappingException(MappingExceptionReason.CONVERSION_ERROR, "the census is closed", cause)

        val statements = outer.stackTraceToString().lines().count { it == "SELECT NULL::int AS tribute" }

        assertEquals(1, statements)
    }
}
