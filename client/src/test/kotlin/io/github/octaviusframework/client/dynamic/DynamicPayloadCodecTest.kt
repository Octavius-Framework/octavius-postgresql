package io.github.octaviusframework.client.dynamic

import io.github.octaviusframework.client.AbstractClientIntegrationTest
import io.github.octaviusframework.driver.codec.TypeCodec
import io.github.octaviusframework.driver.exception.MappingException
import io.github.octaviusframework.driver.io.PgByteWriter
import kotlinx.serialization.Serializable
import org.junit.jupiter.api.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Covers a `dynamic_dto` read where a codec of the application's own has replaced the driver's for `jsonb`, so the
 * payload no longer arrives as its JSON text. A class of its own, since the codec stays on the database's catalog.
 */
class DynamicPayloadCodecTest : AbstractClientIntegrationTest() {

    @Serializable
    data class Citation(val text: String)

    /** What the replacing codec reads a `jsonb` into. */
    class JsonbText(val text: String)

    private object JsonbTextCodec : TypeCodec<JsonbText> {
        override val pgTypeName = "jsonb"
        override val kotlinClass = JsonbText::class

        // A version byte, then the text.
        override fun fromBinary(data: ByteArray, offset: Int, length: Int) =
            JsonbText(String(data, offset + 1, length - 1, Charsets.UTF_8))

        override fun toBinary(value: JsonbText, writer: PgByteWriter) = error("only read here")
    }

    override val schema = DYNAMIC_DTO_DDL

    @Test
    fun `a payload that does not arrive as text says what it arrived as`() {
        db.dynamicTypes.register<Citation>("citation")
        db.execute { typeManager.registerCodec(JsonbTextCodec) }

        val thrown = assertFailsWith<MappingException> {
            db.rawQuery("SELECT dynamic_dto('citation', jsonb_build_object('text', 'ob civem servatum'))")
                .fetchFieldStrict<Citation>()
        }
        assertTrue(thrown.details.contains("came as JsonbText"), thrown.details)
    }
}
