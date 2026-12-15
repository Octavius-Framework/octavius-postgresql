package io.github.octaviusframework.driver.spring

import io.github.octaviusframework.driver.exception.ConstraintViolationException
import io.github.octaviusframework.driver.exception.StatementException
import io.github.octaviusframework.driver.exception.TransactionStateException
import io.github.octaviusframework.driver.exception.TransactionStateExceptionReason
import io.github.octaviusframework.driver.session.OctaviusSessionOperations
import io.github.octaviusframework.testsupport.TestDatabase
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.autoconfigure.ImportAutoConfiguration
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Lazy
import org.springframework.transaction.annotation.EnableTransactionManagement
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.UnexpectedRollbackException
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.util.concurrent.atomic.AtomicInteger

@ImportAutoConfiguration(OctaviusSpringAutoConfiguration::class, DataSourceAutoConfiguration::class)
@SpringBootTest(classes = [TestApplication::class], properties = [
    TEST_DATASOURCE_URL,
    "spring.datasource.username=${TestDatabase.USER}",
    "spring.datasource.password=${TestDatabase.PASSWORD}",
    "spring.datasource.driver-class-name=io.github.octaviusframework.driver.jdbc.OctaviusDriver"
])
class OctaviusSpringTransactionTest {

    @Autowired
    lateinit var octaviusTemplate: OctaviusTemplate

    @Autowired
    lateinit var testService: TestService

    @Test
    fun `a failed NESTED method rolls back to its savepoint`() {
        testService.createTable()

        testService.insertWithNestedRollback()

        assertEquals(listOf("outer"), committedValues())
    }

    @Test
    fun `a NESTED method commits with the transaction around it`() {
        testService.createTable()

        testService.insertWithNestedCommit()

        assertEquals(listOf("nested", "outer"), committedValues())
    }

    @Test
    fun `a transaction a failed participant marked rollback-only rolls back`() {
        testService.createTable()

        assertThrows(UnexpectedRollbackException::class.java) { testService.insertThenSwallowAFailedParticipant() }

        assertEquals(emptyList<String>(), committedValues())
    }

    @Test
    fun `a savepoint that could not be taken is the driver's exception`() {
        testService.createTable()

        val ex = assertThrows(TransactionStateException::class.java) { testService.nestedAfterAFailedStatement() }

        assertEquals(TransactionStateExceptionReason.IN_FAILED_TRANSACTION, ex.reason)
    }

    @Test
    fun `a REQUIRES_NEW transaction commits on its own when the one around it rolls back`() {
        testService.createTable()

        assertThrows(RuntimeException::class.java) { testService.insertAroundANewTransactionThenFail() }

        assertEquals(listOf("inner"), committedValues())
    }

    @Test
    fun `a transaction gets its own session back once a REQUIRES_NEW one inside it ends`() {
        val (outer, inner, resumed) = testService.sessionsAroundANewTransaction()

        assertNotSame(outer, inner)
        assertSame(outer, resumed)
    }

    private fun committedValues(): List<String> =
        octaviusTemplate.execute { createNativeQuery("SELECT val FROM test_spring ORDER BY val").fetchFields<String>() }

    @Test
    fun `a commit the server refused is the driver's exception, and synchronizations hear it rolled back`() {
        testService.createTableWithDeferredConstraint()
        val outcome = AtomicInteger(-1)

        assertThrows(ConstraintViolationException::class.java) {
            testService.insertWithDeferredConstraintViolationObserved(outcome)
        }

        assertEquals(TransactionSynchronization.STATUS_ROLLED_BACK, outcome.get())
    }
}

@Configuration
@EnableTransactionManagement
open class TestApplication {
    
    @Bean
    open fun testService(octaviusTemplate: OctaviusTemplate): TestService {
        return TestService(octaviusTemplate)
    }
}

class NestedRollbackException : RuntimeException("Nested rollback")

open class TestService(private val octaviusTemplate: OctaviusTemplate) {

    open fun createTable() {
        octaviusTemplate.execute { createNativeQuery("CREATE TABLE IF NOT EXISTS test_spring (id SERIAL PRIMARY KEY, val TEXT)").execute() }
        octaviusTemplate.execute { createNativeQuery("TRUNCATE test_spring").execute() }
    }

