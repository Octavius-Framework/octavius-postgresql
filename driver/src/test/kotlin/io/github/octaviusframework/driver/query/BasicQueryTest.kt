package io.github.octaviusframework.driver.query

import io.github.octaviusframework.driver.converter.result.mapper.DeserializationContext
import io.github.octaviusframework.driver.converter.result.mapper.ResultConverter
import io.github.octaviusframework.driver.exception.DataException
import io.github.octaviusframework.driver.exception.DataExceptionReason
import io.github.octaviusframework.driver.exception.InvalidOperationException
import io.github.octaviusframework.driver.exception.InvalidOperationExceptionReason
import io.github.octaviusframework.driver.exception.MappingException
import io.github.octaviusframework.driver.exception.MappingExceptionReason
import io.github.octaviusframework.driver.exception.NetworkException
import io.github.octaviusframework.driver.exception.StatementException
import io.github.octaviusframework.driver.row.Row
import io.github.octaviusframework.driver.session.OctaviusSession
import io.github.octaviusframework.driver.type.PgType
import io.github.octaviusframework.testsupport.AbstractIntegrationTest
import org.junit.jupiter.api.Test
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException
import kotlin.reflect.KClass
import kotlin.reflect.KType
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

data class FetchedSenator(val id: Int, val cognomen: String)

class BasicQueryTest : AbstractIntegrationTest() {

    @Test
    fun `a fetched row maps onto a class as fetchObject maps one`() {
        openSession().use { session ->
            val sql = "SELECT 7 AS id, 'Cicero' AS cognomen"
            val row = session.createNativeQuery(sql).fetchRowStrict()
            assertEquals(session.createNativeQuery(sql).fetchObject<FetchedSenator>(), row.toObject<FetchedSenator>())
            assertEquals(FetchedSenator(7, "Cicero"), row.toObject<FetchedSenator>())
            assertEquals(mapOf("id" to 7, "cognomen" to "Cicero"), row.toObject<Map<String, Any?>>())
        }
    }

    @Test
    fun `of two columns with one name the first is read, by name, into a class and into a map`() {
        openSession().use { session ->
            val row = session.createNativeQuery("SELECT 7 AS id, 'Cicero' AS cognomen, 12 AS id").fetchRowStrict()
            assertEquals(7, row.get<Int>("id"))
            assertEquals(FetchedSenator(7, "Cicero"), row.toObject<FetchedSenator>())
            assertEquals(mapOf("id" to 7, "cognomen" to "Cicero"), row.toObject<Map<String, Any?>>())

            // A NULL in the first is its value, not a gap for the second to fill
            val absent = session.createNativeQuery("SELECT NULL::int4 AS id, 12 AS id").fetchRowStrict()
            assertEquals(null, absent.get<Int?>("id"))
            assertEquals(mapOf<String, Any?>("id" to null), absent.toObject<Map<String, Any?>>())
        }
    }

    @Test
    fun `a row is a map only under a key a column name fits`() {
        openSession().use { session ->
            val row = session.createNativeQuery("SELECT 7 AS id, 'Cicero' AS cognomen").fetchRowStrict()

            assertEquals<Map<*, *>>(mapOf("id" to 7, "cognomen" to "Cicero"), row.toObject<Map<Any, Any?>>())
            assertEquals<Map<*, *>>(mapOf("id" to 7, "cognomen" to "Cicero"), row.toObject<Map<*, *>>())

            val e = assertFailsWith<MappingException> { row.toObject<Map<Int, Any?>>() }
            assertEquals(MappingExceptionReason.CONVERSION_ERROR, e.reason)
            assertTrue(e.details.contains("not kotlin.Int"), e.details)
        }
    }

    @Test
    fun test() {
        val session = openSession()

        val result = session.createNativeQuery("SELECT 1, 'Roma', 4.5::float8").fetchRows()
        val row = result.first()
        assertEquals(1, row.get(0))
        assertEquals("Roma", row.get(1))
        assertEquals(4.5, row.get(2))

        val result2 = session.createNativeQuery("SELECT $1 as legion, $2 as tribute, $1 as legion_again")
            .fetchRowStrict(1, 2.4f)
        assertEquals(1, result2.get(0))
        assertEquals(2.4f, result2.get(1))
        assertEquals(1, result2.get(2))
        session.close()
    }

