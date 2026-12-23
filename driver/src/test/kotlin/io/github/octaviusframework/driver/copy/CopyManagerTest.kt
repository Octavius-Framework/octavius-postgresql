package io.github.octaviusframework.driver.copy

import io.github.octaviusframework.driver.exception.ConstraintViolationException
import io.github.octaviusframework.driver.exception.ConstraintViolationExceptionReason
import io.github.octaviusframework.driver.exception.DataException
import io.github.octaviusframework.driver.exception.DataExceptionReason
import io.github.octaviusframework.driver.exception.InvalidOperationException
import io.github.octaviusframework.driver.exception.InvalidOperationExceptionReason
import io.github.octaviusframework.driver.exception.NetworkException
import io.github.octaviusframework.driver.session.OctaviusSession
import io.github.octaviusframework.driver.session.TransactionState
import io.github.octaviusframework.testsupport.AbstractIntegrationTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.assertFalse
import kotlin.test.fail

class CopyManagerTest : AbstractIntegrationTest() {

    private lateinit var session: OctaviusSession

    override val schema = """
        CREATE TABLE census (id INT, name TEXT);
        CREATE TABLE legio (id INT PRIMARY KEY);
        CREATE TABLE miles (id INT, legio_id INT REFERENCES legio);
    """.trimIndent()

    @BeforeEach
    fun setup() {
        session = openSession()
        session.createNativeQuery("TRUNCATE TABLE census").execute()
    }

    @AfterEach
    fun teardown() {
        if (::session.isInitialized) {
            session.close()
        }
    }

    @Test
    fun `COPY IN and COPY OUT work through streams`() {
        val copyManager = session.copy

        // 1. COPY IN
        val inputData = "1,Marcus\n2,Gaius\n3,Lucius\n"
        val inputStream = ByteArrayInputStream(inputData.toByteArray(Charsets.UTF_8))
        
        val rowsAffected = copyManager.copyIn("COPY census FROM STDIN WITH (FORMAT CSV)", inputStream)
        assertEquals(3, rowsAffected)

        // Verify data in the database
        val count = session.createNativeQuery("SELECT count(*) FROM census").fetchFieldStrict<Long>()
        assertEquals(3L, count)

        // 2. COPY OUT
        val outputStream = ByteArrayOutputStream()
        copyManager.copyOut("COPY census TO STDOUT WITH (FORMAT CSV)", outputStream)
        
        val outputData = outputStream.toString(Charsets.UTF_8.name())
        assertEquals("1,Marcus\n2,Gaius\n3,Lucius\n", outputData)
    }

    @Test
    fun `COPY IN and COPY OUT work in chunks written by hand`() {
        val copyManager = session.copy

        // 1. COPY IN manually
        val copyIn = copyManager.copyIn("COPY census FROM STDIN WITH (FORMAT CSV)")
        copyIn.writeToCopy("4,Publius\n".toByteArray(Charsets.UTF_8))
        copyIn.writeToCopy("5,Quintus\n".toByteArray(Charsets.UTF_8))
        val rowsAffected = copyIn.endCopy()
        assertEquals(2, rowsAffected)

        // 2. COPY OUT manually
        val copyOut = copyManager.copyOut("COPY census TO STDOUT WITH (FORMAT CSV)")
        val resultBytes = ByteArrayOutputStream()
        while (true) {
            val chunk = copyOut.readFromCopy() ?: break
            resultBytes.write(chunk)
        }
        
        val outputData = resultBytes.toString(Charsets.UTF_8.name())
        assertEquals("4,Publius\n5,Quintus\n", outputData)
    }

    @Test
    fun `a query is refused while a COPY is in progress`() {
        val copyIn = session.copy.copyIn("COPY census FROM STDIN WITH (FORMAT CSV)")
        copyIn.writeToCopy("6,Titus\n".toByteArray(Charsets.UTF_8))

        val error = assertFailsWith<InvalidOperationException> {
            session.createNativeQuery("SELECT 1").fetchFieldStrict<Int>()
        }
        assertEquals(InvalidOperationExceptionReason.CONNECTION_BUSY, error.reason)
        // The reason is shared with reentrant execution, so the details are what say which branch fired.
        assertTrue(error.details!!.contains("COPY operation is still in progress"))

        // The rejection must not disturb the transfer itself
        assertEquals(1, copyIn.endCopy())
        assertEquals(1L, session.createNativeQuery("SELECT count(*) FROM census").fetchFieldStrict<Long>())
    }

    @Test
    fun `a second COPY on the same session is refused`() {
        val copyIn = session.copy.copyIn("COPY census FROM STDIN WITH (FORMAT CSV)")
        try {
            val error = assertFailsWith<InvalidOperationException> {
                session.copy.copyOut("COPY census TO STDOUT WITH (FORMAT CSV)")
            }
            assertEquals(InvalidOperationExceptionReason.CONNECTION_BUSY, error.reason)
            assertTrue(error.details!!.contains("COPY operation is still in progress"))
        } finally {
            copyIn.cancelCopy()
        }
    }