    open fun createTableWithDeferredConstraint() {
        octaviusTemplate.execute {
            createNativeQuery("CREATE TABLE IF NOT EXISTS test_deferred (id INT, CONSTRAINT unique_id UNIQUE (id) DEFERRABLE INITIALLY DEFERRED)").execute()
            createNativeQuery("TRUNCATE test_deferred").execute()
        }
    }

    @Transactional
    open fun insertWithRollback() {
        octaviusTemplate.execute { createNativeQuery("INSERT INTO test_spring (val) VALUES ('test')").execute() }
        throw RuntimeException("Rollback")
    }

    @Transactional
    open fun insertWithDeferredConstraintViolation() {
        octaviusTemplate.execute {
            createNativeQuery("INSERT INTO test_deferred (id) VALUES (1)").execute()
            createNativeQuery("INSERT INTO test_deferred (id) VALUES (1)").execute()
        }
    }

    @Transactional
    open fun insertWithDeferredConstraintViolationObserved(outcome: AtomicInteger) {
        TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
            override fun afterCompletion(status: Int) = outcome.set(status)
        })
        insertWithDeferredConstraintViolation()
    }

    @Lazy
    @Autowired
    lateinit var self: TestService

    @Transactional
    open fun insertWithNestedRollback() {
        octaviusTemplate.execute { createNativeQuery("INSERT INTO test_spring (val) VALUES ('outer')").execute() }
        try {
            self.nestedRollback()
        } catch (_: NestedRollbackException) {
            // Only the nested method's own failure. One from taking the savepoint leaves this method too.
        }
    }

    @Transactional(propagation = Propagation.NESTED)
    open fun nestedRollback() {
        octaviusTemplate.execute { createNativeQuery("INSERT INTO test_spring (val) VALUES ('nested')").execute() }
        throw NestedRollbackException()
    }

    @Transactional
    open fun insertWithNestedCommit() {
        octaviusTemplate.execute { createNativeQuery("INSERT INTO test_spring (val) VALUES ('outer')").execute() }
        self.nestedInsert()
    }

    @Transactional(propagation = Propagation.NESTED)
    open fun nestedInsert() {
        octaviusTemplate.execute { createNativeQuery("INSERT INTO test_spring (val) VALUES ('nested')").execute() }
    }

    @Transactional
    open fun insertThenSwallowAFailedParticipant() {
        octaviusTemplate.execute { createNativeQuery("INSERT INTO test_spring (val) VALUES ('outer')").execute() }
        try {
            self.insertWithRollback()
        } catch (_: RuntimeException) {
            // Caught, but the transaction it joined is marked rollback-only all the same
        }
    }

    @Transactional
    open fun insertAroundANewTransactionThenFail() {
        octaviusTemplate.execute { createNativeQuery("INSERT INTO test_spring (val) VALUES ('outer')").execute() }
        self.insertInANewTransaction()
        octaviusTemplate.execute { createNativeQuery("INSERT INTO test_spring (val) VALUES ('resumed')").execute() }
        throw RuntimeException("Rollback")
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    open fun insertInANewTransaction() {
        octaviusTemplate.execute { createNativeQuery("INSERT INTO test_spring (val) VALUES ('inner')").execute() }
    }

    @Transactional
    open fun sessionsAroundANewTransaction(): Triple<OctaviusSessionOperations, OctaviusSessionOperations, OctaviusSessionOperations> {
        val outer = octaviusTemplate.execute { this }
        val inner = self.sessionInANewTransaction()
        return Triple(outer, inner, octaviusTemplate.execute { this })
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    open fun sessionInANewTransaction(): OctaviusSessionOperations = octaviusTemplate.execute { this }

    @Transactional
    open fun nestedAfterAFailedStatement() {
        try {
            octaviusTemplate.execute { createNativeQuery("INSERT INTO no_such_table (val) VALUES ('outer')").execute() }
        } catch (_: StatementException) {
            // Caught, so the transaction carries on - failed on the server, where a SAVEPOINT is refused
        }
        self.nestedInsert()
    }
}
