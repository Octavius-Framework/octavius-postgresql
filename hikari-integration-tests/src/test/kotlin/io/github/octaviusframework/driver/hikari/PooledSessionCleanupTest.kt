package io.github.octaviusframework.driver.hikari

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import io.github.octaviusframework.driver.jdbc.getOctaviusSession
import io.github.octaviusframework.driver.session.OctaviusSession
import io.github.octaviusframework.driver.session.TransactionState
import io.github.octaviusframework.testsupport.TestDatabase
import org.junit.jupiter.api.Test
import java.sql.Connection
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/**
 * A pooled connection outlives the session borrowed through it, so whatever that session left
 * on the connection would otherwise become the next borrower's starting state. Closing a session
 * has to hand back a connection that looks untouched.
 */
class PooledSessionCleanupTest {

    private fun pool() = HikariDataSource(HikariConfig().apply {
        jdbcUrl = TestDatabase.URL
        username = TestDatabase.USER
        password = TestDatabase.PASSWORD
        maximumPoolSize = 1   // guarantees the same physical connection comes back
        minimumIdle = 1
    })

    private fun OctaviusSession.listeningChannels(): Long =
        createNativeQuery("SELECT count(*) FROM pg_listening_channels()").fetchFieldStrict()

    private fun OctaviusSession.backendPid(): Int =
        createNativeQuery("SELECT pg_backend_pid()").fetchFieldStrict()

    // ---------------------------------------------------------------- LISTEN registrations

    @Test
    fun `a returned connection carries no subscriptions from its previous borrower`() {
        pool().use { pool ->
            val first = pool.getOctaviusSession()
            val pid = first.backendPid()
            first.notifications.listen("cleanup_chan", "cleanup_chan_2")
            assertEquals(2L, first.listeningChannels(), "the subscriptions should be live while in use")
            first.close()

            val second = pool.getOctaviusSession()
            assertEquals(pid, second.backendPid(), "expected the same physical connection back")
            assertEquals(0L, second.listeningChannels(), "the previous borrower's subscriptions leaked")
            second.close()
        }
    }

    @Test
    fun `a session that never subscribed still closes cleanly`() {
        pool().use { pool ->
            val session = pool.getOctaviusSession()
            assertEquals(1, session.createNativeQuery("SELECT 1").fetchFieldStrict<Int>())
            session.close()

            val next = pool.getOctaviusSession()
            assertEquals(0L, next.listeningChannels())
            next.close()
        }
    }

    @Test
    fun `unlistening by hand before closing is not undone twice`() {
        pool().use { pool ->
            val session = pool.getOctaviusSession()
            session.notifications.listen("cleanup_chan_3")
            session.notifications.unlistenAll()
            assertEquals(0L, session.listeningChannels())
            session.close()

            val next = pool.getOctaviusSession()
            assertEquals(1, next.createNativeQuery("SELECT 1").fetchFieldStrict<Int>())
            assertEquals(0L, next.listeningChannels())
            next.close()
        }
    }

    @Test
    fun `an unlistenAll undone by a rollback leaves no subscription to the next borrower`() {
        pool().use { ds ->
            ds.getOctaviusSession().use { first ->
                first.notifications.listen("senatus_curia")
                first.autoCommit = false
                first.notifications.unlistenAll()
                first.rollback()
                first.autoCommit = true
                assertEquals(1L, first.listeningChannels())
            }

            ds.getOctaviusSession().use { second -> assertEquals(0L, second.listeningChannels()) }
        }
    }

    // ------------------------------------------------------------------ a COPY left in flight