    @Test
    fun `a buffer size of zero or less is refused before the COPY starts`() {
        val error = assertFailsWith<InvalidOperationException> {
            session.copy.copyIn(
                "COPY census FROM STDIN WITH (FORMAT CSV)",
                ByteArrayInputStream("8,Aulus\n".toByteArray(Charsets.UTF_8)),
                0
            )
        }
        assertEquals(InvalidOperationExceptionReason.INVALID_ARGUMENT, error.reason)

        // Rejected before the statement went out, so the session is untouched
        assertEquals(0L, session.createNativeQuery("SELECT count(*) FROM census").fetchFieldStrict<Long>())
    }

    @Test
    fun `closing a session with an unfinished COPY drops the connection`() {
        val copyIn = session.copy.copyIn("COPY census FROM STDIN WITH (FORMAT CSV)")
        copyIn.writeToCopy("7,Gnaeus\n".toByteArray(Charsets.UTF_8))

        // No endCopy(). The transfer is not ended on the caller's behalf - the connection
        // carrying it goes instead, so nothing of the copy is committed either way.
        session.close()
        assertFalse(session.isValid(1), "a connection in copy mode must not survive the close")

        session = openSession()
        val count = session.createNativeQuery("SELECT count(*) FROM census").fetchFieldStrict<Long>()
        assertEquals(0L, count)
    }

    @Test
    fun `a COPY can be what begins a transaction`() {
        // Nothing has run since auto-commit went off, so the BEGIN is still waiting - and a COPY starts on the
        // stream rather than through an ordinary statement. It has to send that BEGIN itself, or the rows would
        // land in a transaction of their own and survive the rollback.
        session.autoCommit = false
        session.copy.copyIn("COPY census FROM STDIN WITH (FORMAT CSV)", "1,Primus\n".byteInputStream())

        session.rollback()
        session.autoCommit = true
        assertEquals(0L, session.createNativeQuery("SELECT count(*) FROM census").fetchFieldStrict<Long>())
    }

    @Test
    fun `cancelling a COPY inside a transaction leaves the transaction failed`() {
        session.autoCommit = false
        session.createNativeQuery("INSERT INTO census VALUES (9, 'Sextus')").executeUpdate()
        assertEquals(TransactionState.IN_TRANSACTION, session.transactionState)

        val copyIn = session.copy.copyIn("COPY census FROM STDIN WITH (FORMAT CSV)")
        copyIn.writeToCopy("10,Decimus\n".toByteArray(Charsets.UTF_8))
        copyIn.cancelCopy()

        // Cancelling is done with an error, and an error inside a transaction block fails it. The
        // state has to say so: a COMMIT from here rolls the transaction back and reports success,
        // so a session that still believed it was IN_TRANSACTION would be believing the wrong thing
        // at exactly the moment it matters.
        assertEquals(TransactionState.FAILED, session.transactionState)

        session.rollback()
        session.autoCommit = true
        assertEquals(0L, session.createNativeQuery("SELECT count(*) FROM census").fetchFieldStrict<Long>())
    }

    @Test
    fun `a row the server rejects is reported by the next write`() {
        // A session of its own with a read timeout, so a driver that waits for a reply the server has already
        // sent fails here rather than hanging the suite.
        openSession { socketTimeout = 5 }.use { copying ->
            val pid = copying.createNativeQuery("SELECT pg_backend_pid()").fetchFieldStrict<Int>()
            val copyIn = copying.copy.copyIn("COPY census FROM STDIN WITH (FORMAT CSV)")
            copyIn.writeToCopy("x,Marcus\n".toByteArray(Charsets.UTF_8))

            // The server rejects the row as soon as it reads it, answers with an ERROR and a ReadyForQuery, and
            // drops whatever copy data comes after - so its backend is idle again while the handle is still open.
            awaitIdle(pid)

            val error = assertFailsWith<DataException> {
                repeat(3) { copyIn.writeToCopy("${it + 1},Gaius\n".toByteArray(Charsets.UTF_8)) }
            }
            assertEquals(DataExceptionReason.INVALID_FORMAT, error.reason)
            assertEquals("22P02", error.sqlState)
            assertFalse(copyIn.isActive, "the copy ended with the rejection")

            // Out of copy mode and in step with the server
            assertEquals(TransactionState.IDLE, copying.transactionState)
            assertEquals(0L, copying.createNativeQuery("SELECT count(*) FROM census").fetchFieldStrict<Long>())
        }
    }

