package io.github.octaviusframework.driver.codec

import io.github.octaviusframework.driver.exception.DataException
import io.github.octaviusframework.driver.exception.DataExceptionReason
import io.github.octaviusframework.driver.exception.InvalidOperationException
import io.github.octaviusframework.driver.exception.InvalidOperationExceptionReason
import io.github.octaviusframework.driver.io.PgByteWriter
import io.github.octaviusframework.testsupport.AbstractIntegrationTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.reflect.KClass

/** A round shield, which is all a `circle` has to be to this test. */
data class Clipeus(val info: String)

class ClipeusCodec : TypeCodec<Clipeus> {
    override val pgTypeName: String = "circle"
    override val oid: Int? = null // Explicitly null
    override val kotlinClass: KClass<Clipeus> = Clipeus::class
    override val isDefaultForKotlinType: Boolean = true

    override fun fromBinary(data: ByteArray, offset: Int, length: Int) = Clipeus("umbo")

    // Every shield goes out as the unit circle: what the tests write one for is the type it is declared as
    override fun toBinary(value: Clipeus, writer: PgByteWriter) {
        writer.writeDouble(0.0)
        writer.writeDouble(0.0)
        writer.writeDouble(1.0)
    }
}

class CodecRegistrationTest : AbstractIntegrationTest() {

    @Test
    fun `should register codec without oid by resolving it from database`() {
        val session = openSession()
        
        val codec = ClipeusCodec()
        session.typeManager.registerCodec(codec)
        
        val oid = session.typeManager.resolveOid("circle")
        
        val retrievedCodec = session.typeManager.codecs.getCodecByOid<Clipeus>(oid)
        
        assertNotNull(retrievedCodec, "Codec should be registered and retrievable by resolved OID")
        assertEquals(Clipeus::class, retrievedCodec?.kotlinClass)

        // Verify that the codec is used during query execution
        val row = session.createNativeQuery("SELECT '<(1,2),3>'::circle as shield").fetchRowStrict()
        val result = row.get<Clipeus>("shield")
        
        assertNotNull(result)
        assertEquals("umbo", result.info)

        session.close()
    }

    @Test
    fun `a value of a codec registered by type name is declared as that type, in a list too`() {
        openSession().use { session ->
            session.typeManager.registerCodec(ClipeusCodec())

            fun declared(value: Any): String =
                session.createNativeQuery("SELECT pg_typeof($1)::text").fetchRowStrict(value).get(0)

            assertEquals("circle", declared(Clipeus("umbo")))
            assertEquals("circle[]", declared(listOf(Clipeus("umbo"), Clipeus("umbo"))))
        }
    }

    sealed interface Arma
    sealed class Scutum : Arma
    data class Parma(val info: String) : Scutum()

    @Test
    fun `a codec for a sealed class is the default for every class below it, two levels down too`() {
        openSession().use { session ->
            session.typeManager.registerCodec(object : TypeCodec<Arma> {
                override val pgTypeName = "circle"
                override val oid: Int? = null
                override val kotlinClass = Arma::class
                override val isDefaultForKotlinType = true
                override fun fromBinary(data: ByteArray, offset: Int, length: Int): Arma = Parma("umbo")
                override fun toBinary(value: Arma, writer: PgByteWriter) {
                    writer.writeDouble(0.0)
                    writer.writeDouble(0.0)
                    writer.writeDouble(1.0)
                }
            })

            val declared: String = session.createNativeQuery("SELECT pg_typeof($1)::text")
                .fetchRowStrict(Parma("umbo")).get(0)

            assertEquals("circle", declared)
        }
    }

    @Test
    fun `a codec writing too few bytes is INVALID_FORMAT like one writing too many, and the session goes on`() {
        openSession().use { session ->
            for ((bytes, sqlState) in mapOf(16 to "08P01", 32 to "22P03")) {
                session.typeManager.registerCodec(object : TypeCodec<Clipeus> by ClipeusCodec() {
                    override fun toBinary(value: Clipeus, writer: PgByteWriter) = repeat(bytes) { writer.writeByte(0) }
                })
                val e = assertThrows<DataException>("$bytes bytes") {
                    session.createNativeQuery("SELECT $1::text").fetchRows(Clipeus("umbo"))
                }
                assertEquals(DataExceptionReason.INVALID_FORMAT, e.reason)
                assertEquals(sqlState, e.sqlState)
                assertEquals(1, session.createNativeQuery("SELECT 1").fetchFieldStrict<Int>(), "after $bytes bytes")
            }
        }
    }

    @Test
    fun `a codec declaring OID 0 is refused, and nothing is bound to 0`() {
        openSession().use { session ->
            val boundToNothing = object : TypeCodec<Clipeus> by ClipeusCodec() {
                override val oid: Int? = 0
            }

            val e = assertThrows<InvalidOperationException> { session.typeManager.registerCodec(boundToNothing) }
            assertEquals(InvalidOperationExceptionReason.INVALID_ARGUMENT, e.reason)
            assertNull(session.typeManager.codecs.getCodecByOid<Clipeus>(0))
        }
    }
}
