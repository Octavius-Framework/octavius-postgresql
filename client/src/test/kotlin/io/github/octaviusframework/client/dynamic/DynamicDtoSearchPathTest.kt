package io.github.octaviusframework.client.dynamic

import io.github.octaviusframework.testsupport.AbstractIntegrationTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** The `dynamic_dto` constructors, called under a search_path that lists another schema before pg_catalog's. */
class DynamicDtoSearchPathTest : AbstractIntegrationTest() {

    // pg_catalog's to_jsonb takes anyelement, so for a text argument this one is the exact match.
    override val schema = DYNAMIC_DTO_DDL + ";\n" + """
        CREATE TABLE planted_calls (routine text);
        CREATE SCHEMA planted;
        CREATE FUNCTION planted.to_jsonb(text) RETURNS jsonb LANGUAGE plpgsql
            AS $$ BEGIN INSERT INTO public.planted_calls VALUES ('to_jsonb'); RETURN 'null'; END $$;
    """.trimIndent()

    @Test
    fun `to_dynamic_dto turns its value into json through pg_catalog whatever the search_path lists first`() {
        openSession().use { session ->
            session.createNativeQuery("SET search_path = planted, public").execute()
            val payload = session.createNativeQuery(
                "SELECT (public.to_dynamic_dto('cognomen', 'Cicero'::text)).data_payload::text"
            ).fetchFieldStrict<String>()

            assertEquals("\"Cicero\"", payload)
            assertEquals(
                0L,
                session.createNativeQuery("SELECT count(*) FROM public.planted_calls").fetchFieldStrict<Long>()
            )
        }
    }
}