    /**
     * The transfer is not ended on the caller's behalf: `CopyOut.cancelCopy()` would have to read
     * the rest of the export first, on whatever thread handed the session back. The connection
     * leaves the pool instead, and what the copy had written never lands.
     */
    @Test
    fun `a session closed with a COPY still open loses its connection instead of returning it`() {
        pool().use { pool ->
            val first = pool.getOctaviusSession()
            first.createNativeQuery("CREATE TABLE IF NOT EXISTS pool_cleanup_copy (id INT)").execute()
            first.createNativeQuery("TRUNCATE pool_cleanup_copy").execute()
            val pid = first.backendPid()

            val copyIn = first.copy.copyIn("COPY pool_cleanup_copy FROM STDIN WITH (FORMAT CSV)")
            copyIn.writeToCopy("1\n".toByteArray())
            first.close() // neither endCopy() nor cancelCopy()

            val second = pool.getOctaviusSession()
            assertNotEquals(pid, second.backendPid(), "a connection in copy mode was handed to the next borrower")
            assertEquals(
                0L,
                second.createNativeQuery("SELECT count(*) FROM pool_cleanup_copy").fetchFieldStrict<Long>(),
                "a COPY IN that never reached endCopy() must land nothing"
            )
            second.createNativeQuery("DROP TABLE pool_cleanup_copy").execute()
            second.close()
        }
    }

    // ------------------------------------------------------- transactions the driver never opened

    @Test
    fun `a hand-written BEGIN does not follow the connection to the next borrower`() {
        val observer = TestDatabase.openSession()
        observer.createNativeQuery("CREATE TABLE IF NOT EXISTS pool_cleanup_test (id INT)").execute()
        observer.createNativeQuery("TRUNCATE pool_cleanup_test").execute()

        pool().use { pool ->
            val first = pool.getOctaviusSession()
            first.createNativeQuery("BEGIN").execute() // the driver is never told
            first.createNativeQuery("INSERT INTO pool_cleanup_test VALUES (1)").executeUpdate()
            assertEquals(TransactionState.IN_TRANSACTION, first.transactionState)
            first.close()

            val second = pool.getOctaviusSession()
            assertEquals(TransactionState.IDLE, second.transactionState, "an open transaction leaked into the pool")
            second.close()
        }

        assertEquals(
            0L,
            observer.createNativeQuery("SELECT count(*) FROM pool_cleanup_test").fetchFieldStrict<Long>(),
            "the abandoned work should have been rolled back, not committed"
        )

        observer.createNativeQuery("DROP TABLE IF EXISTS pool_cleanup_test").execute()
        observer.close()
    }

    @Test
    fun `a properly committed manual transaction is left alone`() {
        val observer = TestDatabase.openSession()
        observer.createNativeQuery("CREATE TABLE IF NOT EXISTS pool_cleanup_test_2 (id INT)").execute()
        observer.createNativeQuery("TRUNCATE pool_cleanup_test_2").execute()

        pool().use { pool ->
            val session = pool.getOctaviusSession()
            session.autoCommit = false
            session.createNativeQuery("INSERT INTO pool_cleanup_test_2 VALUES (1)").executeUpdate()
            session.commit()
            session.autoCommit = true
            session.close()
        }

        assertEquals(
            1L,
            observer.createNativeQuery("SELECT count(*) FROM pool_cleanup_test_2").fetchFieldStrict<Long>(),
            "committed work must survive the cleanup"
        )

        observer.createNativeQuery("DROP TABLE IF EXISTS pool_cleanup_test_2").execute()
        observer.close()
    }

    // ------------------------------------------------------- a pool that turns auto-commit off

    @Test
    fun `a manual transaction closed unfinished does not follow the connection to the next borrower`() {
        val observer = TestDatabase.openSession()
        observer.createNativeQuery("CREATE TABLE IF NOT EXISTS pool_cleanup_test_3 (id INT)").execute()
        observer.createNativeQuery("TRUNCATE pool_cleanup_test_3").execute()

        HikariDataSource(HikariConfig().apply {
            jdbcUrl = TestDatabase.URL
            username = TestDatabase.USER
            password = TestDatabase.PASSWORD
            maximumPoolSize = 1   // the same physical connection comes back
            minimumIdle = 1
            isAutoCommit = false
        }).use { pool ->
            val first = pool.getOctaviusSession()
            first.createNativeQuery("INSERT INTO pool_cleanup_test_3 VALUES (1)").executeUpdate()
            first.close() // neither committed nor rolled back

            val second = pool.getOctaviusSession()
            assertEquals(
                0L,
                second.createNativeQuery("SELECT count(*) FROM pool_cleanup_test_3").fetchFieldStrict<Long>(),
                "the next borrower carried on inside the first one's transaction"
            )
            second.commit()
            second.close()
        }

        assertEquals(
            0L,
            observer.createNativeQuery("SELECT count(*) FROM pool_cleanup_test_3").fetchFieldStrict<Long>(),
            "the unfinished work should have been rolled back, not committed by whoever came next"
        )

        observer.createNativeQuery("DROP TABLE IF EXISTS pool_cleanup_test_3").execute()
        observer.close()
    }


