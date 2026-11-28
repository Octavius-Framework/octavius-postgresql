package io.github.octaviusframework.driver.type

import io.github.octaviusframework.driver.exception.CodecException
import io.github.octaviusframework.testsupport.AbstractIntegrationTest
import io.github.octaviusframework.type.datetime.DISTANT_FUTURE
import io.github.octaviusframework.type.datetime.DISTANT_PAST
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.datetime.toKotlinLocalDate
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Instant

class DateTimeTest : AbstractIntegrationTest() {

    @Test
    fun `DISTANT_FUTURE and DISTANT_PAST of every date type round-trip through infinity`() {
        val session = openSession()

        // 1. Test LocalDate mapping
        val dateResult = session.createNativeQuery("SELECT $1 as sine_fine, $2 as ante_urbem")
            .fetchRowStrict(LocalDate.DISTANT_FUTURE, LocalDate.DISTANT_PAST)
        assertEquals(LocalDate.DISTANT_FUTURE, dateResult.get(0))
        assertEquals(LocalDate.DISTANT_PAST, dateResult.get(1))

        // 2. Test LocalDateTime mapping
        val dateTimeResult = session.createNativeQuery("SELECT $1 as sine_fine, $2 as ante_urbem")
            .fetchRowStrict(LocalDateTime.DISTANT_FUTURE, LocalDateTime.DISTANT_PAST)
        assertEquals(LocalDateTime.DISTANT_FUTURE, dateTimeResult.get(0))
        assertEquals(LocalDateTime.DISTANT_PAST, dateTimeResult.get(1))

        // 3. Test Instant (timestamptz) mapping
        val instantResult = session.createNativeQuery("SELECT $1 as sine_fine, $2 as ante_urbem")
            .fetchRowStrict(Instant.DISTANT_FUTURE, Instant.DISTANT_PAST)
        assertEquals(Instant.DISTANT_FUTURE, instantResult.get(0))
        assertEquals(Instant.DISTANT_PAST, instantResult.get(1))
        session.close()
    }

    @Test
    fun `the last moment PostgreSQL keeps reads and writes as itself`() {
        val session = openSession()
        session.createNativeQuery("SET TimeZone = 'UTC'").execute()

        // Past 294247 AD, where microseconds counted from 1970 no longer fit in a Long.
        val idusLast = LocalDateTime(294276, 12, 31, 23, 59, 59, 999_999_000)
        val instant = idusLast.toInstant(TimeZone.UTC)

        val read = session.createNativeQuery(
            "SELECT '294276-12-31 23:59:59.999999+00'::timestamptz, '294276-12-31 23:59:59.999999'::timestamp"
        ).fetchRowStrict()
        assertEquals(instant, read.get(0))
        assertEquals(idusLast, read.get(1))

        val written = session.createNativeQuery("SELECT $1::text, $2::text").fetchRowStrict(instant, idusLast)
        assertEquals("294276-12-31 23:59:59.999999+00", written.get(0))
        assertEquals("294276-12-31 23:59:59.999999", written.get(1))
        session.close()
    }

    @Test
    fun `a date on the day count PostgreSQL reserves for infinity is refused`() {
        val session = openSession()

        val pgEpochDays = 10957L

        // Date that mathematically converts to Int.MAX_VALUE when mapping to Postgres
        val badFutureDays = Int.MAX_VALUE.toLong() + pgEpochDays
        val badFutureDate = java.time.LocalDate.ofEpochDay(badFutureDays).toKotlinLocalDate()

        val exFuture = assertFailsWith<CodecException> {
            session.createNativeQuery("SELECT $1").fetchRow(badFutureDate)
        }
        assertEquals(true, exFuture.cause?.message?.contains("overlaps with PostgreSQL infinity representation"))

        // Date that mathematically converts to Int.MIN_VALUE when mapping to Postgres
        val badPastDays = Int.MIN_VALUE.toLong() + pgEpochDays
        val badPastDate = java.time.LocalDate.ofEpochDay(badPastDays).toKotlinLocalDate()

        val exPast = assertFailsWith<CodecException> {
            session.createNativeQuery("SELECT $1").fetchRow(badPastDate)
        }
        assertEquals(true, exPast.cause?.message?.contains("overlaps with PostgreSQL infinity representation"))
        session.close()
    }
}
