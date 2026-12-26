package io.github.octaviusframework.driver.query

import io.github.octaviusframework.driver.exception.MappingException
import io.github.octaviusframework.driver.exception.MappingExceptionReason
import io.github.octaviusframework.driver.session.OctaviusSession
import io.github.octaviusframework.testsupport.AbstractIntegrationTest
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class RoutineQueryTest : AbstractIntegrationTest() {

    private lateinit var session: OctaviusSession

    override val schema = """
        -- A function: the men a legion musters
        CREATE FUNCTION muster(cohorts INT, auxilia INT) RETURNS INT AS $$
        BEGIN
            RETURN cohorts + auxilia;
        END;
        $$ LANGUAGE plpgsql;

        -- A procedure with an INOUT parameter: the treasury after a levy
        CREATE PROCEDURE levy(INOUT treasury INT, amount INT) AS $$
        BEGIN
            treasury := treasury + amount;
        END;
        $$ LANGUAGE plpgsql;

        -- A table-returning function: a legion's cohorts, numbered
        CREATE FUNCTION number_cohorts(n INT) RETURNS TABLE(cohort INT) AS $$
        BEGIN
            RETURN QUERY SELECT generate_series(1, n);
        END;
        $$ LANGUAGE plpgsql;

        -- A void-returning function
        CREATE FUNCTION sacrifice() RETURNS VOID AS $$
        BEGIN
        END;
        $$ LANGUAGE plpgsql;

        -- A void-returning function in SQL, which hands back NULL where PL/pgSQL hands back a value
        CREATE FUNCTION pour_libation() RETURNS VOID AS $$
            SELECT 1;
        $$ LANGUAGE sql;

        -- A procedure without OUT parameters
        CREATE PROCEDURE adjourn_senate() AS $$
        BEGIN
        END;
        $$ LANGUAGE plpgsql;
    """.trimIndent()

    @BeforeAll
    fun setup() {
        session = openSession()
    }

    @AfterAll
    fun teardown() {
        session.close()
    }

    @Test
    fun `a function is called with positional and with named parameters, a set-returning one reading as a list`() {
        assertEquals(30, session.createNativeQuery("SELECT muster($1, $2)").fetchFieldStrict<Int>(10, 20))
        assertEquals(
            20,
            session.createNamedQuery("SELECT muster(@cohorts, @auxilia)").fetchFieldStrict<Int>("cohorts" to 5, "auxilia" to 15)
        )
        assertEquals(listOf(1, 2, 3), session.createNativeQuery("SELECT * FROM number_cohorts($1)").fetchFields<Int>(3))
    }

    @Test
    fun `CALL on a procedure with INOUT parameters returns its row`() {
        // Procedure with INOUT requires CALL and returns a row in PostgreSQL
        val resultRow = session.createNativeQuery("CALL levy($1, $2)").fetchRowStrict(100, 50)
        assertEquals(150, resultRow.get<Int>(0))
    }

    @Test
    fun `a void function reads as Unit, and one in SQL returns NULL, which takes a nullable one`() {
        for (function in listOf("sacrifice()", "pg_sleep(0)")) {
            assertEquals(Unit, session.createNativeQuery("SELECT $function").fetchField<Unit>())
            assertEquals(Unit, session.createNativeQuery("SELECT $function").fetchField<Unit?>())
        }

        assertNull(session.createNativeQuery("SELECT pour_libation()").fetchField<Unit?>())
        val e = assertFailsWith<MappingException> {
            session.createNativeQuery("SELECT pour_libation()").fetchField<Unit>()
        }
        assertEquals(MappingExceptionReason.REQUIRED_ATTRIBUTE_MISSING, e.reason)
    }

    @Test
    fun `CALL on a procedure without OUT parameters counts no rows`() {
        session.createNativeQuery("CALL adjourn_senate()").execute()
        val updateCount = session.createNativeQuery("CALL adjourn_senate()").executeUpdate()
        assertEquals(0L, updateCount)
    }
}