    @Test
    fun `fetchRowStrict over many rows stops at the second and leaves the connection usable`() {
        val session = openSession()

        // A thousand legionaries. Thanks to maxRows=2 and PortalSuspended, it should fetch exactly 2 rows
        // and throw InvalidOperationException without loading all 1000 rows into memory.
        val exception = assertFailsWith<InvalidOperationException> {
            session.createNativeQuery("SELECT generate_series(1, 1000) AS legionary").fetchRowStrict()
        }

        assertEquals(InvalidOperationExceptionReason.INCORRECT_RESULT_SIZE, exception.reason)

        // Make sure the connection is in a healthy state and can execute subsequent queries
        val subsequentResult = session.createNativeQuery("SELECT 42").fetchRowStrict().get<Int>(0)
        assertEquals(42, subsequentResult)
        session.close()
    }

    @Test
    fun `forEachRow and forEachField walk the result in batches, positional and named alike`() {
        val session = openSession()

        // NativeQuery forEachRow
        var sum = 0
        var count = 0
        session.createNativeQuery("SELECT cohort FROM generate_series(1, 10) AS cohort").forEachRow(fetchSize = 3) {
            sum += it.get<Int>(0)
            count++
        }
        assertEquals(10, count)
        assertEquals(55, sum)

        // NativeQuery forEachField
        var sumField = 0
        var countField = 0
        session.createNativeQuery("SELECT cohort * $1 FROM generate_series(1, 10) AS cohort").forEachField<Int>(2, fetchSize = 4) {
            sumField += it
            countField++
        }
        assertEquals(10, countField)
        assertEquals(110, sumField)

        // NamedParameterQuery forEachField
        var sumNamedField = 0
        var countNamedField = 0
        session.createNamedQuery("SELECT cohort * @mult FROM generate_series(1, 10) AS cohort").forEachField<Int>("mult" to 3, fetchSize = 5) {
            sumNamedField += it
            countNamedField++
        }
        assertEquals(10, countNamedField)
        assertEquals(165, sumNamedField)
        session.close()
    }

    @Test
    fun `a negative fetch size is refused, and zero reads the whole result in one batch`() {
        val session = openSession()

        val e = assertFailsWith<InvalidOperationException> {
            session.createNativeQuery("SELECT cohort FROM generate_series(1, 10) AS cohort").forEachRow(fetchSize = -1) { }
        }
        assertEquals(InvalidOperationExceptionReason.INVALID_ARGUMENT, e.reason)

        // Zero is not a rejected batch size but Execute's own "no limit": one batch carrying the
        // whole result, which still arrives row by row.
        var seen = 0
        session.createNativeQuery("SELECT cohort FROM generate_series(1, 10) AS cohort").forEachRow(fetchSize = 0) { seen++ }
        assertEquals(10, seen)

        // The refused call never reached the connection, so the session is still usable afterwards.
        assertEquals(10, session.createNativeQuery("SELECT cohort FROM generate_series(1, 10) AS cohort").fetchRows().size)
        session.close()
    }

    @Test
    fun `an exception from a streaming block comes back as itself, and the session goes on`() {
        openSession().use { session ->
            // The block's own failure, a write that broke off, not a mapping one: a handler waiting for an
            // IOException has to get one.
            val broken = IOException("the aqueduct is dry")
            val failure = assertFailsWith<IOException> {
                session.createNativeQuery("SELECT cohort FROM generate_series(1, 10) AS cohort")
                    .forEachRow(fetchSize = 3) { throw broken }
            }

            assertSame(broken, failure)
            assertEquals(10, session.createNativeQuery("SELECT count(*)::int4 FROM generate_series(1, 10)").fetchField<Int>())
        }
    }

    @Test
    fun `an exception from a streaming block wins over an error the server sends after it`() {
        openSession().use { session ->
            val broken = IOException("the aqueduct is dry")
            // As with a cancellation below: the third row divides by zero while the result is drained.
            val failure = assertFailsWith<IOException> {
                session.createNativeQuery("SELECT 1 / (3 - cohort) FROM generate_series(1, 5) AS cohort")
                    .forEachRow(fetchSize = 0) { throw broken }
            }

            assertSame(broken, failure)
        }
    }

    @Test
    fun `an Error from a streaming block comes back as itself, and what follows reads its own result`() {
        openSession().use { session ->
            val failure = assertFailsWith<NotImplementedError> {
                session.createNativeQuery("SELECT cohort FROM generate_series(1, $1) AS cohort")
                    .forEachRow(MORE_ROWS_THAN_ARRIVE_AT_ONCE, fetchSize = 0) { TODO("the road ends here") }
            }

            assertEquals("An operation is not implemented: the road ends here", failure.message)
            assertStatementsReadTheirOwnResults(session)
        }
    }

