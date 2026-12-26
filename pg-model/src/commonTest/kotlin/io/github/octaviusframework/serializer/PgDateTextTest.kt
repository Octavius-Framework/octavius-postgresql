package io.github.octaviusframework.serializer

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The mapping every case here asserts was read off a running PostgreSQL 18 rather than worked out: a date
 * written through the driver in binary and rendered back with `::text`, which puts no parser in between.
 */
class PgDateTextTest {

    private fun bothWays(iso: String, pg: String) {
        assertEquals(pg, PgDateText.fromIso(iso), "$iso should be written as $pg")
        assertEquals(iso, PgDateText.toIso(pg), "$pg should be read back as $iso")
    }

    @Test
    fun `a year is written with no sign past four digits, and before year one as BC`() {
        bothWays("0001-01-01", "0001-01-01")
        bothWays("9999-12-31", "9999-12-31")
        bothWays("+10000-01-02", "10000-01-02")
        // ISO counts through a year zero and PostgreSQL does not, which is the whole off-by-one.
        bothWays("0000-01-02", "0001-01-02 BC")
        bothWays("-0001-01-02", "0002-01-02 BC")
        // The two ends of what a `date` reaches.
        bothWays("+5874897-12-31", "5874897-12-31")
        bothWays("-4712-01-01", "4713-01-01 BC")
    }

    @Test
    fun `a time, its fraction and an offset ride along untouched, and BC goes last`() {
        bothWays("+10000-01-02T03:04:05", "10000-01-02T03:04:05")
        bothWays("-0001-01-02T03:04:05", "0002-01-02T03:04:05 BC")
        bothWays("-0001-12-31T23:59:59.999999999Z", "0002-12-31T23:59:59.999999999Z BC")
        bothWays("+100000-01-01T00:00:00Z", "100000-01-01T00:00:00Z")
    }

    @Test
    fun `reading takes ISO as well, and the era in lower case`() {
        // As a payload built in SQL may spell it. Only writing is opinionated.
        for (iso in listOf("+10000-01-02", "-0001-01-02", "2024-03-15")) assertEquals(iso, PgDateText.toIso(iso))
        assertEquals("0000-01-02", PgDateText.toIso("0001-01-02 bc"))
    }

    @Test
    fun `text with no leading year is handed back unchanged`() {
        assertEquals("infinity", PgDateText.fromIso("infinity"))
        assertEquals("infinity", PgDateText.toIso("infinity"))
        assertEquals("", PgDateText.fromIso(""))
        assertEquals("", PgDateText.toIso(""))
    }
}