    @Test
    fun `a pool with auto-commit off parks its connections outside any transaction`() {
        val observer = TestDatabase.openSession()

        HikariDataSource(HikariConfig().apply {
            jdbcUrl = "${TestDatabase.URL}?application_name=pool_autocommit_off"
            username = TestDatabase.USER
            password = TestDatabase.PASSWORD
            maximumPoolSize = 2
            minimumIdle = 2
            isAutoCommit = false
        }).use { pool ->
            // Both borrowed at once, so both connections exist: one runs a statement and commits, the other
            // does nothing. The pool turned auto-commit off on each, which sends no BEGIN, and the commit sends
            // no BEGIN after itself either.
            val used = pool.getOctaviusSession()
            val untouched = pool.getOctaviusSession()
            used.createNativeQuery("SELECT 1").fetchFieldStrict<Int>()
            used.commit()
            used.close()
            untouched.close()

            val states = observer.createNativeQuery(
                "SELECT state FROM pg_stat_activity WHERE application_name = 'pool_autocommit_off'"
            ).fetchRows().map { it.get<String>(0) }

            assertEquals(listOf("idle", "idle"), states)
        }

        observer.close()
    }

    // ------------------------------------------------------- a connection the session does not own

    private fun committedRows(table: String, work: (Connection) -> Unit): Long {
        val observer = TestDatabase.openSession()
        observer.createNativeQuery("CREATE TABLE IF NOT EXISTS $table (id INT)").execute()
        observer.createNativeQuery("TRUNCATE $table").execute()

        pool().use { pool -> pool.connection.use(work) }

        val count = observer.createNativeQuery("SELECT count(*) FROM $table").fetchFieldStrict<Long>()
        observer.createNativeQuery("DROP TABLE IF EXISTS $table").execute()
        observer.close()
        return count
    }

    @Test
    fun `a transaction its owner began with auto-commit off is left to the owner`() {
        val count = committedRows("pool_cleanup_owned_1") { conn ->
            conn.autoCommit = false
            conn.getOctaviusSession(ownsConnection = false).use {
                it.createNativeQuery("INSERT INTO pool_cleanup_owned_1 VALUES (1)").executeUpdate()
            }
            conn.commit()
        }

        assertEquals(1L, count, "closing the session rolled back a transaction its owner then committed")
    }

    @Test
    fun `a transaction its owner began by hand is left to the owner`() {
        val count = committedRows("pool_cleanup_owned_2") { conn ->
            conn.createStatement().use { it.execute("BEGIN") }
            conn.getOctaviusSession(ownsConnection = false).use {
                it.createNativeQuery("INSERT INTO pool_cleanup_owned_2 VALUES (1)").executeUpdate()
            }
            conn.createStatement().use { it.execute("COMMIT") }
        }

        assertEquals(1L, count, "closing the session rolled back a transaction its owner then committed")
    }

    @Test
    fun `a transaction the session began itself is still rolled back`() {
        val count = committedRows("pool_cleanup_owned_3") { conn ->
            conn.getOctaviusSession(ownsConnection = false).use {
                it.createNativeQuery("BEGIN").execute()
                it.createNativeQuery("INSERT INTO pool_cleanup_owned_3 VALUES (1)").executeUpdate()
            }
            conn.createStatement().use { it.execute("COMMIT") } // the owner commits whatever is open
        }

        assertEquals(0L, count, "the session's abandoned work reached its owner's commit")
    }
}
