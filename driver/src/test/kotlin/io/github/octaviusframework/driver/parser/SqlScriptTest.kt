package io.github.octaviusframework.driver.parser

import io.github.octaviusframework.driver.exception.StatementException
import io.github.octaviusframework.driver.exception.StatementExceptionReason
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class SqlScriptTest {

    /** Every statement has to be findable in the script at the offset it reports. */
    private fun assertOffsetsPointBack(script: String, statements: List<SqlStatement>) {
        for (statement in statements) {
            assertEquals(
                statement.sql,
                script.substring(statement.offset, statement.offset + statement.sql.length),
                "offset ${statement.offset} does not point at the statement it belongs to"
            )
        }
    }

    private fun sqlOf(script: String): List<String> = SqlScript.split(script).map { it.sql }

    // ------------------------------------------------------------------ basics

    @Test
    fun `splits on top-level semicolons`() {
        val script = "CREATE TABLE a (id int); CREATE TABLE b (id int)"
        assertEquals(listOf("CREATE TABLE a (id int)", "CREATE TABLE b (id int)"), sqlOf(script))
        assertOffsetsPointBack(script, SqlScript.split(script))
    }

    @Test
    fun `semicolons, blank lines and comments with no statement among them add none`() {
        assertEquals(listOf("SELECT 1", "SELECT 2"), sqlOf("SELECT 1;;\n\n  ;SELECT 2;;"))
        for (nothing in listOf("", "   \n\t ", "-- nothing here;\n/* nor here; */\n")) {
            assertEquals(emptyList<String>(), sqlOf(nothing))
        }
    }

    @Test
    fun `a leading comment stays with the statement it introduces`() {
        val statements = SqlScript.split("-- octavius no-transaction\nCREATE INDEX CONCURRENTLY i ON t (c)")
        assertEquals(1, statements.size)
        assertTrue(statements[0].sql.startsWith("-- octavius no-transaction"))
    }

    // ------------------------------------------------------ semicolons that are not separators

    @Test
    fun `a semicolon inside a literal, a quoted name, a comment, a dollar quote or parentheses is not a separator`() {
        val single = listOf(
            "INSERT INTO t VALUES ('a;b')",
            """SELECT E'a\';b'""",
            """SELECT "we;ird" FROM t""",
            "SELECT /* a; /* b; */ c; */ 1",
            $$$"""DO $body$ BEGIN PERFORM 1; PERFORM 2; END $body$""",
            $$$"""DO $€$ BEGIN PERFORM 1; PERFORM 2; END $€$""",
            "CREATE RULE r AS ON INSERT TO t DO INSTEAD (INSERT INTO a VALUES (1); INSERT INTO b VALUES (2))",
            // A line comment ends at a lone carriage return as well, or with the script
            "-- first; second\rSELECT 1",
        )
        for (statement in single) assertEquals(listOf(statement, "SELECT 2"), sqlOf("$statement; SELECT 2"))
        assertEquals(listOf("SELECT 1 -- and; not; these"), sqlOf("SELECT 1 -- and; not; these"))
    }

    @Test
    fun `semicolons inside a dollar-quoted body are not separators`() {
        val script = $$$"""
            CREATE FUNCTION f() RETURNS int AS $$
            DECLARE x int;
            BEGIN
                x := 1;
                RETURN x;
            END;
            $$ LANGUAGE plpgsql;
            SELECT f()
        """.trimIndent()

        val statements = SqlScript.split(script)
        assertEquals(2, statements.size)
        assertTrue(statements[0].sql.startsWith("CREATE FUNCTION"))
        assertTrue(statements[0].sql.endsWith("LANGUAGE plpgsql"))
        assertEquals("SELECT f()", statements[1].sql)
        assertOffsetsPointBack(script, statements)
    }

    @Test
    fun `a positional parameter and an unbalanced closing paren do not swallow the separators after them`() {
        assertEquals(listOf("SELECT $1", "SELECT $2"), sqlOf("SELECT $1; SELECT $2"))
        assertEquals(listOf("SELECT 1)", "SELECT 2"), sqlOf("SELECT 1); SELECT 2"))
    }

    // ------------------------------------------------------ standard-SQL function bodies

    @Test
    fun `semicolons inside a BEGIN ATOMIC body are not separators`() {
        val script = """
            CREATE FUNCTION enroll(recruit text) RETURNS void LANGUAGE sql
            BEGIN ATOMIC
                INSERT INTO legionnaires VALUES (recruit);
                DELETE FROM recruits WHERE name = recruit;
            END;
            SELECT 1
        """.trimIndent()

        val statements = SqlScript.split(script)
        assertEquals(2, statements.size)
        assertTrue(statements[0].sql.startsWith("CREATE FUNCTION"))
        assertTrue(statements[0].sql.endsWith("END"))
        assertEquals("SELECT 1", statements[1].sql)
        assertOffsetsPointBack(script, statements)
    }

    @Test
    fun `an END that closes a CASE, or is no keyword at all, does not close a BEGIN ATOMIC body`() {
        // In a literal, a comment, a quoted identifier, a longer word, after a dot and after AS, BEGIN and END are
        // names or text, and counting any one would close the body early or keep it open forever.
        val script = """
            CREATE FUNCTION calendar(years int) RETURNS text LANGUAGE sql
            BEGIN ATOMIC
                SELECT CASE WHEN years > 20 THEN 'veteranus' ELSE 'tiro' END;
                -- the END of nothing;
                SELECT 'END;' || "end" || legend || end_date::text || f.end || f.case AS end
                FROM fasti f /* END; */ WHERE f.begin IS NULL;
            END;
            SELECT 2
        """.trimIndent()
        val statements = sqlOf(script)
        assertEquals(2, statements.size)
        assertTrue(statements[0].endsWith("IS NULL;\nEND"))
        assertEquals("SELECT 2", statements[1])
    }

    @Test
    fun `a procedure under CREATE OR REPLACE takes a BEGIN ATOMIC body too`() {
        val script = """
            create or replace procedure muster() language sql
            begin atomic
                update legions set mustered = true;
                insert into musters default values;
            end;
            CALL muster()
        """.trimIndent()

        val statements = sqlOf(script)
        assertEquals(2, statements.size)
        assertTrue(statements[0].startsWith("create or replace procedure"))
        assertEquals("CALL muster()", statements[1])
    }

    @Test
    fun `a function returning a single expression, and BEGIN and END outside a routine, separate as anything does`() {
        // The other standard-SQL form, RETURN, has no block to hold the separator, not even with a CASE in it.
        val function = "CREATE FUNCTION f(a int) RETURNS int LANGUAGE sql RETURN CASE WHEN a > 0 THEN a ELSE 0 END"
        assertEquals(listOf(function, "SELECT f(1)"), sqlOf("$function; SELECT f(1)"))
        assertEquals(
            listOf("BEGIN", "SELECT CASE WHEN true THEN 1 END", "END"),
            sqlOf("BEGIN; SELECT CASE WHEN true THEN 1 END; END;")
        )
    }

    // ------------------------------------------------------------------ offsets

    @Test
    fun `offsets survive Windows line endings and skip the whitespace in front of a statement`() {
        val script = "CREATE TABLE a (id int);\r\n\r\n  CREATE TABLE b (id int);\r\n"
        val statements = SqlScript.split(script)
        assertEquals(listOf("CREATE TABLE a (id int)", "CREATE TABLE b (id int)"), statements.map { it.sql })
        assertOffsetsPointBack(script, statements)
    }

    // ------------------------------------------------------------------ the first word

    @Test
    fun `each statement carries its first word, upper-cased and whole, past the comments in front of it`() {
        val keywords = mapOf(
            "select 1; Create TABLE t (id int)" to listOf("SELECT", "CREATE"),
            "CREATE TABLE t (id int); -- and now\nINSERT INTO t VALUES (1)" to listOf("CREATE", "INSERT"),
            "-- why we do this\nCOMMIT" to listOf("COMMIT"),
            "/* outer /* inner */ still outer */ COMMIT" to listOf("COMMIT"),
            // ENDORSE is not END, nor BEGINNING_OF_TIME a BEGIN
            "ENDORSE the treaty; BEGINNING_OF_TIME()" to listOf("ENDORSE", "BEGINNING"),
            "'just a string'; (SELECT 1)" to listOf(null, null),
            $$$"""$body$ x $body$""" to listOf(null)
        )
        for ((script, expected) in keywords) assertEquals(expected, SqlScript.split(script).map { it.keyword }, script)
    }

    // ------------------------------------------------------------------ refusals

    @Test
    fun `a dollar quote, a literal or a block comment left open is refused`() {
        val unclosed = listOf(
            $$$"""SELECT $$ never closed; SELECT 1""", "SELECT 'never closed; SELECT 1", "SELECT 1 /* never closed; SELECT 2"
        )
        for (open in unclosed) {
            val e = assertThrows<StatementException>(open) { SqlScript.split(open) }
            assertEquals(StatementExceptionReason.UNCLOSED_TOKEN, e.reason)
        }
    }
}
