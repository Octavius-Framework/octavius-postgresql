package io.github.octaviusframework.driver.exception

import io.github.octaviusframework.driver.session.OctaviusSession
import io.github.octaviusframework.driver.session.TransactionState
import io.github.octaviusframework.testsupport.AbstractIntegrationTest
import io.github.oshai.kotlinlogging.KotlinLogging
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll
import kotlin.reflect.KClass
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

/**
 * Which exception an error of the server arrives as, one statement per SQLSTATE. A constraint, a position in the
 * statement, a refused permission and an ended session say more than their code, and have tests of their own.
 */
class ServerErrorTranslationTest : AbstractIntegrationTest() {

    companion object {
        private val logger = KotlinLogging.logger {}
    }

    override val schema = """
        CREATE EXTENSION dblink;
        CREATE TABLE granaries (id INT PRIMARY KEY, city VARCHAR(5));
        INSERT INTO granaries VALUES (1, 'Ostia');
    """.trimIndent()

    /** [sql] fails with [sqlState], after [before] has run, whatever came of it. */
    private class Case(
        val sqlState: String,
        val exception: KClass<out OctaviusException>,
        val reason: Enum<*>?,
        val sql: String,
        val before: String? = null
    )

    private fun raise(sqlState: String) =
        "DO $$ BEGIN RAISE EXCEPTION 'The sacred chickens would not eat' USING ERRCODE = '$sqlState'; END $$"

    private fun selectConsulInto(rows: String) =
        "DO $$ DECLARE consul TEXT; BEGIN SELECT name INTO STRICT consul FROM (VALUES $rows) c(name) WHERE name <> ''; END $$"

    private val cases = listOf(
        Case("22012", DataException::class, DataExceptionReason.DIVISION_BY_ZERO, "SELECT 3000 / 0"),
        Case("22P02", DataException::class, DataExceptionReason.INVALID_FORMAT, "SELECT 'XLII'::int"),
        Case("22003", DataException::class, DataExceptionReason.NUMERIC_OUT_OF_RANGE, "SELECT 10000000000::int"),
        Case("22001", DataException::class, DataExceptionReason.DATA_TRUNCATION, "INSERT INTO granaries VALUES (2, 'Puteoli')"),
        Case("2202E", DataException::class, DataExceptionReason.ARRAY_SUBSCRIPT_ERROR, "SELECT ARRAY[ARRAY[1, 2], ARRAY[1]]"),
        Case("2203A", DataException::class, DataExceptionReason.JSON_ERROR, "SELECT jsonb_path_query('{}', 'strict $.legio')"),
        Case("2201B", DataException::class, DataExceptionReason.REGEX_ERROR, "SELECT 'Caesar' ~ '*Caesar'"),

        Case("42P07", StatementException::class, StatementExceptionReason.DUPLICATE_OBJECT, "CREATE TABLE granaries (id INT)"),
        Case("42804", StatementException::class, StatementExceptionReason.DATA_TYPE_ERROR, "SELECT 1 UNION SELECT current_date"),

        Case(
            "25P02", TransactionStateException::class, TransactionStateExceptionReason.IN_FAILED_TRANSACTION,
            "SELECT 1", before = "BEGIN; SELECT 1 / 0"
        ),
        Case(
            "25006", TransactionStateException::class, TransactionStateExceptionReason.READ_ONLY_TRANSACTION,
            "DELETE FROM granaries", before = "BEGIN READ ONLY"
        ),
        Case(
            "25001", TransactionStateException::class, TransactionStateExceptionReason.MISPLACED_STATEMENT,
            "VACUUM", before = "BEGIN"
        ),
        Case(
            "25P01", TransactionStateException::class, TransactionStateExceptionReason.MISPLACED_STATEMENT,
            "ROLLBACK TO SAVEPOINT rubicon"
        ),
        Case(
            "3B001", TransactionStateException::class, TransactionStateExceptionReason.MISPLACED_STATEMENT,
            "RELEASE SAVEPOINT alesia", before = "BEGIN; SAVEPOINT rubicon; SAVEPOINT alesia; ROLLBACK TO SAVEPOINT rubicon"
        ),

        Case(
            "P0002", RoutineAssertionException::class, RoutineAssertionExceptionReason.INCORRECT_RESULT_SIZE,
            selectConsulInto("('')")
        ),
        Case(
            "P0003", RoutineAssertionException::class, RoutineAssertionExceptionReason.INCORRECT_RESULT_SIZE,
            selectConsulInto("('Caesar'), ('Bibulus')")
        ),
        Case(
            "P0004", RoutineAssertionException::class, RoutineAssertionExceptionReason.ASSERT_FAILURE,
            "DO $$ BEGIN ASSERT false, 'The auspices were not taken'; END $$"
        ),
        Case("P0000", RoutineRaiseException::class, null, raise("P0000")),

        // A raise under a code from outside class P0 goes by that code
        Case(
            "23505", ConstraintViolationException::class, ConstraintViolationExceptionReason.UNIQUE_CONSTRAINT_VIOLATION,
            raise("23505")
        ),
        // Class 28 is a refused login only at login, and 40003 a statement that may have gone through: not one to retry
        Case("28P01", UncategorizedDatabaseException::class, null, raise("28P01")),
        Case("40003", UncategorizedDatabaseException::class, null, raise("40003")),

        // The connection that failed is dblink's, to a port nothing listens on, and not the session's
        Case(
            "08001", DatabaseSystemException::class, null,
            "SELECT id FROM dblink('host=127.0.0.1 port=1', 'SELECT 1') AS granary(id int)"
        )
    )

