package io.github.octaviusframework.client.session

import io.github.octaviusframework.client.OctaviusClient
import io.github.octaviusframework.client.transaction.TransactionPropagation
import io.github.octaviusframework.driver.exception.InvalidOperationException
import io.github.octaviusframework.driver.exception.InvalidOperationExceptionReason
import io.github.octaviusframework.testsupport.AbstractIntegrationTest
import io.github.octaviusframework.testsupport.TestDatabase
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals

class DefaultSessionProviderNestingTest : AbstractIntegrationTest() {

    override val schema = "CREATE TABLE probe_rows (tag TEXT PRIMARY KEY)"

    private fun pool(size: Int, connectionTimeoutMs: Long = 30_000) = TestDatabase.dataSource {
        maximumPoolSize = size
        connectionTimeout = connectionTimeoutMs
    }

    /** Six rows out of nothing, so a walk has something to walk and the test owns no table. */
    private val SIX_ROWS = "SELECT n FROM generate_series(1, 6) AS n"

    private fun OctaviusClient.pid(): Int = rawQuery("SELECT pg_backend_pid()").fetchFieldStrict<Int>()

    @Test
    fun `two levels of REQUIRES_NEW unwind in order`() {
        pool(3).use { p ->
            OctaviusClient.fromDataSource(p).use { db ->
                db.transaction {
                    val l0 = pid()
                    transaction(propagation = TransactionPropagation.REQUIRES_NEW) {
                        val l1 = pid()
                        transaction(propagation = TransactionPropagation.REQUIRES_NEW) {
                            val l2 = pid()
                            assertNotEquals(l1, l2)
                            assertNotEquals(l0, l2)
                        }
                        assertEquals(l1, pid(), "level 1 must be bound again")
                    }
                    assertEquals(l0, pid(), "level 0 must be bound again")
                }
            }
        }
    }

    @Test
    fun `work after a REQUIRES_NEW still rolls back with the outer transaction`() {
        pool(3).use { p ->
            OctaviusClient.fromDataSource(p).use { db ->
                db.rawQuery("TRUNCATE probe_rows").execute()

                assertFailsWith<IllegalStateException> {
                    db.transaction {
                        transaction(propagation = TransactionPropagation.REQUIRES_NEW) {
                            rawQuery("INSERT INTO probe_rows VALUES ('inner')").executeUpdate()
                        }
                        // If the binding were lost here this would auto-commit on a borrowed session.
                        rawQuery("INSERT INTO probe_rows VALUES ('after')").executeUpdate()
                        error("take the outer transaction down")
                    }
                }

                val tags = db.rawQuery("SELECT tag FROM probe_rows ORDER BY tag").fetchFields<String>()
                assertEquals(listOf("inner"), tags, "'after' must have rolled back with the outer transaction")
            }
        }
    }

    // --- One session per thread, not one per level -------------------------------------------------
    //
    // `execute` binds the session it borrows, so nested client calls join it instead of borrowing again.
    // Documented in docs/client/transactions-failures.md#one-session-per-thread-not-one-per-level.

    @Test
    fun `nested client calls share one connection, in a transaction or not, and REQUIRES_NEW alone takes a second`() {
        pool(3).use { p ->
            OctaviusClient.fromDataSource(p).use { db ->
                val active = { p.hikariPoolMXBean.activeConnections }
                assertEquals(1, db.execute { db.execute { active() } })
                assertEquals(1, db.transaction { db.execute { db.execute { active() } } })
                assertEquals(2, db.transaction { db.transaction(propagation = TransactionPropagation.REQUIRES_NEW) { active() } })
            }
        }
    }

    @Test
    fun `REQUIRES_NEW inside execute still takes a session of its own`() {
        pool(3).use { p ->
            OctaviusClient.fromDataSource(p).use { db ->
                db.execute {
                    val outer = db.pid()
                    val inner = db.transaction(propagation = TransactionPropagation.REQUIRES_NEW) { db.pid() }

                    assertNotEquals(outer, inner, "REQUIRES_NEW must not join the session execute bound")
                    assertEquals(outer, db.pid(), "the execute session must be bound again afterwards")
                }
            }
        }
    }

    // --- A transaction opened on a session `execute` already bound ----------------------------------

    @Test
    fun `a transaction opened inside execute, a NESTED one too, commits and rolls back on the bound session`() {
        // For NESTED there is nothing to take a savepoint in, so its scope is the one that opens the transaction.
        withProbeTable { db ->
            for (propagation in listOf(TransactionPropagation.REQUIRED, TransactionPropagation.NESTED)) {
                fun record(tag: String) = db.rawQuery("INSERT INTO probe_rows VALUES (@tag)").executeUpdate("tag" to tag)

                db.execute { db.transaction(propagation = propagation) { record("kept by $propagation") } }
                assertFailsWith<IllegalStateException> {
                    db.execute {
                        db.transaction(propagation = propagation) {
                            record("gone")
                            error("take it down")
                        }
                    }
                }
            }
            assertEquals(
                listOf("kept by NESTED", "kept by REQUIRED"),
                db.rawQuery("SELECT tag FROM probe_rows ORDER BY tag").fetchFields<String>()
            )
        }
    }

    @Test
    fun `a NESTED transaction takes its savepoint in one begun through the session itself`() {
        withProbeTable { db ->
            fun record(tag: String) = db.rawQuery("INSERT INTO probe_rows VALUES (@tag)").executeUpdate("tag" to tag)

            db.execute {
                transaction.required {
                    record("kept")
                    assertFailsWith<IllegalStateException> {
                        db.transaction(propagation = TransactionPropagation.NESTED) {
                            record("gone")
                            error("back to the savepoint")
                        }
                    }
                }
            }
            assertEquals(listOf("kept"), db.rawQuery("SELECT tag FROM probe_rows").fetchFields<String>())
        }
    }

    // --- Querying from inside a result -------------------------------------------------------------
    //
    // A client query made from inside a `forEach*` block runs on the session the walk is reading from,
    // which is busy - so it is refused, and refused the same way whether or not a transaction is open.
    // Documented in docs/client/transactions-failures.md#querying-from-inside-a-result.

    @Test
    fun `a nested query inside forEachRow collides, in a transaction or not`() {
        assertForEachCollides { _, body -> body() }
        assertForEachCollides { db, body -> db.transaction { body() } }
    }

    private fun assertForEachCollides(around: (OctaviusClient, () -> Unit) -> Unit) {
        pool(3).use { p ->
            OctaviusClient.fromDataSource(p).use { db ->
                val seen = mutableListOf<Int>()

                val failure = assertFailsWith<InvalidOperationException> {
                    around(db) {
                        db.rawQuery(SIX_ROWS).forEachRow(fetchSize = 2) { row ->
                            seen += row.get<Int>("n")
                            db.rawQuery("SELECT 1 AS one").fetchFieldStrict<Int>()
                        }
                    }
                }

                assertEquals(
                    InvalidOperationExceptionReason.CONNECTION_BUSY,
                    failure.reason,
                    "the nested query lands on the bound session, which is still reading the result"
                )
                assertEquals(1, seen.size, "the walk stops at the row the nested query was made from")
                assertEquals(
                    0,
                    p.hikariPoolMXBean.activeConnections,
                    "nothing was left checked out by the attempt"
                )
            }
        }
    }

    private fun withProbeTable(body: (OctaviusClient) -> Unit) {
        pool(3).use { p ->
            OctaviusClient.fromDataSource(p).use { db ->
                db.rawQuery("TRUNCATE probe_rows").execute()
                body(db)
            }
        }
    }
}
