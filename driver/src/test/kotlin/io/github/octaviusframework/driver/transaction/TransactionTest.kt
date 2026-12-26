package io.github.octaviusframework.driver.transaction

import io.github.octaviusframework.driver.exception.ConstraintViolationException
import io.github.octaviusframework.driver.exception.InvalidOperationException
import io.github.octaviusframework.driver.exception.InvalidOperationExceptionReason
import io.github.octaviusframework.driver.exception.OctaviusException
import io.github.octaviusframework.driver.exception.SessionTerminatedException
import io.github.octaviusframework.driver.exception.SessionTerminatedExceptionReason
import io.github.octaviusframework.driver.session.OctaviusSession
import io.github.octaviusframework.driver.session.OctaviusSessionOperations
import io.github.octaviusframework.driver.session.TransactionIsolationLevel
import io.github.octaviusframework.driver.session.TransactionState
import io.github.octaviusframework.testsupport.AbstractIntegrationTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class TransactionTest : AbstractIntegrationTest() {

    private lateinit var session: OctaviusSession

    @BeforeEach
    fun setup() {
        session = openSession()

        session.createNativeQuery("CREATE TEMP TABLE IF NOT EXISTS tributes (id INT, province TEXT)").execute()
        session.createNativeQuery("TRUNCATE TABLE tributes").execute()
    }

    @AfterEach
    fun teardown() {
        try {
            session.close()
        } catch (e: Exception) {}
    }

    private fun countRows(): Long {
        val rows = session.createNativeQuery("SELECT COUNT(*) FROM tributes").fetchRows()
        return rows[0].get<Long>(0)
    }

    @Test
    fun `rolling back to a savepoint discards what came after it, and releasing one keeps it`() {
        session.autoCommit = false
        session.createNativeQuery("INSERT INTO tributes (id, province) VALUES (1, 'Gallia')").execute()

        val rubicon = session.setSavepoint("rubicon")
        session.createNativeQuery("INSERT INTO tributes (id, province) VALUES (2, 'Hispania')").execute()
        session.rollback(rubicon)
        assertEquals(1L, countRows())

        val alesia = session.setSavepoint()
        session.createNativeQuery("INSERT INTO tributes (id, province) VALUES (3, 'Asia')").execute()
        session.releaseSavepoint(alesia)

        session.commit()
        assertEquals(2L, countRows())
    }

    @Test
    fun `a savepoint answers its name as given, not quoted, or the one it has on the server`() {
        session.autoCommit = false
        val named = session.setSavepoint("alea \"iacta\" est")
        assertEquals("alea \"iacta\" est", named.name)

        val unnamed = session.setSavepoint()
        session.createNativeQuery("INSERT INTO tributes (id, province) VALUES (1, 'Gallia')").execute()
        session.createNativeQuery("ROLLBACK TO SAVEPOINT ${unnamed.name}").execute()
        assertEquals(0L, countRows())
        session.rollback(named)
    }

    @Test
    fun `the transaction state goes from idle to in transaction, to failed, and back on rollback`() {
        assertEquals(TransactionState.IDLE, session.transactionState)

        session.autoCommit = false

        assertEquals(TransactionState.IN_TRANSACTION, session.transactionState)

        try {
            session.createNativeQuery("INSERT INTO tributes (id, province) VALUES ('XLII', 'Gallia')").execute()
        } catch (e: OctaviusException) {
            // Expected syntax error
        }

        assertEquals(TransactionState.FAILED, session.transactionState)

        session.rollback()
        assertEquals(TransactionState.IN_TRANSACTION, session.transactionState)
    }

    // ------------------------------------------- the BEGIN goes out with the first statement

    private fun backendPid(): Int = session.createNativeQuery("SELECT pg_backend_pid()").fetchFieldStrict()

    /** What `pg_stat_activity` says the backend [pid] is doing, and the last statement it ran - asked from elsewhere. */
    private fun backend(pid: Int): Pair<String, String> = openSession().use { observer ->
        observer.createNativeQuery("SELECT state, query FROM pg_stat_activity WHERE pid = $1")
            .fetchRows(pid).single().let { it.get<String>(0) to it.get<String>(1) }
    }

    @Test
    fun `leaving auto-commit sends nothing until the first statement`() {
        val pid = backendPid()

        session.autoCommit = false

        assertEquals(TransactionState.IN_TRANSACTION, session.transactionState, "open from the caller's side")
        assertEquals("idle" to "SELECT pg_backend_pid()", backend(pid), "and not yet on the server's")

        session.createNativeQuery("INSERT INTO tributes (id, province) VALUES (1, 'Gallia')").execute()
        assertEquals("idle in transaction", backend(pid).first)

        session.rollback()
        assertEquals(0L, countRows())
    }

    @Test
    fun `a transaction that runs no statement is never sent`() {
        val pid = backendPid()

        session.autoCommit = false
        session.commit()
        session.rollback()
        session.autoCommit = true
        session.transaction.required(readOnly = true, statementTimeout = 5.seconds) { }
        session.transaction.nested(isolation = TransactionIsolationLevel.SERIALIZABLE) { }

        assertEquals("idle" to "SELECT pg_backend_pid()", backend(pid))
    }

    @Test
    fun `commit and rollback leave nothing open on the server`() {
        val pid = backendPid()
        session.autoCommit = false

        session.createNativeQuery("INSERT INTO tributes (id, province) VALUES (1, 'Gallia')").execute()
        session.commit()
        assertEquals("idle" to "COMMIT", backend(pid))
        assertEquals(TransactionState.IN_TRANSACTION, session.transactionState)

        session.createNativeQuery("INSERT INTO tributes (id, province) VALUES (2, 'Hispania')").execute()
        session.rollback()
        assertEquals("idle" to "ROLLBACK", backend(pid))

        session.autoCommit = true
        assertEquals("idle" to "ROLLBACK", backend(pid), "nothing was open, so nothing to commit")
        assertEquals(1L, countRows())
    }

    @Test
    fun `now() after a commit is the time of the next transaction, not of the commit`() {
        session.autoCommit = false
        session.createNativeQuery("INSERT INTO tributes (id, province) VALUES (1, 'Gallia')").execute()
        session.commit()

        // Taken on the server's own clock, after the commit and before anything else reaches this session.
        val afterCommit = openSession().use { it.createNativeQuery("SELECT clock_timestamp()::text").fetchFieldStrict<String>() }

        val nowIsLater = session.createNativeQuery("SELECT now() >= $1::text::timestamptz").fetchFieldStrict<Boolean>(afterCommit)
        assertTrue(nowIsLater, "now() belongs to a transaction the commit had already opened")
        session.rollback()
    }

    @Test
    fun `a savepoint can be what begins the transaction`() {
        session.autoCommit = false
        val savepoint = session.setSavepoint()
        session.createNativeQuery("INSERT INTO tributes (id, province) VALUES (1, 'Gallia')").execute()
        session.releaseSavepoint(savepoint)

        session.rollback()
        assertEquals(0L, countRows())
    }

    @Test
    fun `a validation probe does not begin the waiting transaction`() {
        val pid = backendPid()
        session.autoCommit = false

        assertTrue(session.isValid(1))

        assertEquals("idle", backend(pid).first)
    }

    @Test
    fun `a term refused on a transaction a hand-written BEGIN opened leaves auto-commit on as well`() {
        // No BEGIN of the driver's is coming here, so the terms go out as the scope is entered rather than with
        // the first statement - and the refusal has to be rolled back all the same.
        session.createNativeQuery("BEGIN").execute()

        assertThrows<OctaviusException> {
            session.transaction.required(statementTimeout = 30.days) {
                createNativeQuery("INSERT INTO tributes (id, province) VALUES (1, 'Gallia')").execute()
            }
        }

        assertTrue(session.autoCommit)
        assertEquals(TransactionState.IDLE, session.transactionState)
        assertEquals(0L, countRows())
    }

    @Test
    fun `whichever terminal begins the transaction reads its own answer`() {
        session.createNativeQuery("INSERT INTO tributes (id, province) VALUES (1, 'Gallia'), (2, 'Hispania')").execute()
        session.autoCommit = false

        val streamed = mutableListOf<Int>()
        session.createNativeQuery("SELECT id FROM tributes ORDER BY id").forEachField<Int>(fetchSize = 1) { streamed += it }
        session.rollback()
        val fetched = session.createNativeQuery("SELECT id FROM tributes ORDER BY id").fetchFields<Int>()
        session.rollback()
        val updated = session.createNativeQuery("UPDATE tributes SET province = upper(province)").executeUpdate()
        session.rollback()
        session.createNativeQuery("DELETE FROM tributes").execute()
        session.rollback()
        session.autoCommit = true

        assertEquals(listOf(1, 2), streamed)
        assertEquals(listOf(1, 2), fetched)
        assertEquals(2L, updated)
        assertEquals(2L, countRows())
    }

    @Test
    fun `a refused term is what the first statement throws, whichever terminal it is`() {
        // Past the int milliseconds statement_timeout is kept in, so the SET LOCAL after the BEGIN is refused.
        val terminals = listOf<OctaviusSessionOperations.() -> Unit>(
            { createNativeQuery("SELECT 1").forEachRow(fetchSize = 1) { } },
            { createNativeQuery("SELECT 1").fetchRows() },
            { createNativeQuery("INSERT INTO tributes (id, province) VALUES (1, 'Gallia')").executeUpdate() },
            { createNativeQuery("INSERT INTO tributes (id, province) VALUES (1, 'Gallia')").execute() }
        )

        for (terminal in terminals) {
            val thrown = assertThrows<OctaviusException> {
                session.transaction.required(statementTimeout = 30.days) { terminal(this) }
            }

            // The term's own refusal, not the 25P02 the statement drew from the transaction it failed
            assertEquals("22023", thrown.sqlState)
            assertTrue(session.autoCommit)
            assertEquals(TransactionState.IDLE, session.transactionState)
        }
        assertEquals(0L, countRows())
    }

    @Test
    fun `commit and switching auto-commit back on refuse a transaction an earlier error aborted`() {
        for (finish in listOf({ session.commit() }, { session.autoCommit = true })) {
            session.autoCommit = false
            session.createNativeQuery("INSERT INTO tributes (id, province) VALUES (1, 'Gallia')").execute()
            assertThrows<OctaviusException> {
                session.createNativeQuery("INSERT INTO tributes (id, province) VALUES ('XLII', 'Hispania')").execute()
            }

            // Sent, the COMMIT would come back as a ROLLBACK and nothing else, with row 1 gone and nobody told.
            val thrown = assertThrows<InvalidOperationException> { finish() }
            assertEquals(InvalidOperationExceptionReason.COMMIT_OF_FAILED_TRANSACTION, thrown.reason)
            assertEquals(TransactionState.FAILED, session.transactionState, "nothing was sent; the rollback is still owed")
            assertFalse(session.autoCommit)

            session.rollback()
            session.autoCommit = true
            assertEquals(0L, countRows())
        }
    }

    @Test
    fun `a required block that swallowed a server error fails at its commit`() {
        val thrown = assertThrows<InvalidOperationException> {
            session.transaction.required {
                createNativeQuery("INSERT INTO tributes (id, province) VALUES (1, 'Gallia')").execute()
                try {
                    createNativeQuery("INSERT INTO tributes (id, province) VALUES ('XLII', 'Hispania')").execute()
                } catch (e: OctaviusException) {
                    // Caught and carried on from, so the block returns normally over an aborted transaction.
                }
            }
        }

        assertEquals(InvalidOperationExceptionReason.COMMIT_OF_FAILED_TRANSACTION, thrown.reason)
        assertEquals(0L, countRows())
        assertEquals(true, session.autoCommit)
    }

    @Test
    fun `a required block commits when it returns and rolls back when it throws, leaving auto-commit on`() {
        session.transaction.required {
            createNativeQuery("INSERT INTO tributes (id, province) VALUES (1, 'Gallia')").execute()
        }
        assertEquals(1L, countRows())
        assertTrue(session.autoCommit)

        val mutiny = RuntimeException("The legion mutinied")
        val thrown = assertThrows<RuntimeException> {
            session.transaction.required {
                createNativeQuery("INSERT INTO tributes (id, province) VALUES (2, 'Hispania')").execute()
                throw mutiny
            }
        }
        assertSame(mutiny, thrown)
        assertEquals(1L, countRows())
        assertTrue(session.autoCommit)
    }

    @Test
    fun `a nested block commits with the one around it, and rolls back alone when it throws`() {
        session.transaction.required {
            createNativeQuery("INSERT INTO tributes (id, province) VALUES (1, 'Gallia')").execute()
            session.transaction.nested {
                createNativeQuery("INSERT INTO tributes (id, province) VALUES (2, 'Hispania')").execute()
            }
            assertThrows<RuntimeException> {
                session.transaction.nested {
                    createNativeQuery("INSERT INTO tributes (id, province) VALUES (3, 'Asia')").execute()
                    throw RuntimeException("The cohort broke ranks")
                }
            }
        }
        assertEquals(listOf(1, 2), session.createNativeQuery("SELECT id FROM tributes ORDER BY id").fetchFields<Int>())
    }

    @Test
    fun `the isolation level and read-only can be set outside a transaction and before its first statement, and not after`() {
        // Test autoCommit = true
        session.autoCommit = true
        session.transactionIsolationLevel = TransactionIsolationLevel.SERIALIZABLE
        assertEquals(TransactionIsolationLevel.SERIALIZABLE, session.transactionIsolationLevel)
        
        session.createNativeQuery("SELECT 1").fetchField<Any?>()
        
        // Allowed after query when autoCommit is true
        session.transactionIsolationLevel = TransactionIsolationLevel.READ_COMMITTED
        assertEquals(TransactionIsolationLevel.READ_COMMITTED, session.transactionIsolationLevel)
        
        // Test autoCommit = false
        session.autoCommit = false
        // Allowed before query
        session.transactionIsolationLevel = TransactionIsolationLevel.REPEATABLE_READ
        assertEquals(TransactionIsolationLevel.REPEATABLE_READ, session.transactionIsolationLevel)
        assertEquals("repeatable read", setting("transaction_isolation"))
        // Refused once a statement has begun the transaction, which goes on as it was
        for (change in listOf(
            { session.transactionIsolationLevel = TransactionIsolationLevel.SERIALIZABLE },
            { session.readOnly = true }
        )) {
            val refusal = assertThrows<InvalidOperationException> { change() }
            assertEquals(InvalidOperationExceptionReason.TRANSACTION_OPEN, refusal.reason)
        }
        assertEquals(TransactionState.IN_TRANSACTION, session.transactionState)
        assertEquals(TransactionIsolationLevel.REPEATABLE_READ, session.transactionIsolationLevel)
        assertFalse(session.readOnly)

        session.rollback()
        session.readOnly = true
        assertEquals("on", setting("transaction_read_only"))
    }

    @Test
    fun `switching auto-commit back on leaves it off where the server refuses the commit`() {
        createCensors()
        session.autoCommit = false
        appointTwoCensorsToOneOffice()

        assertThrows<ConstraintViolationException> { session.autoCommit = true }

        assertFalse(session.autoCommit)
        session.createNativeQuery("INSERT INTO tributes (id, province) VALUES (1, 'Gallia')").execute()
        session.rollback()
        assertEquals(0L, countRows())
    }

    /** A table whose unique constraint is checked by the commit. */
    private fun createCensors() = session.createNativeQuery(
        "CREATE TEMP TABLE censors (office INT UNIQUE DEFERRABLE INITIALLY DEFERRED)"
    ).execute()

    private fun appointTwoCensorsToOneOffice() {
        session.createNativeQuery("INSERT INTO censors VALUES (1), (1)").executeUpdate()
    }

    // ------------------------------------------- terms scoped to one transaction

    private fun setting(name: String): String =
        session.createNativeQuery("SELECT current_setting($1)").fetchFieldStrict<String>(name)

    @Test
    fun `required applies its terms to its own transaction only`() {
        fun terms() = listOf("transaction_isolation", "transaction_read_only", "statement_timeout", "transaction_timeout")
            .map { setting(it) }

        val inside = session.transaction.required(
            isolation = TransactionIsolationLevel.SERIALIZABLE,
            readOnly = true,
            statementTimeout = 7.seconds,
            transactionTimeout = 30.seconds
        ) { terms() }

        assertEquals(listOf("serializable", "on", "7s", "30s"), inside)
        assertEquals(listOf("read committed", "off", "0", "0"), terms())
        assertEquals(TransactionIsolationLevel.READ_COMMITTED, session.transactionIsolationLevel)
        assertFalse(session.readOnly)
    }

    // SHOW reports a transaction_timeout set after the clock started whether or not it took effect, so these two
    // look at what the server does instead

    @Test
    fun `a transaction timeout longer than the one transactions start with is the one that holds`() {
        // A default the server starts every transaction's clock with, as a role or a database setting gives it
        session.createNativeQuery("SET transaction_timeout = '200ms'").execute()

        val outcome = session.transaction.required(transactionTimeout = 5.seconds) {
            createNativeQuery("SELECT pg_sleep(0.5)").fetchRows()
            "still in the transaction"
        }

        assertEquals("still in the transaction", outcome)
    }

    @Test
    fun `a transaction timeout shorter than the one transactions start with is the one that holds`() {
        session.createNativeQuery("SET transaction_timeout = '30s'").execute()

        val ex = assertThrows<SessionTerminatedException> {
            session.transaction.required(transactionTimeout = 200.milliseconds) {
                createNativeQuery("SELECT pg_sleep(5)").fetchRows()
            }
        }

        assertEquals(SessionTerminatedExceptionReason.TRANSACTION_TIMEOUT, ex.reason)
        assertEquals("25P04", ex.sqlState)
    }

    @Test
    fun `a transaction given a snapshot reads the database as the transaction that exported it saw it`() {
        // A table every session sees, unlike the temporary one the other tests use.
        openSession().use { it.createNativeQuery("CREATE TABLE IF NOT EXISTS fasti (consul text)").execute() }
        openSession().use { exporter ->
            exporter.createNativeQuery("BEGIN ISOLATION LEVEL REPEATABLE READ").execute()
            val snapshot = exporter.createNativeQuery("SELECT pg_export_snapshot()").fetchFieldStrict<String>()
            openSession().use { it.createNativeQuery("INSERT INTO fasti VALUES ('Cicero')").execute() }

            val seen = session.transaction.required(
                isolation = TransactionIsolationLevel.REPEATABLE_READ,
                readOnly = true,
                snapshot = snapshot
            ) {
                createNativeQuery("SELECT count(*) FROM fasti").fetchFieldStrict<Long>()
            }

            assertEquals(0L, seen, "The row written after the export is not in the snapshot")
            assertEquals(1L, session.createNativeQuery("SELECT count(*) FROM fasti").fetchFieldStrict<Long>())
            exporter.createNativeQuery("COMMIT").execute()
        }
    }

    @Test
    fun `a joined transaction and a savepoint keep the terms the one around them began at`() {
        val inside = session.transaction.required(isolation = TransactionIsolationLevel.SERIALIZABLE, readOnly = true) {
            listOf(
                session.transaction.required(isolation = TransactionIsolationLevel.READ_COMMITTED) { setting("transaction_isolation") },
                session.transaction.nested(readOnly = false) { setting("transaction_read_only") }
            )
        }
        assertEquals(listOf("serializable", "on"), inside)
    }
}
