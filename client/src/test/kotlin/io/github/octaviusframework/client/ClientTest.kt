package io.github.octaviusframework.client

import io.github.octaviusframework.client.transaction.TransactionPropagation
import io.github.octaviusframework.driver.exception.ConstraintViolationException
import io.github.octaviusframework.driver.exception.InvalidOperationException
import io.github.octaviusframework.driver.exception.InvalidOperationExceptionReason
import io.github.octaviusframework.driver.exception.RoutineAssertionException
import io.github.octaviusframework.driver.exception.RoutineAssertionExceptionReason
import io.github.octaviusframework.driver.exception.RoutineRaiseException
import io.github.octaviusframework.driver.exception.StatementException
import io.github.octaviusframework.driver.exception.StatementExceptionReason
import io.github.octaviusframework.driver.session.TransactionIsolationLevel
import io.github.octaviusframework.testsupport.TestDatabase
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertTimeoutPreemptively
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Covers the client over a real PostgreSQL: the session seam, the transaction contract, and the line
 * between a failure [dbResult] catches and one it lets through.
 */
class ClientTest : AbstractClientIntegrationTest() {

    data class Senator(val id: Int, val cognomen: String, val provinceId: Int)

    override val schema = """
        CREATE TABLE client_senators (
            id          SERIAL PRIMARY KEY,
            cognomen    TEXT NOT NULL UNIQUE,
            province_id INT  NOT NULL
        );
    """.trimIndent()

    @BeforeEach
    fun clearTable() {
        db.rawQuery("TRUNCATE client_senators RESTART IDENTITY").execute()
    }

    private fun countSenators(): Long =
        db.rawQuery("SELECT count(*) FROM client_senators").fetchFieldStrict<Long>()

    private fun cognomina(): List<String> =
        db.rawQuery("SELECT cognomen FROM client_senators ORDER BY cognomen").fetchFields<String>()

    /**
     * Stands in for a repository function: it says nothing about transactions and takes no session, which is
     * the shape the seam exists to make work.
     */
    private fun OctaviusClient.recordSenator(cognomen: String, province: Int): Long =
        rawQuery("INSERT INTO client_senators (cognomen, province_id) VALUES (@c, @p)")
            .executeUpdate("c" to cognomen, "p" to province)

    // --- The basics -------------------------------------------------------------------------------

    @Test
    fun `named parameters bind and rows map onto a data class`() {
        db.recordSenator("Cato", 7)
        db.recordSenator("Cicero", 7)
        db.recordSenator("Brutus", 9)

        val senators = db
            .rawQuery("SELECT id, cognomen, province_id FROM client_senators WHERE province_id = @p ORDER BY cognomen")
            .fetchObjects<Senator>("p" to 7)

        assertEquals(listOf("Cato", "Cicero"), senators.map { it.cognomen })
        assertTrue(senators.all { it.provinceId == 7 })
    }

    @Test
    fun `execute is still there for the work that is not a query`() {
        // The session-level path: several statements that have to share one session, and the driver's own API
        // reachable unchanged.
        val path = db.execute {
            createNativeQuery("SET LOCAL TIME ZONE 'UTC'").execute()
            searchPath
        }
        assertTrue(path.isNotEmpty())
    }

    // --- The seam ---------------------------------------------------------------------------------

    @Test
    fun `a query inside a transaction joins it rather than taking a second connection`() {
        // A pool of exactly one. `recordSenator` knows nothing about the transaction around it; if its
        // terminal borrowed a second connection there would be none to borrow, and this would wait forever.
        // Reading its uncommitted row back proves the same thing from the other side.
        TestDatabase.dataSource { maximumPoolSize = 1 }.use { singleConnectionPool ->
            val single = OctaviusClient.fromDataSource(singleConnectionPool)

            assertTimeoutPreemptively(Duration.ofSeconds(10)) {
                val seen = single.transaction {
                    recordSenator("Sulla", 1)
                    rawQuery("SELECT count(*) FROM client_senators").fetchFieldStrict<Long>()
                }
                assertEquals(1L, seen)
            }
            single.close()
        }
    }

    @Test
    fun `a repository call commits and rolls back with the transaction around it, and commits on its own without one`() {
        assertEquals(1L, db.transaction { recordSenator("Crassus", 2) })
        assertFailsWith<IllegalStateException> {
            db.transaction {
                recordSenator("Clodius", 2)
                error("a bug after the write")
            }
        }
        db.recordSenator("Pompey", 3)

        assertEquals(listOf("Crassus", "Pompey"), cognomina())
    }

    // --- The transaction contract -----------------------------------------------------------------

    @Test
    fun `REQUIRES_NEW commits on its own and survives the outer rollback`() {
        assertFailsWith<ConstraintViolationException> {
            db.transaction {
                recordSenator("Outer", 4)

                transaction(propagation = TransactionPropagation.REQUIRES_NEW) {
                    recordSenator("Audit", 4)
                }

                // Rolls the outer transaction back: the unique index refuses a second "Outer".
                recordSenator("Outer", 4)
            }
        }

        assertEquals(listOf("Audit"), cognomina(), "the inner transaction committed independently")
    }

