package io.github.octaviusframework.driver.codec

import io.github.octaviusframework.driver.exception.CodecAction
import io.github.octaviusframework.driver.exception.CodecException
import io.github.octaviusframework.driver.type.PgLsn
import io.github.octaviusframework.driver.type.PgStandardType
import io.github.octaviusframework.driver.type.geometric.*
import io.github.octaviusframework.driver.type.withPgType
import io.github.octaviusframework.testsupport.AbstractIntegrationTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.assertTimeoutPreemptively
import java.math.BigDecimal
import java.time.Duration
import kotlin.uuid.Uuid

class CodecTest : AbstractIntegrationTest() {

    @Test
    fun `the geometric types round-trip`() {
        val session = openSession()
        
        // Point
        val point = PgPoint(1.5, 2.5)
        val resPoint = session.createNativeQuery("SELECT $1 as res").fetchField<PgPoint>(point)
        assertEquals(point, resPoint)

        // Line
        val line = PgLine(1.0, 2.0, 3.0)
        val resLine = session.createNativeQuery("SELECT $1 as res").fetchField<PgLine>(line)
        assertEquals(line, resLine)

        // Lseg
        val lseg = PgLseg(PgPoint(0.0, 0.0), PgPoint(1.0, 1.0))
        val resLseg = session.createNativeQuery("SELECT $1 as res").fetchField<PgLseg>(lseg)
        assertEquals(lseg, resLseg)

        // Box
        val box = PgBox(PgPoint(2.0, 2.0), PgPoint(0.0, 0.0))
        val resBox = session.createNativeQuery("SELECT $1 as res").fetchField<PgBox>(box)
        assertEquals(box, resBox)

        // Path
        val path = PgPath(true, listOf(PgPoint(0.0, 0.0), PgPoint(1.0, 0.0), PgPoint(0.0, 1.0)))
        val resPath = session.createNativeQuery("SELECT $1 as res").fetchField<PgPath>(path)
        assertEquals(path, resPath)

        // Polygon
        val polygon = PgPolygon(listOf(PgPoint(0.0, 0.0), PgPoint(1.0, 0.0), PgPoint(0.0, 1.0)))
        val resPolygon = session.createNativeQuery("SELECT $1 as res").fetchField<PgPolygon>(polygon)
        assertEquals(polygon, resPolygon)

        // Circle
        val circle = PgCircle(PgPoint(0.0, 0.0), 5.5)
        val resCircle = session.createNativeQuery("SELECT $1 as res").fetchField<PgCircle>(circle)
        assertEquals(circle, resCircle)

        session.close()
    }

    @Test
    fun `the network types round-trip, typed by withPgType`() {
        val session = openSession()

        // Inet
        val inetVal = "192.168.1.5/24"
        val resInet = session.createNativeQuery("SELECT $1 as res").fetchField<String>(inetVal.withPgType("inet"))
        assertEquals(inetVal, resInet)

        // Inet IPv6
        val inet6Val = "2001:db8::1"
        val resInet6 = session.createNativeQuery("SELECT $1 as res").fetchField<String>("2001:db8:0:0:0:0:0:1".withPgType("inet"))
        assertEquals(inet6Val, resInet6)

        // Cidr
        val cidrVal = "192.168.1.0/24"
        val resCidr = session.createNativeQuery("SELECT $1 as res").fetchField<String>(cidrVal.withPgType("cidr"))
        assertEquals(cidrVal, resCidr)

        // MacAddr
        val macVal = "08:00:2b:01:02:03"
        val resMac = session.createNativeQuery("SELECT $1 as res").fetchField<String>(macVal.withPgType("macaddr"))
        assertEquals(macVal, resMac)

        // MacAddr8
        val mac8Val = "08:00:2b:01:02:03:04:05"
        val resMac8 = session.createNativeQuery("SELECT $1 as res").fetchField<String>(mac8Val.withPgType("macaddr8"))
        assertEquals(mac8Val, resMac8)

        session.close()
    }

