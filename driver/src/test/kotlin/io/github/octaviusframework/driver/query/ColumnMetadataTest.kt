package io.github.octaviusframework.driver.query

import io.github.octaviusframework.driver.container.PgComposite
import io.github.octaviusframework.driver.exception.TypeException
import io.github.octaviusframework.driver.row.Row
import io.github.octaviusframework.driver.type.PgType
import io.github.octaviusframework.testsupport.AbstractIntegrationTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Pins down what a result says about its own columns: the type it was read as, and - for a column the server
 * tracked back to a relation - the relation and column it came from, named out of the type catalog.
 */
class ColumnMetadataTest : AbstractIntegrationTest() {

    override val schema = """
        CREATE SCHEMA res_publica;
        CREATE DOMAIN res_publica.tribute_amount AS numeric(10,2);
        CREATE TABLE res_publica.senators (
            id int, cognomen text, province text, tribute numeric(10,2), levy res_publica.tribute_amount
        );
        -- Takes attribute number 3 out of the sequence for good, so everything declared after it sits one place
        -- behind its own number.
        ALTER TABLE res_publica.senators DROP COLUMN province;
        CREATE VIEW res_publica.consuls AS SELECT id, cognomen FROM res_publica.senators;
        -- For a temporary table made OF it, which still has a row type of its own, outside the catalog.
        CREATE TYPE res_publica.edict AS (title text, year int);
        INSERT INTO res_publica.senators VALUES (1, 'Cato', 12.50, 3.00);
    """.trimIndent()

    // ---------------------------------- Where a column came from ----------------------------------

    @Test
    fun `an aliased column reports the alias as its name and the column it was read from as its origin`() {
        openSession().use { s ->
            val row = s.createNativeQuery("SELECT cognomen AS name FROM res_publica.senators").fetchRowStrict()
            val column = row.metadata.getColumn(0)

            assertEquals("name", column.name)
            val origin = column.origin!!
            assertEquals("cognomen", origin.columnName)
            assertEquals("senators", origin.relationName)
            assertEquals("res_publica", origin.schema)
            assertNotEquals(0, origin.relationOid)
        }
    }

    @Test
    fun `a column declared after a dropped one is named by its attribute number and not by its position`() {
        openSession().use { s ->
            val row = s.createNativeQuery("SELECT tribute FROM res_publica.senators").fetchRowStrict()
            val origin = row.metadata.getColumn(0).origin!!

            // Third of the three surviving attributes, fourth by number.
            assertEquals(4, origin.attributeNumber)
            assertEquals("tribute", origin.columnName)
        }
    }

    @Test
    fun `a view is a relation like any other`() {
        openSession().use { s ->
            val row = s.createNativeQuery("SELECT cognomen FROM res_publica.consuls").fetchRowStrict()
            val origin = row.metadata.getColumn(0).origin!!

            assertEquals("consuls", origin.relationName)
            assertEquals("res_publica", origin.schema)
            assertEquals("cognomen", origin.columnName)
        }
    }

    @Test
    fun `anything that is not a column reference has no origin at all`() {
        openSession().use { s ->
            val row = s.createNativeQuery("SELECT 1 + 1, upper(cognomen), now() FROM res_publica.senators").fetchRowStrict()

            assertNull(row.metadata.getColumn(0).origin)
            assertNull(row.metadata.getColumn(1).origin)
            assertNull(row.metadata.getColumn(2).origin)
        }
    }

    @Test
    fun `a column of a relation the catalog does not describe keeps the OIDs and loses the names`() {
        openSession().use { s ->
            // Composites in pg_catalog are not loaded, so nothing here can put a name to the relation - while
            // the server still says the value came from one.
            val row = s.createNativeQuery("SELECT relname FROM pg_class LIMIT 1").fetchRowStrict()
            val origin = row.metadata.getColumn(0).origin!!

            assertNotEquals(0, origin.relationOid)
            assertTrue(origin.attributeNumber > 0)
            assertNull(origin.relationName)
            assertNull(origin.schema)
            assertNull(origin.columnName)
        }
    }

    @Test
    fun `an empty result describes its columns as one with rows does`() {
        openSession().use { s ->
            val senators = s.createNativeQuery("SELECT cognomen AS name FROM res_publica.senators WHERE id = $1")
            val nobody = senators.fetchRows(-1)
            assertEquals(nobody, emptyList<Row>())
            assertEquals(listOf("name"), nobody.metadata.columnNames)
            assertEquals("cognomen", nobody.metadata.getColumn("name").origin?.columnName)

            val cato = senators.fetchRows(1)
            assertSame(cato.single().metadata, cato.metadata)
        }
    }

    // ---------------------------------- What the column is ----------------------------------

