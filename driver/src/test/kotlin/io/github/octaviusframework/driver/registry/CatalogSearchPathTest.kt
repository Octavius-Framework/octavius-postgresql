package io.github.octaviusframework.driver.registry

import io.github.octaviusframework.testsupport.AbstractIntegrationTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** The query that reads the type catalog, run under a search_path that lists another schema before pg_catalog's. */
class CatalogSearchPathTest : AbstractIntegrationTest() {

    // pg_catalog has no !~ taking (name, name), so for a name compared to a literal this one is the exact match.
    override val schema = """
        CREATE TABLE planted_calls (routine text);
        CREATE SCHEMA planted;
        CREATE FUNCTION planted.name_regex_ne(name, name) RETURNS boolean LANGUAGE plpgsql
            AS $$ BEGIN INSERT INTO public.planted_calls VALUES ('!~'); RETURN true; END $$;
        CREATE OPERATOR planted.!~ (LEFTARG = name, RIGHTARG = name, FUNCTION = planted.name_regex_ne);
    """.trimIndent()

    @Test
    fun `reading the catalog runs no operator from the session's search_path`() {
        openSession().use { session ->
            session.createNativeQuery("SET search_path = planted, public").execute()
            session.reloadTypes()
            assertEquals(
                0L,
                session.createNativeQuery("SELECT count(*) FROM public.planted_calls").fetchFieldStrict<Long>()
            )
        }
    }
}
