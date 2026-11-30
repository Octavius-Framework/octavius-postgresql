package io.github.octaviusframework.driver.codec

import io.github.octaviusframework.driver.exception.TypeException
import io.github.octaviusframework.driver.exception.TypeExceptionReason
import io.github.octaviusframework.driver.type.withPgType
import io.github.octaviusframework.testsupport.AbstractIntegrationTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * A type with no codec, `money` here, under a domain is refused as it is on its own: `TypeException(MISSING_CODEC)`
 * naming the type that has none.
 */
class MissingCodecTest : AbstractIntegrationTest() {

    override val schema = """
        CREATE DOMAIN denarii AS money;
    """.trimIndent()

    private fun assertMissingCodec(typeName: String, block: () -> Unit) {
        val oid = openSession().use { it.typeManager.resolveOid(typeName) }
        val e = assertFailsWith<TypeException> { block() }
        assertEquals(TypeExceptionReason.MISSING_CODEC, e.reason)
        assertEquals(oid, e.oid)
    }

    @Test
    fun `a value declared as a domain over a type with no codec is refused before anything is sent`() {
        openSession().use { session ->
            assertMissingCodec("denarii") {
                session.createNativeQuery("SELECT $1::text").fetchField<String>("12.50".withPgType("denarii"))
            }
        }
    }
}
