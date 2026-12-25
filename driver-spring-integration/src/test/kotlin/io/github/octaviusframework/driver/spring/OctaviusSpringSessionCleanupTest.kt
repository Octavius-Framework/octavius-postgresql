package io.github.octaviusframework.driver.spring

import io.github.octaviusframework.driver.exception.OctaviusException
import io.github.octaviusframework.driver.session.OctaviusSessionOperations
import io.github.octaviusframework.testsupport.TestDatabase
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.autoconfigure.ImportAutoConfiguration
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.SingleConnectionDataSource
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.annotation.EnableTransactionManagement
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import javax.sql.DataSource

/**
 * What a session or a transaction leaves on a connection, as Spring gives it back to the pool: `LISTEN`
 * registrations, a hand-written `BEGIN`, an unfinished `COPY`.
 *
 * The pool holds exactly one connection here, so "the next borrower" is the next statement in these
 * tests and anything left behind is visible immediately.
 */
@ImportAutoConfiguration(OctaviusSpringAutoConfiguration::class, DataSourceAutoConfiguration::class)
@SpringBootTest(
    classes = [CleanupTestApplication::class],
    properties = [
        TEST_DATASOURCE_URL,
        "spring.datasource.username=${TestDatabase.USER}",
        "spring.datasource.password=${TestDatabase.PASSWORD}",
        "spring.datasource.driver-class-name=io.github.octaviusframework.driver.jdbc.OctaviusDriver",
        "spring.datasource.hikari.maximum-pool-size=1",
        "spring.datasource.hikari.minimum-idle=1"
    ]
)
class OctaviusSpringSessionCleanupTest {

    @Autowired
    lateinit var octaviusTemplate: OctaviusTemplate

    @Autowired
    lateinit var service: CleanupService

    @Autowired
    lateinit var dataSource: DataSource

    @Autowired
    lateinit var transactionManager: PlatformTransactionManager

    private fun listeningChannels(): Long =
        octaviusTemplate.execute { createNativeQuery("SELECT count(*) FROM pg_listening_channels()").fetchFieldStrict() }

    private fun backendPid(): Int =
        octaviusTemplate.execute { createNativeQuery("SELECT pg_backend_pid()").fetchFieldStrict() }

    /**
     * Puts the one connection in the pool back to a known state by hand, so that each test fails on
     * its own assertion rather than on whatever the test before it left behind - which is the whole
     * point here, since these tests are about state that outlives a connection's borrower.
     *
     * Some of that state cannot be cleaned with a statement: a connection left mid-`COPY` refuses
     * everything. That one is dropped instead, which is what a session closing over it would do.
     */
    @BeforeEach
    fun `start every test on a connection carrying nothing`() {
        try {
            octaviusTemplate.execute {
                createNativeQuery("ROLLBACK").execute()
                createNativeQuery("UNLISTEN *").execute()
            }
        } catch (_: OctaviusException) {
            runCatching { octaviusTemplate.execute { abort() } }
        }
        service.createTable()
    }

    // ------------------------------------------------------------- outside a transaction

    @Test
    fun `a subscription made outside a transaction does not outlive the call that made it`() {
        val pid = backendPid()
        octaviusTemplate.execute { notifications.listen("spring_cleanup_chan") }

        assertEquals(pid, backendPid(), "expected the same physical connection back")
        assertEquals(0L, listeningChannels())
    }

    @Test
    fun `a hand-written BEGIN outside a transaction does not follow the connection back`() {
        octaviusTemplate.execute {
            createNativeQuery("BEGIN").execute() // the driver is never told
            createNativeQuery("INSERT INTO spring_cleanup (val) VALUES ('abandoned')").executeUpdate()
        }

        // Rolled back rather than committed: the driver has no idea what that work was.
        val count = octaviusTemplate.execute {
            createNativeQuery("SELECT count(*) FROM spring_cleanup").fetchFieldStrict<Long>()
        }
        assertEquals(0L, count)
    }

    /**
     * A transfer nobody ended cannot be reset away - ending a `COPY OUT` means reading the rest of
     * the export first - so the connection leaves the pool instead, the same trade a session closed
     * by hand makes.
     */
    @Test
    fun `a COPY left open inside a block costs the connection rather than poisoning the pool`() {
        val pid = backendPid()

        octaviusTemplate.execute {
            val copyIn = copy.copyIn("COPY spring_cleanup (val) FROM STDIN WITH (FORMAT CSV)")
            copyIn.writeToCopy("abandoned\n".toByteArray())
            // neither endCopy() nor cancelCopy()
        }

        assertNotEquals(pid, backendPid(), "a connection in copy mode was handed to the next borrower")
        val count = octaviusTemplate.execute {
            createNativeQuery("SELECT count(*) FROM spring_cleanup").fetchFieldStrict<Long>()
        }
        assertEquals(0L, count, "a COPY IN that never reached endCopy() must land nothing")
    }

    // -------------------------------------------------------------- inside a transaction

    @Test
    fun `a subscription made inside a transaction is undone when the transaction commits`() {
        service.subscribeAndCommit("spring_cleanup_committed")

        assertEquals(0L, listeningChannels())
    }