    @Test
    fun `the stream overload stops reading once the server rejects a row`() {
        openSession { socketTimeout = 5 }.use { copying ->
            val pid = copying.createNativeQuery("SELECT pg_backend_pid()").fetchFieldStrict<Int>()
            var chunksRead = 0
            // One row per chunk, the first one bad, and a thousand more after it. Each of those waits for the server
            // to have rejected the first, so the rejection is there to be seen before another chunk goes out.
            val input = object : InputStream() {
                override fun read(): Int = throw UnsupportedOperationException("read in chunks")

                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (chunksRead > 1000) return -1
                    chunksRead++
                    if (chunksRead > 1) awaitIdle(pid)
                    val row = (if (chunksRead == 1) "x,Marcus\n" else "$chunksRead,Gaius\n").toByteArray(Charsets.UTF_8)
                    row.copyInto(b, off)
                    return row.size
                }
            }

            assertFailsWith<DataException> {
                copying.copy.copyIn("COPY census FROM STDIN WITH (FORMAT CSV)", input)
            }
            assertTrue(chunksRead <= 3, "expected the input left alone after the rejection, but $chunksRead chunks were read")
            assertEquals(TransactionState.IDLE, copying.transactionState)
        }
    }

    @Test
    fun `what the caller's stream throws ends the COPY, an Error too, and the session goes on`() {
        for (failure in listOf(IOException("the aqueduct is dry"), NotImplementedError("the road ends here"))) {
            assertSame(failure, assertFails { session.copy.copyIn("COPY census FROM STDIN WITH (FORMAT CSV)", failingInput(failure)) })
            assertSame(failure, assertFails { session.copy.copyOut(EXPORT, failingOutput { throw failure }) })
            assertEquals(0L, session.createNativeQuery("SELECT count(*) FROM census").fetchField<Long>())
        }
    }

    @Test
    fun `what the caller's stream throws survives a connection lost while the COPY is cancelled`() {
        val broken = IOException("the aqueduct is dry")

        openSession().use { lost ->
            val failure = assertFails {
                lost.copy.copyIn("COPY census FROM STDIN", failingInput(broken) { lost.octaviusConnection.stream.abortSocket() })
            }
            assertSame(broken, failure)
            assertFalse(lost.isValid(1))
        }
        openSession().use { lost ->
            val failure = assertFails {
                lost.copy.copyOut(EXPORT, failingOutput { lost.octaviusConnection.stream.abortSocket(); throw broken })
            }
            assertSame(broken, failure)
            assertFalse(lost.isValid(1))
        }
        assertEquals(2, broken.suppressed.filterIsInstance<NetworkException>().size)
    }

    /** One row, and then [failure], with [first] run ahead of it. */
    private fun failingInput(failure: Throwable, first: () -> Unit = {}) = object : InputStream() {
        private var rowRead = false

        override fun read(): Int = throw UnsupportedOperationException()

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (rowRead) {
                first()
                throw failure
            }
            rowRead = true
            val row = "1,Marcus\n".toByteArray()
            row.copyInto(b, off)
            return row.size
        }
    }

    private fun failingOutput(write: () -> Unit) = object : OutputStream() {
        override fun write(b: Int) = write()
        override fun write(b: ByteArray) = write()
    }

    private companion object {
        const val EXPORT = "COPY (SELECT generate_series(1, 100000)) TO STDOUT"
    }

    @Test
    fun `a foreign key is checked only by endCopy`() {
        val pid = session.createNativeQuery("SELECT pg_backend_pid()").fetchFieldStrict<Int>()
        val copyIn = session.copy.copyIn("COPY miles FROM STDIN WITH (FORMAT CSV)")
        copyIn.writeToCopy("1,99\n".toByteArray(Charsets.UTF_8))

        // Ample time for a rejection to arrive, were there one: the server checks foreign keys when the statement
        // ends, so it is still in the copy, and the next chunk goes through
        Thread.sleep(200)
        openSession().use { observer ->
            assertEquals("active", observer.createNativeQuery("SELECT state FROM pg_stat_activity WHERE pid = $1").fetchField<String?>(pid))
        }
        copyIn.writeToCopy("2,99\n".toByteArray(Charsets.UTF_8))

        val error = assertFailsWith<ConstraintViolationException> { copyIn.endCopy() }
        assertEquals(ConstraintViolationExceptionReason.FOREIGN_KEY_VIOLATION, error.reason)
    }

    /** Polls `pg_stat_activity` from [session] until [pid]'s backend is idle. */
    private fun awaitIdle(pid: Int) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (session.createNativeQuery("SELECT state FROM pg_stat_activity WHERE pid = $1").fetchField<String?>(pid) != "idle") {
            if (System.nanoTime() > deadline) fail("backend $pid never went idle")
            Thread.sleep(20)
        }
    }

    @Test
    fun `finishing a COPY inside a transaction leaves the transaction as it was`() {
        session.autoCommit = false
        val copyIn = session.copy.copyIn("COPY census FROM STDIN WITH (FORMAT CSV)")
        copyIn.writeToCopy("11,Servius\n".toByteArray(Charsets.UTF_8))
        assertEquals(1, copyIn.endCopy())

        assertEquals(TransactionState.IN_TRANSACTION, session.transactionState)

        session.rollback()
        session.autoCommit = true
        assertEquals(0L, session.createNativeQuery("SELECT count(*) FROM census").fetchFieldStrict<Long>())
    }

    @Test
    fun `a COPY FROM STDIN run by execute is failed rather than left waiting for data`() =
        assertCopyRefused { it.createNativeQuery("COPY census FROM STDIN").execute() }

    @Test
    fun `a COPY FROM STDIN run by executeUpdate is failed rather than left waiting for data`() =
        assertCopyRefused { it.createNativeQuery("COPY census FROM STDIN").executeUpdate() }

    @Test
    fun `a COPY FROM STDIN run by a fetch is failed rather than left waiting for data`() =
        assertCopyRefused { it.createNativeQuery("COPY census FROM STDIN").fetchRows() }

    @Test
    fun `a COPY FROM STDIN run by forEach is failed rather than left waiting for data`() =
        assertCopyRefused { it.createNativeQuery("COPY census FROM STDIN").forEachRow(fetchSize = 1) { } }

    @Test
    fun `copyOut given a COPY FROM STDIN is refused rather than left waiting for data`() =
        assertCopyRefused { it.copy.copyOut("COPY census FROM STDIN", ByteArrayOutputStream()) }

    @Test
    fun `a COPY TO STDOUT run by execute raises even with ignoreRows`() =
        assertCopyRefused { it.createNativeQuery("COPY census TO STDOUT").execute(ignoreRows = true) }

    @Test
    fun `a COPY TO STDOUT run by executeUpdate raises rather than returning a count`() =
        assertCopyRefused { it.createNativeQuery("COPY census TO STDOUT").executeUpdate() }

    @Test
    fun `a COPY TO STDOUT run by a fetch raises rather than returning no rows`() =
        assertCopyRefused { it.createNativeQuery("COPY census TO STDOUT").fetchRows() }

    @Test
    fun `a COPY TO STDOUT run by forEach raises rather than calling the block for no rows`() =
        assertCopyRefused { it.createNativeQuery("COPY census TO STDOUT").forEachRow(fetchSize = 1) { } }

    @Test
    fun `a COPY FROM STDIN refused inside a transaction leaves the transaction failed`() {
        openSession { socketTimeout = 5 }.use { running ->
            running.autoCommit = false
            running.createNativeQuery("INSERT INTO census VALUES (12, 'Appius')").executeUpdate()

            assertFailsWith<InvalidOperationException> {
                running.createNativeQuery("COPY census FROM STDIN").executeUpdate()
            }
            assertEquals(TransactionState.FAILED, running.transactionState)
            running.rollback()
        }
    }

    @Test
    fun `a chunk reaching outside its array is refused unsent, and the copy goes on`() {
        val copyIn = session.copy.copyIn("COPY census FROM STDIN WITH (FORMAT CSV)")

        val error = assertFailsWith<InvalidOperationException> { copyIn.writeToCopy(ByteArray(10), 0, 1000) }
        assertEquals(InvalidOperationExceptionReason.INVALID_ARGUMENT, error.reason)

        // From an offset alone, the rest of the array.
        copyIn.writeToCopy("--1,Marcus\n".toByteArray(), 2)
        assertEquals(1L, copyIn.endCopy())
        assertEquals("Marcus", session.createNativeQuery("SELECT name FROM census WHERE id = 1").fetchFieldStrict<String>())
    }

    /**
     * Runs [statement] on a session with a read timeout, so a driver still waiting on the server fails here rather
     * than hanging the suite, and checks it raised `UNEXPECTED_RESULT` with the session in step with the server.
     * Two rows go in first, for a COPY TO STDOUT to have data to send.
     */
    private fun assertCopyRefused(statement: (OctaviusSession) -> Unit) {
        session.createNativeQuery("INSERT INTO census VALUES (1, 'Marcus'), (2, 'Gaius')").executeUpdate()
        openSession { socketTimeout = 5 }.use { running ->
            val error = assertFailsWith<InvalidOperationException> { statement(running) }
            assertEquals(InvalidOperationExceptionReason.UNEXPECTED_RESULT, error.reason)
            assertEquals(TransactionState.IDLE, running.transactionState)
            assertEquals(42, running.createNativeQuery("SELECT 42").fetchFieldStrict<Int>())
        }
        assertEquals(2L, session.createNativeQuery("SELECT count(*) FROM census").fetchFieldStrict<Long>())
    }
}
