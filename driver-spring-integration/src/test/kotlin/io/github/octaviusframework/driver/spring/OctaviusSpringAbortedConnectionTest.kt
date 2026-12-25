package io.github.octaviusframework.driver.spring

import io.github.octaviusframework.driver.exception.InvalidOperationException
import io.github.octaviusframework.driver.exception.InvalidOperationExceptionReason
import io.github.octaviusframework.driver.exception.NetworkException
import io.github.octaviusframework.driver.exception.NetworkExceptionReason
import io.github.octaviusframework.driver.exception.SessionTerminatedException
import io.github.octaviusframework.driver.exception.SessionTerminatedExceptionReason
import io.github.octaviusframework.testsupport.TestDatabase
import io.github.octaviusframework.testsupport.assumeUnreadFatalSurvives
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.fail
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.autoconfigure.ImportAutoConfiguration
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Lazy
import org.springframework.transaction.annotation.EnableTransactionManagement
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.concurrent.TimeUnit

/**
 * A connection that goes in the middle of a Spring transaction takes the transaction with it: aborted on this
 * side, after which the pool's proxy answers everything with a bare `SQLException`, or ended by the server. A
 * commit or a savepoint release then says the connection is gone, and a rollback stays quiet, so the
 * exception that caused it is the one that leaves.
 */
@ImportAutoConfiguration(OctaviusSpringAutoConfiguration::class, DataSourceAutoConfiguration::class)
@SpringBootTest(
    classes = [AbortTestApplication::class],
    properties = [
        TEST_DATASOURCE_URL,
        "spring.datasource.username=${TestDatabase.USER}",
        "spring.datasource.password=${TestDatabase.PASSWORD}",
        "spring.datasource.driver-class-name=io.github.octaviusframework.driver.jdbc.OctaviusDriver",
        "spring.datasource.hikari.maximum-pool-size=1",
        "spring.datasource.hikari.minimum-idle=1"
    ]
)
class OctaviusSpringAbortedConnectionTest {

    @Autowired
    lateinit var octaviusTemplate: OctaviusTemplate

    @Autowired
    lateinit var service: AbortService

    @Test
    fun `a commit on a connection that is gone says the connection is gone`() {
        val ex = assertThrows(NetworkException::class.java) { service.abortThenCommit() }

        assertEquals(NetworkExceptionReason.CONNECTION_CLOSED, ex.reason)
    }

    /**
     * The rollback is already satisfied - the server discarded the transaction along with the
     * connection - so raising over the top of it would replace the exception the caller actually
     * needs to see with one about the cleanup.
     */
    @Test
    fun `an application exception survives a rollback on a connection that is gone`() {
        val ex = assertThrows(IllegalStateException::class.java) { service.abortThenThrow() }

        assertEquals("the failure worth reporting", ex.message)
    }

    @Test
    fun `an application exception survives a rollback with a COPY left unfinished`() {
        val ex = assertThrows(IllegalStateException::class.java) { service.copyThenThrow() }

        assertEquals("the failure worth reporting", ex.message)
    }

    @Test
    fun `a nested method's own exception survives a rollback to its savepoint with a COPY left unfinished`() {
        val ex = assertThrows(IllegalStateException::class.java) { service.nestedCopyThenThrow() }

        assertEquals("the failure worth reporting", ex.message)
    }

    @Test
    fun `a commit with a COPY left unfinished says so`() {
        val ex = assertThrows(InvalidOperationException::class.java) { service.copyThenCommit() }

        assertEquals(InvalidOperationExceptionReason.CONNECTION_BUSY, ex.reason)
    }

    @Test
    fun `a nested method's own exception survives a rollback to its savepoint on a connection that is gone`() {
        val ex = assertThrows(IllegalStateException::class.java) { service.nestedAbortThenThrow() }

        assertEquals("the failure worth reporting", ex.message)
    }

    @Test
    fun `a nested method that returned on a connection that is gone says the connection is gone`() {
        val ex = assertThrows(NetworkException::class.java) { service.nestedAbortThenReturn() }

        assertEquals(NetworkExceptionReason.CONNECTION_CLOSED, ex.reason)
    }

    @Test
    fun `a nested method begun on a connection that is gone says the connection is gone`() {
        val ex = assertThrows(NetworkException::class.java) { service.abortThenNested() }

        assertEquals(NetworkExceptionReason.CONNECTION_CLOSED, ex.reason)
    }

    /**
     * The method that joined inside the savepoint marks the transaction rollback-only as it fails, and rolling
     * back to the savepoint clears the mark along with what it did - so what the commit reports is the connection.
     */
    @Test
    fun `a transaction carried on past a failed nested method on a connection that is gone says the connection is gone`() {
        val ex = assertThrows(NetworkException::class.java) { service.swallowANestedFailureThenCommit() }

        assertEquals(NetworkExceptionReason.CONNECTION_CLOSED, ex.reason)
    }

    @Test
    fun `an application exception survives a rollback that finds the session ended by the server`() {
        val ex = assertThrows(IllegalStateException::class.java) { service.terminatedThenThrow() }

        assertEquals("the failure worth reporting", ex.message)
        // and the pool has replaced the connection it lost
        assertEquals(1, octaviusTemplate.execute { createNativeQuery("SELECT 1").fetchFieldStrict<Int>() })
    }

