package io.github.octaviusframework.driver.type

import io.github.octaviusframework.driver.type.datetime.PgInterval
import io.github.octaviusframework.driver.type.datetime.toDateTimePeriod
import io.github.octaviusframework.driver.type.datetime.toDurationApproximate
import io.github.octaviusframework.driver.type.datetime.toDurationExact
import io.github.octaviusframework.driver.type.datetime.toPgInterval
import io.github.octaviusframework.driver.type.datetime.toPgIntervalApproximate
import io.github.octaviusframework.driver.type.datetime.toPgIntervalExact
import io.github.octaviusframework.testsupport.AbstractIntegrationTest
import kotlinx.datetime.DateTimePeriod
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration

class PgIntervalTest : AbstractIntegrationTest() {

    @Test
    fun `an interval, finite or not, reads as SQL writes it and goes out the same`() {
        val written = mapOf(
            // 14 months, 15 days and an hour and a half second in microseconds
            "1 year 2 months 15 days 01:00:00.5" to PgInterval.Finite(time = 3_600_500_000L, days = 15, months = 14),
            "infinity" to PgInterval.Infinity,
            "-infinity" to PgInterval.MinusInfinity
        )
        openSession().use { session ->
            for ((sql, interval) in written) {
                assertEquals(interval, session.createNativeQuery("SELECT '$sql'::interval").fetchFieldStrict<PgInterval>())
                assertTrue(session.createNativeQuery("SELECT $1 = '$sql'::interval").fetchFieldStrict<Boolean>(interval), sql)
            }
        }
    }

    private fun roundTrip(interval: PgInterval): PgInterval =
        openSession().use { it.createNativeQuery("SELECT $1").fetchFieldStrict<PgInterval>(interval) }

    @Test
    fun `a DateTimePeriod and a Duration round-trip through an interval, negative ones as well`() {
        val term = DateTimePeriod(years = 2, months = 3, days = 10, hours = 14, minutes = 30, seconds = 15, nanoseconds = 500_000_000)
        val exile = DateTimePeriod(years = -1, months = -5, days = -10, hours = -2, minutes = -30)
        for (period in listOf(term, exile)) assertEquals(period, roundTrip(period.toPgInterval()).toDateTimePeriod())

        for (duration in listOf("PT45H30M15.123S", "-PT15H30M").map(Duration::parseIsoString)) {
            assertEquals(duration, roundTrip(duration.toPgIntervalExact()).toDurationExact())
        }

        // 35 days, which goes over a month
        val siege = Duration.parseIsoString("PT840H")
        assertEquals(siege, roundTrip(siege.toPgIntervalApproximate()).toDurationApproximate())
    }
}