    @Test
    fun `an IPv4-mapped address stays IPv6 both ways`() {
        openSession().use { session ->
            for (address in listOf("::ffff:10.0.0.1", "::ffff:10.0.0.1/100", "::ffff:a00:1/128")) {
                val stored = session.createNativeQuery("SELECT '$address'::inet::text").fetchField<String>()
                val read = session.createNativeQuery("SELECT '$address'::inet").fetchField<String>()

                assertEquals(stored, session.createNativeQuery("SELECT $1::text").fetchField<String>(read.withPgType("inet")))
                assertEquals(stored, session.createNativeQuery("SELECT $1::text").fetchField<String>(address.withPgType("inet")))
            }

            val network = session.createNativeQuery("SELECT '::ffff:10.0.0.0/104'::cidr").fetchField<String>()
            assertEquals("::ffff:10.0.0.0/104", network)
        }
    }

    @Test
    fun `an IPv6 address reads as PostgreSQL writes it`() {
        val addresses = listOf(
            "::", "::1", "1::", "::2:0", "::10.0.0.1", "::ffff:0.0.0.0", "::fffe:a00:1", "2001:db8::1", "2001:DB8::00A1",
            "2001:db8:0:1:1:1:1:1", "2001:db8:0:0:1:0:0:1", "2001:0:0:1:0:0:0:1", "0:1:2:3:4:5:6:7", "1:2:3:4:5:6:0:0",
            "1:2:3:4:5:6:7:8", "2001:db8::/32", "::/0", "::1/128"
        )
        openSession().use { session ->
            for (type in listOf("inet", "cidr")) for (address in addresses) {
                val row = session.createNativeQuery("SELECT a, format('%s', a) AS written FROM (SELECT '$address'::$type) t(a)")
                    .fetchRowStrict()
                assertEquals(row.get<String>("written"), row.get<String>("a"), "$type '$address'")
            }
        }
    }

    @Test
    fun `an inet or cidr that is not a whole address is refused before it is sent`() {
        openSession().use { session ->
            val malformed = listOf(
                "", "localhost", "10", "10.1", "10.1/16", "10.0.0.256", "10.0.0.1/", "10.0.0.1/33", "10.0.0.1/-1",
                "10.0.0.1/24/8", "::1/129", "::1/300", "[::1]", "fe80::1%1", "::zz", "1:2:3"
            )
            for (type in listOf("inet", "cidr")) for (address in malformed) {
                val ex = assertThrows<CodecException>("$type '$address'") {
                    session.createNativeQuery("SELECT $1").fetchField<String>(address.withPgType(type))
                }
                assertEquals(CodecAction.ENCODING, ex.action, address)
            }
        }
    }

    @Test
    fun `xml goes out by withPgType and reads back as text`() {
        val session = openSession()

        val xmlVal = "<liber><titulus>Commentarii de Bello Gallico</titulus></liber>"
        val resXml = session.createNativeQuery("SELECT $1 as res").fetchField<String>(xmlVal.withPgType(PgStandardType.XML))
        assertEquals(xmlVal, resXml)

        session.close()
    }

    @Test
    fun `a pg_lsn reads and writes as a PgLsn`() {
        openSession().use { session ->
            assertEquals(PgLsn.parse("A/1"), session.createNativeQuery("SELECT 'A/1'::pg_lsn").fetchField<PgLsn>())

            val high = PgLsn.parse("FFFFFFFF/1")
            assertTrue(session.createNativeQuery("SELECT $1 = 'FFFFFFFF/1'::pg_lsn").fetchField<Boolean>(high))
        }
    }

