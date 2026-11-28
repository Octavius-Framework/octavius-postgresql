package io.github.octaviusframework.serializer

import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/**
 * What [LocalDateAsPgDateSerializer], [LocalDateTimeAsPgTimestampSerializer] and [InstantAsPgTimestamptzSerializer]
 * share: [future] and [past] as `infinity` and `-infinity`, every other value with its year in PostgreSQL's
 * spelling, through [PgDateText].
 */
internal class PgDateTimeSerializer<T : Any>(
    serialName: String,
    private val future: T,
    private val past: T,
    private val parse: (String) -> T
) : KSerializer<T> {

    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor(serialName, PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: T) {
        when (value) {
            future -> encoder.encodeString("infinity")
            past -> encoder.encodeString("-infinity")
            else -> encoder.encodeString(PgDateText.fromIso(value.toString()))
        }
    }

    override fun deserialize(decoder: Decoder): T {
        return when (val string = decoder.decodeString()) {
            "infinity" -> future
            "-infinity" -> past
            else -> parse(PgDateText.toIso(string))
        }
    }
}