    @Test
    fun `an Error from a converter comes back as itself, and what follows reads its own result`() {
        openSession().use { session ->
            assertFailsWith<NotImplementedError> {
                session.createNativeQuery("SELECT cohort FROM generate_series(1, $1) AS cohort")
                    .registerResultConverter(MilestoneConverter { TODO("the road ends here") })
                    .fetchFields<Milestone>(MORE_ROWS_THAN_ARRIVE_AT_ONCE)
            }

            assertStatementsReadTheirOwnResults(session)
        }
    }

    @Test
    fun `an exception from a streaming block survives a connection lost while the result is drained`() {
        openSession().use { session ->
            val broken = IOException("the aqueduct is dry")
            val failure = assertFailsWith<IOException> {
                session.createNativeQuery("SELECT cohort FROM generate_series(1, 10) AS cohort").forEachRow(fetchSize = 3) {
                    session.octaviusConnection.stream.abortSocket()
                    throw broken
                }
            }

            assertSame(broken, failure)
            assertIs<NetworkException>(failure.suppressed.single())
            assertFalse(session.isValid(1))
        }
    }

    @Test
    fun `an exception of the driver's from a streaming block wins over an error the server sends after it as well`() {
        openSession().use { session ->
            val broken = assertFailsWith<InvalidOperationException> { session.commit() }
            val failure = assertFailsWith<InvalidOperationException> {
                session.createNativeQuery("SELECT 1 / (3 - cohort) FROM generate_series(1, 5) AS cohort")
                    .forEachRow(fetchSize = 0) { throw broken }
            }

            assertSame(broken, failure)
            assertDividedByZero(failure.suppressed.single())
        }
    }

    @Test
    fun `a row that cannot be mapped wins over an error the server sends after it`() {
        openSession().use { session ->
            val broken = IOException("the aqueduct is dry")
            fun milestones() = session.createNativeQuery("SELECT 1 / (3 - cohort) FROM generate_series(1, 5) AS cohort")
                .registerResultConverter(MilestoneConverter { throw broken })

            val failures = listOf(
                assertFailsWith<MappingException> { milestones().fetchFields<Milestone>() },
                assertFailsWith<MappingException> { milestones().forEachField<Milestone>(fetchSize = 0) { } }
            )
            for (failure in failures) {
                assertSame(broken, failure.cause)
                assertDividedByZero(failure.suppressed.single())
            }
        }
    }

    @Test
    fun `what a converter throws survives a connection lost while the result is drained`() {
        val broken = IOException("the aqueduct is dry")
        val unfinished = NotImplementedError("the road ends here")
        for (thrown in listOf(broken, unfinished)) {
            openSession().use { session ->
                val converter = MilestoneConverter {
                    session.octaviusConnection.stream.abortSocket()
                    throw thrown
                }
                val failure = assertFails {
                    session.createNativeQuery("SELECT cohort FROM generate_series(1, $1) AS cohort")
                        .registerResultConverter(converter)
                        .fetchFields<Milestone>(MORE_ROWS_THAN_ARRIVE_AT_ONCE)
                }

                assertSame(thrown, if (thrown is Error) failure else assertIs<MappingException>(failure).cause)
                assertIs<NetworkException>(failure.suppressed.single())
            }
        }
    }

    /** Slow ones, so that an answer left over from the statement before is all there is to read at first. */
    private fun assertStatementsReadTheirOwnResults(session: OctaviusSession) {
        val answers = (1..3).map { n ->
            runCatching { session.createNativeQuery("SELECT $1 FROM pg_sleep(0.1)").fetchField<Int>(n) }
        }
        assertEquals((1..3).map { Result.success(it) }, answers)
    }

    private class Milestone

    private fun assertDividedByZero(error: Throwable) =
        assertEquals(DataExceptionReason.DIVISION_BY_ZERO, assertIs<DataException>(error).reason)

    private class MilestoneConverter(private val build: () -> Milestone) : ResultConverter<Int, Milestone> {
        override val supportedSourceClass = Int::class

        override fun canConvert(
            sourceClass: KClass<*>, expectedType: KType, sourceType: PgType, context: DeserializationContext
        ) = expectedType.classifier == Milestone::class

