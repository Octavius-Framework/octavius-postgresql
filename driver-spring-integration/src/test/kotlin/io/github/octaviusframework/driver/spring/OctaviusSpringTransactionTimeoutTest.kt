package io.github.octaviusframework.driver.spring

import io.github.octaviusframework.client.OctaviusClient
import io.github.octaviusframework.driver.exception.ExecutionAbortedException
import io.github.octaviusframework.driver.exception.SessionTerminatedException
import io.github.octaviusframework.driver.exception.SessionTerminatedExceptionReason
import io.github.octaviusframework.testsupport.TestDatabase
import io.github.octaviusframework.testsupport.assumeUnreadFatalSurvives
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.autoconfigure.ImportAutoConfiguration
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.transaction.autoconfigure.TransactionManagerCustomizationAutoConfiguration
import org.springframework.boot.transaction.autoconfigure.TransactionManagerCustomizer
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.transaction.annotation.EnableTransactionManagement
import org.springframework.transaction.annotation.Transactional
import kotlin.time.Duration.Companion.seconds

private const val DATASOURCE_URL = TEST_DATASOURCE_URL
private const val DATASOURCE_USERNAME = "spring.datasource.username=${TestDatabase.USER}"
private const val DATASOURCE_PASSWORD = "spring.datasource.password=${TestDatabase.PASSWORD}"
private const val DATASOURCE_DRIVER = "spring.datasource.driver-class-name=io.github.octaviusframework.driver.jdbc.OctaviusDriver"

// One connection, so a backend pid that stays the same across calls is the connection surviving.
private const val ONE_CONNECTION = "spring.datasource.hikari.maximum-pool-size=1"
private const val KEPT_OPEN = "spring.datasource.hikari.minimum-idle=1"

/**
 * `@Transactional(timeout = …)` under the default [TransactionTimeoutScope.STATEMENT]: each statement is held to
 * the timeout by the server and cancelled past it, the transaction as a whole is not, and the connection outlives
 * a cancelled statement.
 */
@ImportAutoConfiguration(OctaviusSpringAutoConfiguration::class, DataSourceAutoConfiguration::class)
@SpringBootTest(
    classes = [TimeoutTestApplication::class],
    properties = [DATASOURCE_URL, DATASOURCE_USERNAME, DATASOURCE_PASSWORD, DATASOURCE_DRIVER, ONE_CONNECTION, KEPT_OPEN]
)
class OctaviusSpringTransactionTimeoutTest {

    @Autowired
    lateinit var octaviusTemplate: OctaviusTemplate

    @Autowired
    lateinit var service: TimeoutService

    private fun backendPid(): Int = octaviusTemplate.execute { createNativeQuery("SELECT pg_backend_pid()").fetchFieldStrict<Int>() }

    @Test
    fun `a statement that runs past the timeout is cancelled, and the connection stays`() {
        val before = backendPid()

        val aborted = assertThrows(ExecutionAbortedException::class.java) { service.sleepWithinOneSecond() }

        assertEquals("57014", aborted.sqlState)
        assertEquals(before, backendPid())
    }

    @Test
    fun `each statement is held to the timeout, not their sum, and the timeout ends with the transaction`() {
        // Past the transaction's timeout as a whole, a block still runs - where JdbcTemplate would refuse it
        assertEquals(1, service.secondBlockAfter(millis = 1_500))

        // The transaction committed, and nothing of its timeout followed the connection out of it
        assertEquals("0", octaviusTemplate.execute { createNativeQuery("SHOW statement_timeout").fetchFieldStrict<String>() })
    }
}

/**
 * [TransactionTimeoutScope.TRANSACTION], chosen through a customizer the way an application would keep the
 * auto-configured manager.
 */
@ImportAutoConfiguration(
    TransactionManagerCustomizationAutoConfiguration::class,
    OctaviusSpringAutoConfiguration::class,
    DataSourceAutoConfiguration::class
)
@SpringBootTest(
    classes = [TransactionScopeTestApplication::class],
    properties = [DATASOURCE_URL, DATASOURCE_USERNAME, DATASOURCE_PASSWORD, DATASOURCE_DRIVER, ONE_CONNECTION, KEPT_OPEN]
)
class OctaviusSpringTransactionScopeTest {

    @Autowired
    lateinit var octaviusTemplate: OctaviusTemplate

    @Autowired
    lateinit var service: TimeoutService

    private fun backendPid(): Int = octaviusTemplate.execute { createNativeQuery("SELECT pg_backend_pid()").fetchFieldStrict<Int>() }

