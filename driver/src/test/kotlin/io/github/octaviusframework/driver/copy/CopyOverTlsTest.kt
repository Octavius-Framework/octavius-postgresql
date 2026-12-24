package io.github.octaviusframework.driver.copy

import io.github.octaviusframework.driver.exception.DataException
import io.github.octaviusframework.driver.exception.NetworkException
import io.github.octaviusframework.driver.jdbc.getOctaviusSession
import io.github.octaviusframework.driver.properties.OctaviusProperties
import io.github.octaviusframework.driver.session.OctaviusSession
import io.github.octaviusframework.driver.ssl.SslMode
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.io.InputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A COPY over TLS, where a socket says nothing has arrived until something reads from it, and its close waits for a
 * write in progress.
 */
@EnabledIfEnvironmentVariable(named = "TEST_SSL", matches = "true")
@Timeout(30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class CopyOverTlsTest {

    private fun open(): OctaviusSession = getOctaviusSession(
        "jdbc:octavius://localhost:5433/octavius_test",
        OctaviusProperties().apply {
            user = "postgres"
            password = "1234"
            sslMode = SslMode.REQUIRE
        }
    )

    /** Bounded like the tests, since the table of a COPY that hangs cannot be dropped. */
    @BeforeEach
    @Timeout(10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun createTable() = open().use {
        it.createNativeQuery("DROP TABLE IF EXISTS census; CREATE TABLE census (id INT, name TEXT)").execute()
    }

    /** Rows up to [ENOUGH] bytes of them, the first of them [first]. */
    private class Rows(private var first: String?) : InputStream() {
        var read = 0L
            private set

        override fun read(): Int = throw UnsupportedOperationException()

        override fun read(target: ByteArray, offset: Int, length: Int): Int {
            if (read >= ENOUGH) return -1
            val rows = (first ?: "") + "1\tMarcus\n".repeat(length / 20)
            first = null
            rows.toByteArray().copyInto(target, offset)
            read += rows.length
            return rows.length
        }
    }

    @Test
    fun `the stream overload stops reading once the server rejects a row`() {
        val rows = Rows(first = "x\tMarcus\n")

        open().use { assertFailsWith<DataException> { it.copy.copyIn("COPY census FROM STDIN", rows) } }

        assertTrue(rows.read < ENOUGH, "read ${rows.read} bytes")
    }

    @Test
    fun `an abort from another thread ends a COPY the server has stopped taking in`() {
        open().use { holder ->
            holder.createNativeQuery("SELECT pg_advisory_lock($HELD_KEY)").execute(ignoreRows = true)
            val copying = open()
            val heldUp = "COPY census FROM STDIN WHERE pg_advisory_lock_shared($HELD_KEY) IS NOT NULL"
            val outcome = CompletableFuture<Long>()
            thread(isDaemon = true) {
                try {
                    outcome.complete(copying.copy.copyIn(heldUp, Rows(first = null)))
                } catch (e: Throwable) {
                    outcome.completeExceptionally(e)
                }
            }
            Thread.sleep(1500) // long enough for the socket buffers to fill and the write to stop

            copying.abort()

            assertIs<NetworkException>(assertFailsWith<ExecutionException> { outcome.get(5, TimeUnit.SECONDS) }.cause)
        }
    }

    private companion object {
        const val HELD_KEY = 1_487_000_002L

        /** More than every buffer between the driver and the server takes. */
        const val ENOUGH = 64_000_000L
    }
}
