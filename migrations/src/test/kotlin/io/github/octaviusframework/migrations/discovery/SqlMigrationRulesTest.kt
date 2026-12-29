package io.github.octaviusframework.migrations.discovery

import io.github.octaviusframework.migrations.MigrationException
import io.github.octaviusframework.migrations.MigrationExceptionReason
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class SqlMigrationRulesTest {

    private fun transactionality(content: String) = SqlMigrationRules.readTransactionality(content, "V1__x.sql")
    private fun control(content: String) = SqlMigrationRules.refuseTransactionControl(content, "V1__x.sql")

    // ------------------------------------------------------------- directives

    @Test
    fun `a script with no directive wants a transaction`() {
        assertTrue(transactionality("CREATE TABLE castra (id int);"))
        assertTrue(transactionality("-- just an ordinary comment\nCREATE TABLE castra (id int);"))
    }

    @Test
    fun `the no-transaction directive is read from the header, whatever its spacing and case`() {
        for (header in listOf(
            "-- octavius:no-transaction", "--octavius:no-transaction", "--   Octavius:  No-Transaction  ",
            "\n\n-- a note first\n-- octavius:no-transaction",
            "/* Property of the Senate\n * /* and the People */ of Rome */\n-- octavius:no-transaction"
        )) assertFalse(transactionality("$header\nCREATE INDEX CONCURRENTLY i ON t (c);"), header)
    }

    @Test
    fun `a directive nobody knows is refused rather than ignored`() {
        // The failure this exists for: 'no-transactions' passing silently, the migration running inside a
        // transaction after all, and CREATE INDEX CONCURRENTLY being refused by the server instead.
        val e = assertThrows<MigrationException> { transactionality("-- octavius:no-transactions\nSELECT 1;") }
        assertTrue(e.details!!.contains("no-transaction"), "the refusal should name the one that exists: ${e.details}")
    }

    @Test
    fun `a directive below the header, or inside something else, is refused`() {
        for (above in listOf(
            "CREATE TABLE castra (id int);", "/* the camps */ CREATE TABLE castra (id int);",
            "/* not yet:", "DO $$ BEGIN"
        )) {
            val e = assertThrows<MigrationException>(above) { transactionality("$above\n-- octavius:no-transaction\n") }
            assertTrue(e.details!!.contains("line 2 ") && "header" in e.details, "$above: ${e.details}")
        }
    }

    // ------------------------------------------------------- unclosed quotes

    @Test
    fun `a quote or a comment that never closes is refused with the file and the line it opens on`() {
        for (unclosed in listOf("SELECT 'x", "SELECT E'x\\'", "SELECT \"x", "DO $$ BEGIN", "/* why we do this")) {
            val e = assertThrows<MigrationException>(unclosed) { control("SELECT '🏛🏛';\n$unclosed;\nSELECT 2;") }
            assertEquals(MigrationExceptionReason.INVALID_MIGRATION, e.reason, unclosed)
            assertTrue(e.details!!.startsWith("V1__x.sql: ") && e.details.endsWith("on line 2."), e.details)
        }
    }

    // ------------------------------------------------------- transaction control

    @Test
    fun `an ordinary script passes, a longer word beginning with a control keyword in it or not`() {
        control("CREATE TABLE castra (id int);\nINSERT INTO castra VALUES (1);")
        control("ENDORSE the treaty; BEGINNING_OF_TIME(); SELECT commits FROM ledger;")
    }

    @Test
    fun `a script that opens or closes a transaction is refused, behind a comment too`() {
        for (statement in listOf(
            "BEGIN", "START TRANSACTION", "COMMIT", "END", "ROLLBACK", "ABORT",
            "-- why we do this\nCOMMIT", "/* outer /* inner */ still outer */ COMMIT"
        )) {
            assertThrows<MigrationException>("$statement should be refused") {
                control("CREATE TABLE castra (id int);\n$statement;\nSELECT 1;")
            }
        }
    }
}