    /**
     * The case that decides where in Spring's completion sequence the cleanup hangs.
     *
     * A transaction that failed on the server is still failed when `beforeCompletion` runs, and
     * PostgreSQL ignores every statement until the block ends - `25P02`, measured. A reset attempted
     * there would raise, and a session that cannot reset its connection gives the connection up
     * instead, so every failed transaction would cost one. `afterCompletion` runs once the rollback
     * is through and the connection answers again.
     */
    @Test
    fun `a transaction that failed on the server does not cost its connection`() {
        val pid = backendPid()

        runCatching { service.subscribeThenFailOnTheServer("spring_cleanup_failed") }

        assertEquals(pid, backendPid(), "the connection was given up rather than reset")
        assertEquals(0L, listeningChannels())
    }

    @Test
    fun `a subscription made in another manager's transaction lasts as long as that does`() {
        TransactionTemplate(DataSourceTransactionManager(dataSource)).executeWithoutResult {
            octaviusTemplate.execute { notifications.listen("spring_cleanup_foreign") }
            octaviusTemplate.execute { createNativeQuery("INSERT INTO spring_cleanup (val) VALUES ('kept')").executeUpdate() }
        }

        assertEquals(0L, listeningChannels())
        assertEquals(1L, rows())
    }

    // ------------------------------------------- where Spring runs no transaction on the connection

    /** With one connection in the pool, the transaction inside gets it only if the method around it lets it go. */
    @Test
    fun `a method where a transaction is only supported goes on after one inside it`() {
        val supported = TransactionTemplate(transactionManager).apply {
            propagationBehavior = TransactionDefinition.PROPAGATION_SUPPORTS
        }

        val counts = supported.execute {
            val before = rows()
            service.insert("inside")
            before to rows()
        }
        assertEquals(0L to 1L, counts)
    }

    @Test
    fun `a subscription made inside a transaction on another DataSource does not outlive the call that made it`() {
        val other = SingleConnectionDataSource(TestDatabase.URL, TestDatabase.USER, TestDatabase.PASSWORD, true)
        try {
            val pid = backendPid()
            TransactionTemplate(OctaviusJdbcTransactionManager(other)).executeWithoutResult {
                octaviusTemplate.execute { notifications.listen("spring_cleanup_other") }
            }

            assertEquals(pid, backendPid(), "expected the same physical connection back")
            assertEquals(0L, listeningChannels())
        } finally {
            other.destroy()
        }
    }

    private fun rows(): Long =
        octaviusTemplate.execute { createNativeQuery("SELECT count(*) FROM spring_cleanup").fetchFieldStrict() }
}

@Configuration
@EnableTransactionManagement
open class CleanupTestApplication {

    @Bean
    open fun cleanupService(octaviusTemplate: OctaviusTemplate): CleanupService = CleanupService(octaviusTemplate)
}

open class CleanupService(private val octaviusTemplate: OctaviusTemplate) {

    open fun createTable() {
        octaviusTemplate.execute {
            createNativeQuery("CREATE TABLE IF NOT EXISTS spring_cleanup (id SERIAL PRIMARY KEY, val TEXT)").execute()
            createNativeQuery("TRUNCATE spring_cleanup").execute()
        }
    }

    @Transactional
    open fun insert(value: String) {
        octaviusTemplate.execute { createNativeQuery("INSERT INTO spring_cleanup (val) VALUES ($1)").executeUpdate(value) }
    }

    @Transactional
    open fun subscribeAndCommit(channel: String) {
        octaviusTemplate.execute { notifications.listen(channel) }
    }

    @Transactional
    open fun subscribeThenFailOnTheServer(channel: String) {
        octaviusTemplate.execute {
            notifications.listen(channel)
            createNativeQuery("SELECT 1 / 0").execute() // leaves the transaction in a failed state
        }
    }
}

/**
 * The read-only flag and the isolation level a transaction set, put back on its connection by the manager.
 * HikariCP puts them back itself when they were set through its proxy, so this runs over a data source that
 * does not: one connection, handed out again as the last borrower left it.
 */
class OctaviusSpringCharacteristicsResetTest {

    @Test
    fun `a read-only serializable transaction leaves its connection as it found it`() {
        val dataSource = SingleConnectionDataSource(TestDatabase.URL, TestDatabase.USER, TestDatabase.PASSWORD, true)
        try {
            val template = OctaviusTemplate(dataSource)
            val transaction = TransactionTemplate(OctaviusJdbcTransactionManager(dataSource)).apply {
                isReadOnly = true
                isolationLevel = TransactionDefinition.ISOLATION_SERIALIZABLE
            }

            assertEquals("serializable" to "on", transaction.execute { template.execute { characteristics() } })
            assertEquals("read committed" to "off", template.execute { characteristics() })
        } finally {
            dataSource.destroy()
        }
    }
}

/** The isolation level and the read-only flag the session's statements run under, as the server reports them. */
private fun OctaviusSessionOperations.characteristics(): Pair<String, String> {
    val row = createNativeQuery(
        "SELECT current_setting('transaction_isolation') AS isolation, current_setting('transaction_read_only') AS read_only"
    ).fetchRowStrict()
    return row.get<String>("isolation") to row.get<String>("read_only")
}