    @Test
    fun `a statement that runs past the timeout ends the session, and the caller hears the timeout`() {
        val before = backendPid()

        val terminated = assertThrows(SessionTerminatedException::class.java) { service.sleepWithinOneSecond() }

        assertEquals(SessionTerminatedExceptionReason.TRANSACTION_TIMEOUT, terminated.reason)
        // The connection went with the session, and the pool opened another
        assertNotEquals(before, backendPid())
    }

    @Test
    fun `a transaction left idle past the timeout fails its commit with the timeout`() {
        assumeUnreadFatalSurvives()
        val terminated = assertThrows(SessionTerminatedException::class.java) { service.idlePastTheTimeoutWithinOneSecond() }

        assertEquals(SessionTerminatedExceptionReason.TRANSACTION_TIMEOUT, terminated.reason)
    }
}

/**
 * A `transaction_timeout` of the transaction's own, from the manager under [TransactionTimeoutScope.TRANSACTION]
 * and from the client's `SpringSessionProvider`, over connections that start every transaction with one of their
 * own, as a database or role default would.
 */
@ImportAutoConfiguration(
    TransactionManagerCustomizationAutoConfiguration::class,
    OctaviusSpringAutoConfiguration::class,
    DataSourceAutoConfiguration::class
)
@SpringBootTest(
    classes = [TransactionScopeTestApplication::class, ClientTestApplication::class],
    properties = [
        DATASOURCE_URL, DATASOURCE_USERNAME, DATASOURCE_PASSWORD, DATASOURCE_DRIVER,
        "spring.datasource.hikari.connection-init-sql=SET transaction_timeout = '200ms'"
    ]
)
class OctaviusSpringTimeoutOverADefaultTest {

    @Autowired
    lateinit var service: TimeoutService

    @Autowired
    lateinit var db: OctaviusClient

    @Test
    fun `a transaction's timeout replaces the one its connection starts transactions with`() {
        // Half a second within a timeout of two, past the connection's 200 ms
        assertEquals(1, service.halfASecondWithinTwoSeconds())
    }

    @Test
    fun `a client transaction's timeout replaces the one its connection starts transactions with`() {
        val one = db.transaction(transactionTimeout = 2.seconds) {
            rawQuery("SELECT pg_sleep(0.5)").fetchRows()
            rawQuery("SELECT 1").fetchFieldStrict<Int>()
        }

        assertEquals(1, one)
    }
}

@Configuration
@EnableTransactionManagement
open class TimeoutTestApplication {

    @Bean
    open fun timeoutService(octaviusTemplate: OctaviusTemplate): TimeoutService = TimeoutService(octaviusTemplate)
}

@Configuration
@EnableTransactionManagement
open class TransactionScopeTestApplication {

    @Bean
    open fun timeoutService(octaviusTemplate: OctaviusTemplate): TimeoutService = TimeoutService(octaviusTemplate)

    @Bean
    open fun transactionScope() = TransactionManagerCustomizer<OctaviusJdbcTransactionManager> {
        it.timeoutScope = TransactionTimeoutScope.TRANSACTION
    }
}

open class TimeoutService(private val octaviusTemplate: OctaviusTemplate) {

    private fun backendPid(): Int =
        octaviusTemplate.execute { createNativeQuery("SELECT pg_backend_pid()").fetchFieldStrict<Int>() }

    @Transactional(timeout = 1)
    open fun sleepWithinOneSecond() {
        octaviusTemplate.execute { createNativeQuery("SELECT pg_sleep(5)").fetchRows() }
    }

    @Transactional(timeout = 1)
    open fun secondBlockAfter(millis: Long): Int {
        octaviusTemplate.execute { createNativeQuery("SELECT 1").fetchFieldStrict<Int>() }
        Thread.sleep(millis)
        return octaviusTemplate.execute { createNativeQuery("SELECT 1").fetchFieldStrict<Int>() }
    }

    @Transactional(timeout = 2)
    open fun halfASecondWithinTwoSeconds(): Int = octaviusTemplate.execute {
        createNativeQuery("SELECT pg_sleep(0.5)").fetchRows()
        createNativeQuery("SELECT 1").fetchFieldStrict<Int>()
    }

    @Transactional(timeout = 1)
    open fun idlePastTheTimeoutWithinOneSecond() {
        awaitBackendGone(backendPid())
        // returns normally, so Spring commits a transaction the server has already ended
    }
}
