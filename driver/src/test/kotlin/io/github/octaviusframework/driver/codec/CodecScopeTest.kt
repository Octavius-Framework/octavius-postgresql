package io.github.octaviusframework.driver.codec

import io.github.octaviusframework.driver.container.PgComposite
import io.github.octaviusframework.driver.container.PgContainer
import io.github.octaviusframework.driver.exception.CodecException
import io.github.octaviusframework.driver.exception.InvalidOperationException
import io.github.octaviusframework.driver.exception.InvalidOperationExceptionReason
import io.github.octaviusframework.driver.io.PgByteWriter
import io.github.octaviusframework.driver.io.getIntBE
import io.github.octaviusframework.driver.registry.CodecScope
import io.github.octaviusframework.driver.registry.GlobalCatalogStore
import io.github.octaviusframework.testsupport.AbstractIntegrationTest
import io.github.octaviusframework.testsupport.TestDatabase
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame

/** A chest of whatever values, each with the OID of its type. */
class Cista(override val containerOid: Int, val oids: List<Int>, val values: List<Any?>) : PgContainer

/** Reads and writes a composite by hand: the number of fields, then the OID, the length and the bytes of each. */
class CistaCodec(private val scope: CodecScope, override val pgTypeName: String = "cista") : TypeCodec<Cista> {
    override val pgSchema = "public"
    override val kotlinClass = Cista::class

    override fun fromBinary(data: ByteArray, offset: Int, length: Int): Cista {
        var position = offset
        val count = data.getIntBE(position); position += 4
        val oids = ArrayList<Int>(count)
        val values = ArrayList<Any?>(count)
        repeat(count) {
            val oid = data.getIntBE(position); position += 4
            val size = data.getIntBE(position); position += 4
            oids += oid
            values += if (size == -1) null else scope.decode(oid, data, position, size).also { position += size }
        }
        return Cista(scope.codecs.getOidForCodec(this)!!, oids, values)
    }

    override fun toBinary(value: Cista, writer: PgByteWriter) {
        writer.writeInt(value.values.size)
        for ((oid, field) in value.oids.zip(value.values)) {
            writer.writeInt(oid)
            if (field == null) {
                writer.writeInt(-1)
            } else {
                val length = writer.reserveLengthInt()
                scope.encode(oid, field, writer)
                writer.fillLengthInt(length)
            }
        }
    }
}

/**
 * A codec registered with a [CodecScope], for a type whose bytes hold values of other types. A composite with a codec
 * of its own stands in for a type from an extension.
 */
class CodecScopeTest : AbstractIntegrationTest() {

    override val schema = """
        CREATE TYPE phalera AS (nomen text);
        CREATE TYPE cista AS (id int, phalera phalera, clipeus circle);
        CREATE TYPE arca AS (id int);
    """.trimIndent()

    /** What one test registers would otherwise be there for the next. */
    @BeforeEach
    fun forgetRegistrations() = GlobalCatalogStore.removeCatalog(TestDatabase.URL)

    @Test
    fun `a container with a codec of its own holds values their codecs read, and goes back as it came`() {
        openSession().use { session ->
            session.typeManager.registerCodec { scope -> CistaCodec(scope) }

            val cista = session.createNativeQuery("SELECT ROW(1, ROW('corona'), NULL)::cista").fetchField<Cista>()

            assertEquals(session.typeManager.resolveOid("cista"), cista.containerOid)
            assertEquals(1, cista.values[0])
            assertEquals("corona", assertIs<PgComposite>(cista.values[1]).get<String>("nomen"))
            assertEquals(null, cista.values[2])
            assertEquals("(1,\"(corona)\",)", session.createNativeQuery("SELECT $1::text").fetchField<String>(cista))
        }
    }

    @Test
    fun `the values inside are read to the end with the catalog the query started with`() {
        openSession().use { session ->
            session.typeManager.registerCodec { scope -> CistaCodec(scope) }
            val sql = "SELECT ROW(i, NULL, '<(1,2),3>')::cista FROM generate_series(1, 4) i"
            val before = session.createNativeQuery(sql).fetchFields<Cista>().first().values[2]!!::class

            val seen = mutableListOf<Any>()
            session.createNativeQuery(sql).forEachField<Cista>(fetchSize = 1) { cista ->
                seen += cista.values[2]!!::class
                if (seen.size == 2) session.typeManager.registerCodec(ClipeusCodec())
            }

            assertEquals(List<Any>(4) { before }, seen)
            assertIs<Clipeus>(session.createNativeQuery(sql).fetchFields<Cista>().first().values[2])
        }
    }

    @Test
    fun `a type created after the registration is read inside once the types are reloaded`() {
        openSession().use { session ->
            session.typeManager.registerCodec { scope -> CistaCodec(scope, "arca") }

            session.createNativeQuery("CREATE TYPE sigillum AS (nota text); ALTER TYPE arca ADD ATTRIBUTE sigillum sigillum")
                .execute()
            session.reloadTypes()

            val arca = session.createNativeQuery("SELECT ROW(1, ROW('SPQR'))::arca").fetchField<Cista>()
            assertEquals("SPQR", assertIs<PgComposite>(arca.values[1]).get<String>("nota"))
        }
    }

    @Test
    fun `a value inside that cannot be read is reported as its own type`() {
        openSession().use { session ->
            session.typeManager.registerCodec { scope -> CistaCodec(scope) }
            session.typeManager.registerCodec(object : TypeCodec<Clipeus> by ClipeusCodec() {
                override fun fromBinary(data: ByteArray, offset: Int, length: Int): Clipeus = error("fractus")
            })

            val e = assertFailsWith<CodecException> {
                session.createNativeQuery("SELECT ROW(1, NULL, '<(1,2),3>')::cista").fetchField<Cista>()
            }

            assertEquals("circle", generateSequence<Throwable>(e) { it.cause }.filterIsInstance<CodecException>().last().name)
        }
    }

    @Test
    fun `the codecs cannot be read while one is being made, and the catalog stays as it was`() {
        openSession().use { session ->
            val before = session.typeManager.catalog

            val e = assertFailsWith<InvalidOperationException> {
                session.typeManager.registerCodec { scope -> scope.codecs; CistaCodec(scope) }
            }

            assertEquals(InvalidOperationExceptionReason.INVALID_ARGUMENT, e.reason)
            assertSame(before, session.typeManager.catalog)
        }
    }
}
