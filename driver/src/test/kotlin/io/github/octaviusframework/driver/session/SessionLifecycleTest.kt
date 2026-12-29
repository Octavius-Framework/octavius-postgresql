package io.github.octaviusframework.driver.session

import io.github.octaviusframework.driver.exception.NetworkException
import io.github.octaviusframework.driver.exception.NetworkExceptionReason
import io.github.octaviusframework.driver.exception.ExecutionAbortedException
import io.github.octaviusframework.testsupport.AbstractIntegrationTest
import io.github.oshai.kotlinlogging.KotlinLogging
import org.junit.jupiter.api.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class SessionLifecycleTest : AbstractIntegrationTest() {

    companion object {
        private val logger = KotlinLogging.logger {}
    }

    @Test
    fun `should cancel long running query`() {
        val session = openSession()

        val executor = Executors.newSingleThreadExecutor()
        executor.submit {
            Thread.sleep(100) // wait for query to start
            session.cancelQuery()
        }

        val exception = assertFailsWith<ExecutionAbortedException> {
            session.createNativeQuery("SELECT pg_sleep(2)").fetchRowStrict()
        }
        
        // 57014 is query_canceled
        assertEquals("57014", exception.sqlState)
        logger.error(exception) { "" }
        // Session should be usable after query cancellation
        val result = session.createNativeQuery("SELECT 1").fetchRowStrict().get<Int>(0)
        assertEquals(1, result)

        session.close()
        executor.shutdown()
    }

    @Test
    fun `should time out on the socket, and say the stream broke on every call after it`() {
        openSession { socketTimeout = 1 }.use { session ->
            val query = session.createNativeQuery("SELECT $1 FROM pg_sleep(CASE WHEN $1 = 'late' THEN 1.4 ELSE 0 END)")
            // Waits for the lock behind the query that times out, and would be the first to read its answer.
            val waiting = CompletableFuture.supplyAsync {
                Thread.sleep(300)
                runCatching { session.createNativeQuery("SELECT 'waiting'").fetchField<String>() }
            }

            val timedOut = assertFailsWith<NetworkException> { query.fetchField<String>("late") }
            assertEquals(NetworkExceptionReason.CONNECTION_TIMEOUT, timedOut.reason)

            val calls = mapOf<String, () -> Any?>(
                "a query waiting its turn" to { waiting.get().getOrThrow() },
                "the same query again" to { query.fetchField<String>("next") },
                "a new query" to { session.createNativeQuery("SELECT 'new'").fetchField<String>() },
                "a COPY" to { session.copy.copyOut("COPY (SELECT 1) TO STDOUT") },
            )
            for ((what, call) in calls) {
                val broken = assertFailsWith<NetworkException>(what) { call() }
                assertEquals(NetworkExceptionReason.CONNECTION_ERROR, broken.reason, what)
            }
        }
    }

    @Test
    fun `should abort session`() {
        val session = openSession()

        val executor = Executors.newSingleThreadExecutor()
        executor.submit {
            Thread.sleep(100)
            session.abort()
        }

        val exception = assertFailsWith<NetworkException> {
            session.createNativeQuery("SELECT pg_sleep(2)").fetchRowStrict()
        }

        // Following queries should fail with CONNECTION_CLOSED since the stream is broken/aborted
        val nextException = assertFailsWith<NetworkException> {
            session.createNativeQuery("SELECT 1").fetchRowStrict()
        }

        assertEquals(NetworkExceptionReason.CONNECTION_CLOSED, nextException.reason)

        executor.shutdown()
    }
}