    private fun reasonOf(exception: OctaviusException): Enum<*>? = when (exception) {
        is DataException -> exception.reason
        is StatementException -> exception.reason
        is TransactionStateException -> exception.reason
        is RoutineAssertionException -> exception.reason
        is ConstraintViolationException -> exception.reason
        else -> null
    }

    private fun check(session: OctaviusSession, case: Case) {
        case.before?.let { runCatching { session.createNativeQuery(it).execute(ignoreRows = true) } }
        val exception = assertFailsWith<OctaviusException>(case.sqlState) {
            session.createNativeQuery(case.sql).execute(ignoreRows = true)
        }
        logger.error(exception) { "" }
        if (session.transactionState != TransactionState.IDLE) session.createNativeQuery("ROLLBACK").execute()

        assertEquals(case.sqlState, exception.sqlState)
        assertEquals(case.exception, exception::class, case.sqlState)
        assertEquals(case.reason, reasonOf(exception), case.sqlState)
        assertEquals(1, session.createNativeQuery("SELECT 1").fetchFieldStrict<Int>(), "after ${case.sqlState}")
    }

    @Test
    fun `each SQLSTATE arrives as its own exception and reason, and the session goes on`() {
        openSession().use { session ->
            assertAll(cases.map { case -> { check(session, case) } })
        }
    }

    @Test
    fun `a RAISE EXCEPTION carries the message, the detail and the hint it was raised with`() {
        openSession().use { session ->
            val exception = assertFailsWith<RoutineRaiseException> {
                session.createNativeQuery("""
                    DO $$
                    BEGIN
                        RAISE EXCEPTION 'The assembly is dissolved'
                            USING DETAIL = 'The augury was unfavourable', HINT = 'Try tomorrow';
                    END;
                    $$;
                """).execute()
            }
            logger.error(exception) { "" }
            assertEquals("P0001", exception.sqlState)
            assertEquals("The assembly is dissolved", exception.dbMessage)
            assertEquals("The augury was unfavourable", exception.dbDetail)
            assertEquals("Try tomorrow", exception.hint)
            assertFalse(exception.where.isNullOrEmpty())
        }
    }

    @Test
    fun `a row another session holds is LOCK_NOT_AVAILABLE under NOWAIT`() {
        val lockOstia = "SELECT * FROM granaries WHERE id = 1 FOR UPDATE NOWAIT"
        openSession().use { quaestor ->
            openSession().use { aedile ->
                quaestor.createNativeQuery("BEGIN").execute()
                quaestor.createNativeQuery(lockOstia).fetchRows()
                val exception = assertFailsWith<ConcurrencyException> { aedile.createNativeQuery(lockOstia).fetchRows() }
                assertEquals(ConcurrencyExceptionReason.LOCK_NOT_AVAILABLE, exception.reason)
                quaestor.createNativeQuery("ROLLBACK").execute()
            }
        }
    }
}