    @Test
    fun `a transaction given a snapshot reads the database as the transaction that exported it saw it`() {
        val seen = db.transaction(isolation = TransactionIsolationLevel.REPEATABLE_READ, readOnly = true) {
            val snapshot = rawQuery("SELECT pg_export_snapshot()").fetchFieldStrict<String>()
            openSession().use {
                it.createNativeQuery("INSERT INTO client_senators (cognomen, province_id) VALUES ('Cicero', 1)").execute()
            }

            // A transaction of its own: one that joined this would read through this snapshot anyway.
            transaction(
                propagation = TransactionPropagation.REQUIRES_NEW,
                isolation = TransactionIsolationLevel.REPEATABLE_READ,
                readOnly = true,
                snapshot = snapshot
            ) { countSenators() }
        }

        assertEquals(0L, seen, "the senator recorded after the export is not in the snapshot")
        assertEquals(1L, countSenators())
    }

    // --- dbResult ---------------------------------------------------------------------------------

    @Test
    fun `dbResult turns a constraint violation and a routine's RAISE EXCEPTION into a value, as it does a success`() {
        assertEquals(DataResult.Success(1L), dbResult { db.recordSenator("Cato", 7) })

        val taken = dbResult { db.recordSenator("Cato", 8) }
        assertIs<ConstraintViolationException>(assertIs<DataResult.Failure>(taken).error)

        // The database declining on purpose is a business rule answering, so it comes back as a value.
        val forbidden = dbResult {
            db.rawQuery("DO $$ BEGIN RAISE EXCEPTION 'The augury forbids it'; END $$").execute()
        }
        assertIs<RoutineRaiseException>(assertIs<DataResult.Failure>(forbidden).error)
    }

    @Test
    fun `dbResult does not catch a statement, a routine or a strict fetch that is itself wrong`() {
        val unparsed = assertFailsWith<StatementException> {
            dbResult { db.rawQuery("SELECT FROM WHERE").fetchRows() }
        }
        assertEquals(StatementExceptionReason.SYNTAX_ERROR, unparsed.reason)

        // INTO STRICT is fetchRowStrict written in PL/pgSQL: both claimed exactly one row, and a falsified claim is a
        // defect rather than an outcome.
        val nobody = "SELECT id INTO STRICT found_id FROM client_senators WHERE cognomen = 'nobody at all'"
        val routine = assertFailsWith<RoutineAssertionException> {
            dbResult { db.rawQuery("DO $$ DECLARE found_id INT; BEGIN $nobody; END $$").execute() }
        }
        assertEquals(RoutineAssertionExceptionReason.INCORRECT_RESULT_SIZE, routine.reason)

        val strict = assertFailsWith<InvalidOperationException> {
            dbResult { db.rawQuery("SELECT id FROM client_senators WHERE cognomen = @c").fetchRowStrict("c" to "nobody at all") }
        }
        assertEquals(InvalidOperationExceptionReason.INCORRECT_RESULT_SIZE, strict.reason)
    }

    @Test
    fun `dbResult around a whole transaction reports the failure that rolled it back`() {
        db.recordSenator("Cato", 7)

        val result = dbResult {
            db.transaction {
                recordSenator("Cethegus", 2)
                recordSenator("Cato", 2) // refused by the unique index
            }
        }

        assertIs<DataResult.Failure>(result)
        assertIs<ConstraintViolationException>(result.error)
        assertEquals(listOf("Cato"), cognomina(), "the write before the failure was rolled back")
    }

    // --- Streaming --------------------------------------------------------------------------------

    @Test
    fun `forEachRow walks the result with the session held open`() {
        repeat(5) { db.recordSenator("Senator $it", it) }

        val seen = mutableListOf<String>()
        db.rawQuery("SELECT cognomen FROM client_senators ORDER BY cognomen")
            .forEachRow(fetchSize = 2) { seen += it.get<String>("cognomen") }

        assertEquals(5, seen.size)
    }

    // --- toSql ------------------------------------------------------------------------------------

    @Test
    fun `toSql composes into a larger statement, whose parameters whoever runs it binds`() {
        db.recordSenator("Cato", 7)
        db.recordSenator("Cicero", 7)
        db.recordSenator("Brutus", 9)

        val inProvince = db.rawQuery("SELECT cognomen FROM client_senators WHERE province_id = @p")
        val sorted = db.rawQuery("WITH in_province AS (${inProvince.toSql()}) SELECT cognomen FROM in_province ORDER BY cognomen")

        assertEquals(listOf("Cato", "Cicero"), sorted.fetchFields<String>("p" to 7))
        assertEquals(listOf("Brutus"), sorted.fetchFields<String>("p" to 9))
    }
}