    @Test
    fun `the standard scalar types round-trip, and a numeric BigDecimal cannot hold is refused`() {
        val session = openSession()

        // Boolean
        val boolVal = true
        val resBool = session.createNativeQuery("SELECT $1 as res").fetchField<Boolean>(boolVal)
        assertEquals(boolVal, resBool)

        // Bytea (ByteArray)
        val byteaVal = byteArrayOf(0x01, 0x02, 0x03, -0x01, -0x02)
        val resBytea = session.createNativeQuery("SELECT $1 as res").fetchField<ByteArray>(byteaVal)
        kotlin.test.assertContentEquals(byteaVal, resBytea)

        // UUID
        val uuidVal = Uuid.random()
        val resUuid = session.createNativeQuery("SELECT $1 as res").fetchField<Uuid>(uuidVal)
        assertEquals(uuidVal, resUuid)

        // Int, Long, Short
        val intVal = 42
        assertEquals(intVal, session.createNativeQuery("SELECT $1 as res").fetchField<Int>(intVal))
        
        val longVal = 9999999999L
        assertEquals(longVal, session.createNativeQuery("SELECT $1 as res").fetchField<Long>(longVal))

        val shortVal: Short = 32000
        assertEquals(shortVal, session.createNativeQuery("SELECT $1 as res").fetchField<Short>(shortVal))

        // Float, Double
        val floatVal = 3.14f
        assertEquals(floatVal, session.createNativeQuery("SELECT $1 as res").fetchField<Float>(floatVal))

        val doubleVal = 2.718281828459
        assertEquals(doubleVal, session.createNativeQuery("SELECT $1 as res").fetchField<Double>(doubleVal))

        // JSON / JSONB
        val jsonVal = """{"legio": "X Equestris", "cohortes": [1, 2, 3]}"""
        val resJsonb = session.createNativeQuery("SELECT $1::jsonb as res").fetchField<String>(jsonVal.withPgType("jsonb"))
        assertEquals(jsonVal.replace(" ", ""), resJsonb.replace(" ", ""))

        // Numeric (BigDecimal)
        val numericVal = BigDecimal("123456789.987654321")
        val resNumeric = session.createNativeQuery("SELECT $1 as res").fetchField<BigDecimal>(numericVal)
        assertEquals(numericVal, resNumeric)

        // Numeric NaN and Infinity checks
        assertThrows<CodecException> {
            session.createNativeQuery("SELECT 'NaN'::numeric").fetchFieldStrict<BigDecimal>()
        }
        assertThrows<CodecException> {
            session.createNativeQuery("SELECT 'Infinity'::numeric").fetchFieldStrict<BigDecimal>()
        }
        assertThrows<CodecException> {
            session.createNativeQuery("SELECT '-Infinity'::numeric").fetchFieldStrict<BigDecimal>()
        }

        session.close()
    }

    @Test
    fun `a BigDecimal at the edge of numeric round-trips, and one past it is refused before it is sent`() {
        openSession().use { session ->
            fun roundTrip(value: BigDecimal) =
                session.createNativeQuery("SELECT $1 as res").fetchField<BigDecimal>(value)

            val widest = BigDecimal("9".repeat(131_072) + "." + "9".repeat(16_383))
            val stored = session.createNativeQuery("SELECT $1::text").fetchField<String>(widest)
            assertEquals(widest.toPlainString(), stored)
            assertEquals(widest, roundTrip(widest))

            for (past in listOf("1E+131072", "1E-16384", "999999.99E-262144", "0E-16384")) {
                val ex = assertThrows<CodecException>(past) { roundTrip(BigDecimal(past)) }
                assertEquals(CodecAction.ENCODING, ex.action, past)
            }
            assertTimeoutPreemptively(Duration.ofSeconds(10)) {
                assertThrows<CodecException> { roundTrip(BigDecimal("1E+200000000")) }
            }

            assertEquals(1, session.createNativeQuery("SELECT 1").fetchField<Int>())
        }
    }

    @Test
    fun `an untyped literal reads as text`() {
        openSession().use { session ->
            assertEquals("alea iacta est", session.createNativeQuery("SELECT 'alea iacta est'").fetchField<String>())
        }
    }
}