    @Test
    fun `a commit on a session the server ended says why it did not happen`() {
        assumeUnreadFatalSurvives()
        val terminated = assertThrows(SessionTerminatedException::class.java) { service.terminatedThenCommit() }

        assertEquals(SessionTerminatedExceptionReason.ADMINISTRATOR_COMMAND, terminated.reason)
    }
}

@Configuration
@EnableTransactionManagement
open class AbortTestApplication {

    @Bean
    open fun abortService(octaviusTemplate: OctaviusTemplate): AbortService = AbortService(octaviusTemplate)
}

open class AbortService(private val octaviusTemplate: OctaviusTemplate) {

    @Transactional
    open fun abortThenCommit() {
        octaviusTemplate.execute { createNativeQuery("SELECT 1").fetchFieldStrict<Int>() }
        octaviusTemplate.execute { abort() }
        // returns normally, so Spring tries to commit a transaction that no longer has a connection
    }

    @Transactional
    open fun abortThenThrow() {
        octaviusTemplate.execute { abort() }
        throw IllegalStateException("the failure worth reporting")
    }

    private fun startCopy() = octaviusTemplate.execute {
        createNativeQuery("CREATE TEMP TABLE unfinished (id INT) ON COMMIT DROP").execute()
        copy.copyIn("COPY unfinished FROM STDIN")
    }

    @Transactional
    open fun copyThenThrow() {
        startCopy()
        throw IllegalStateException("the failure worth reporting")
    }

    @Transactional
    open fun nestedCopyThenThrow() {
        octaviusTemplate.execute { createNativeQuery("SELECT 1").fetchFieldStrict<Int>() }
        self.copyInSavepointThenThrow()
    }

    @Transactional(propagation = Propagation.NESTED)
    open fun copyInSavepointThenThrow() {
        startCopy()
        throw IllegalStateException("the failure worth reporting")
    }

    @Transactional
    open fun copyThenCommit() {
        startCopy()
        // returns normally, so Spring tries to commit over the COPY
    }

    @Lazy
    @Autowired
    lateinit var self: AbortService

    @Transactional
    open fun nestedAbortThenThrow() {
        octaviusTemplate.execute { createNativeQuery("SELECT 1").fetchFieldStrict<Int>() }
        self.abortInSavepointThenThrow()
    }

    @Transactional(propagation = Propagation.NESTED)
    open fun abortInSavepointThenThrow() {
        octaviusTemplate.execute { abort() }
        throw IllegalStateException("the failure worth reporting")
    }

    @Transactional
    open fun nestedAbortThenReturn() {
        octaviusTemplate.execute { createNativeQuery("SELECT 1").fetchFieldStrict<Int>() }
        self.abortInSavepoint()
    }

    @Transactional(propagation = Propagation.NESTED)
    open fun abortInSavepoint() {
        octaviusTemplate.execute { abort() }
        // returns normally, so Spring tries to release a savepoint that no longer has a connection
    }

    @Transactional
    open fun abortThenNested() {
        octaviusTemplate.execute { createNativeQuery("SELECT 1").fetchFieldStrict<Int>() }
        octaviusTemplate.execute { abort() }
        self.selectInSavepoint()
    }

    @Transactional(propagation = Propagation.NESTED)
    open fun selectInSavepoint() {
        octaviusTemplate.execute { createNativeQuery("SELECT 1").fetchFieldStrict<Int>() }
    }

    @Transactional
    open fun swallowANestedFailureThenCommit() {
        octaviusTemplate.execute { createNativeQuery("SELECT 1").fetchFieldStrict<Int>() }
        try {
            self.abortInSavepointThenFailAsParticipant()
        } catch (_: IllegalStateException) {
            // The nested work is given up, and the transaction carries on without it
        }
        // returns normally, so Spring tries to commit a transaction that no longer has a connection
    }

    @Transactional(propagation = Propagation.NESTED)
    open fun abortInSavepointThenFailAsParticipant() {
        octaviusTemplate.execute { abort() }
        self.failAsParticipant()
    }

    @Transactional
    open fun failAsParticipant() {
        throw IllegalStateException("the nested work failed")
    }

    @Transactional
    open fun terminatedThenThrow() {
        terminateBackend(backendPid())
        throw IllegalStateException("the failure worth reporting")
    }

    @Transactional
    open fun terminatedThenCommit() {
        terminateBackend(backendPid())
    }

    private fun backendPid(): Int =
        octaviusTemplate.execute { createNativeQuery("SELECT pg_backend_pid()").fetchFieldStrict<Int>() }
}

/** Ends backend [pid] from a session of its own, and returns once it has gone. */
internal fun terminateBackend(pid: Int) {
    TestDatabase.openSession().use { it.createNativeQuery("SELECT pg_terminate_backend($1)").fetchFieldStrict<Boolean>(pid) }
    awaitBackendGone(pid)
}

/** Waits until backend [pid] has left `pg_stat_activity` - by then it has sent its FATAL. */
internal fun awaitBackendGone(pid: Int) {
    TestDatabase.openSession().use { observer ->
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (observer.createNativeQuery("SELECT count(*) FROM pg_stat_activity WHERE pid = $1").fetchFieldStrict<Long>(pid) > 0) {
            if (System.nanoTime() > deadline) fail("backend $pid never went away")
            Thread.sleep(20)
        }
    }
}