        override fun convert(
            source: Int, expectedType: KType, sourceType: PgType, context: DeserializationContext
        ): Milestone = build()
    }

    private companion object {
        const val MORE_ROWS_THAN_ARRIVE_AT_ONCE = 400_000
    }

    @Test
    fun `a cancellation from a streaming block comes back as itself, and the session goes on`() {
        openSession().use { session ->
            val cancelled = CancellationException("the legion was recalled")
            val failure = assertFailsWith<CancellationException> {
                session.createNativeQuery("SELECT cohort FROM generate_series(1, 10) AS cohort")
                    .forEachRow(fetchSize = 3) { throw cancelled }
            }

            assertSame(cancelled, failure)
            assertEquals(10, session.createNativeQuery("SELECT count(*)::int4 FROM generate_series(1, 10)").fetchField<Int>())
        }
    }

    @Test
    fun `an interrupt from a streaming block comes back as itself, and the session goes on`() {
        openSession().use { session ->
            val interrupted = InterruptedException("the legion was recalled")
            val failure = assertFailsWith<InterruptedException> {
                session.createNativeQuery("SELECT cohort FROM generate_series(1, 10) AS cohort")
                    .forEachRow(fetchSize = 3) { throw interrupted }
            }

            assertSame(interrupted, failure)
            assertEquals(10, session.createNativeQuery("SELECT count(*)::int4 FROM generate_series(1, 10)").fetchField<Int>())
        }
    }

    @Test
    fun `a cancellation from a streaming block wins over an error the server sends after it`() {
        openSession().use { session ->
            val cancelled = CancellationException("the legion was recalled")
            // The first two rows go out before the third divides by zero, all in the one batch fetchSize 0 asks
            // for, so the error is read while the result is drained after the block threw.
            val failure = assertFailsWith<CancellationException> {
                session.createNativeQuery("SELECT 1 / (3 - cohort) FROM generate_series(1, 5) AS cohort")
                    .forEachRow(fetchSize = 0) { throw cancelled }
            }

            assertSame(cancelled, failure)
        }
    }

    @Test
    fun `a row too large for the cached buffer, between two that fit, leaves every row as it was read`() {
        // Rows up to maxCachedRowSize are read into one buffer the connection reuses, and a larger one into an
        // array of its own. The default limit is 64 KiB, so the second branch takes a lower one to reach: at 1 KiB
        // the second row (8008 bytes) goes over it, and the others (28 bytes) share the buffer, each overwriting
        // the one before. Every row repeats a letter of its own, so a row read from another's bytes shows it.
        val sql = """
            SELECT repeat(chr(64 + i), n) AS roll, convert_to(repeat(chr(64 + i), n), 'UTF8') AS tablet
            FROM (VALUES (1, 10), (2, 4000), (3, 10), (4, 10)) AS legions(i, n)
        """.trimIndent()
        val expected = listOf('A' to 10, 'B' to 4000, 'C' to 10, 'D' to 10)

        openSession { maxCachedRowSize = 1024 }.use { session ->
            val whole = session.createNativeQuery(sql).fetchRows()
            val streamed = mutableListOf<Row>()
            session.createNativeQuery(sql).forEachRow(fetchSize = 1) { streamed += it }

            for (rows in listOf(whole, streamed)) {
                assertEquals(expected, rows.map { it.get<String>("roll").let { roll -> roll.first() to roll.length } })
                for ((row, pair) in rows.zip(expected)) {
                    val (letter, length) = pair
                    assertEquals(letter.toString().repeat(length), row.get<String>("roll"))
                    assertEquals(letter.toString().repeat(length), row.get<ByteArray>("tablet").decodeToString())
                }
            }
        }
    }

    @Test
    fun `a statement with more parameters than the protocol counts is refused unsent, and the session goes on`() {
        // With a read timeout, so a session left out of step with the server fails here rather than hanging.
        openSession { socketTimeout = 5 }.use { session ->
            val count = 65536
            val sql = (1..count).joinToString(", ", prefix = "SELECT ") { "\$$it" }

            val e = assertFailsWith<InvalidOperationException> {
                session.createNativeQuery(sql).fetchRows(*arrayOfNulls<Any?>(count))
            }
            assertEquals(InvalidOperationExceptionReason.INVALID_ARGUMENT, e.reason)
            assertEquals(42, session.createNativeQuery("SELECT 42").fetchFieldStrict<Int>())
        }
    }
}