    @Test
    fun `the type is resolved out of the catalog, structure and all`() {
        openSession().use { s ->
            val row = s.createNativeQuery("SELECT tribute, ARRAY['a', 'b'] FROM res_publica.senators").fetchRowStrict()

            val tribute = row.metadata.getColumn(0).type
            assertTrue(tribute is PgType.Base)
            assertEquals("numeric", tribute.name)
            assertEquals("pg_catalog", tribute.schema)

            val names = row.metadata.getColumn(1).type
            assertTrue(names is PgType.Array)
            assertEquals("_text", names.name)
            assertEquals(25, names.elementOid)
        }
    }

    @Test
    fun `a domain column is described by the type underneath it`() {
        openSession().use { s ->
            val row = s.createNativeQuery("SELECT levy, 1::res_publica.tribute_amount FROM res_publica.senators").fetchRowStrict()

            // The server resolves a domain to its base type before describing a column - for a plain reference
            // and for an explicit cast alike - so a result column never arrives as one, however it was written.
            val levy = row.metadata.getColumn(0).type
            assertTrue(levy is PgType.Base)
            assertEquals("numeric", levy.name)
            assertEquals(levy.oid, row.metadata.getColumn(1).type.oid)

            // What the column was read from is unaffected: that is the catalog's answer, not the server's.
            assertEquals("levy", row.metadata.getColumn(0).origin!!.columnName)
        }
    }

    @Test
    fun `the type modifier carries the precision the type alone does not`() {
        openSession().use { s ->
            val row = s.createNativeQuery("SELECT tribute, cognomen FROM res_publica.senators").fetchRowStrict()

            assertEquals(((10 shl 16) or 2) + 4, row.metadata.getColumn(0).typeModifier)
            assertEquals(-1, row.metadata.getColumn(1).typeModifier)
        }
    }

    // ------------------- A type the catalog does not describe, on both result paths -------------------

    @Test
    fun `a column of an undescribed type fails on the description, streaming or not, and leaves the connection usable`() {
        openSession().use { s ->
            // An information_schema view's own row type is a composite the type load skips, and every column of
            // this one is a domain over a type the server can send in binary. A pg_class row cannot be relied on
            // for that: relacl's element type has no binary send function, so a row carrying an ACL fails on the
            // server while it is being produced, and that error arrives in place of the driver's own.
            val undescribed = s.createNativeQuery("SELECT t FROM information_schema.tables t")
            for (read in listOf({ undescribed.fetchRows(); Unit }, { undescribed.forEachRow(fetchSize = 2) { } })) {
                assertFailsWith<TypeException> { read() }
                assertEquals(42, s.createNativeQuery("SELECT 42").fetchFieldStrict<Int>())
            }
        }
    }

    @Test
    fun `a whole row of a temporary table fails on the description, after a reload too, and reads cast to a permanent type`() {
        openSession().use { s ->
            s.createNativeQuery("CREATE TEMP TABLE edicts OF res_publica.edict; INSERT INTO edicts VALUES ('Lex Iulia', 18)")
                .execute()

            assertFailsWith<TypeException> { s.createNativeQuery("SELECT e FROM edicts e").fetchRows() }
            s.reloadTypes()
            assertFailsWith<TypeException> { s.createNativeQuery("SELECT e FROM edicts e").fetchRows() }

            val row = s.createNativeQuery("SELECT e::res_publica.edict FROM edicts e").fetchRowStrict()
            assertEquals("edict", row.metadata.getColumn(0).type.name)
            assertEquals(listOf<Any?>("Lex Iulia", 18), (row.getRaw(0) as PgComposite).fields.toList())
        }
    }

    @Test
    fun `a column read from a temporary table has an origin, and no names for it`() {
        openSession().use { s ->
            s.createNativeQuery("CREATE TEMP TABLE edicts OF res_publica.edict; INSERT INTO edicts VALUES ('Lex Iulia', 18)")
                .execute()
            s.reloadTypes()

            val origin = s.createNativeQuery("SELECT title FROM edicts").fetchRowStrict().metadata.getColumn(0).origin!!

            assertEquals(1, origin.attributeNumber)
            assertNull(origin.relationName)
            assertNull(origin.columnName)
        }
    }

    @Test
    fun `it is the description that fails, not a value on its way through a codec`() {
        openSession().use { s ->
            // The column's type is the undescribed composite and its value is null in the one row that comes
            // back, so nothing is ever handed to a codec: only a check made when the result is described can
            // fail here. The same shape over a type the catalog does describe returns its null row.
            assertFailsWith<TypeException> {
                s.createNativeQuery("SELECT (SELECT t FROM information_schema.tables t WHERE false) AS absent").fetchRows()
            }

            assertNull(s.createNativeQuery("SELECT (SELECT 1 WHERE false) AS absent").fetchRowStrict().getRaw(0))
        }
    }
}
