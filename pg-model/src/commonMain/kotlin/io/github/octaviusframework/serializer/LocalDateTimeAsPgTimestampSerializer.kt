package io.github.octaviusframework.serializer

import io.github.octaviusframework.type.datetime.DISTANT_FUTURE
import io.github.octaviusframework.type.datetime.DISTANT_PAST
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.KSerializer

/**
 * Writes a [LocalDateTime] the way a `timestamp` column holds it, so that `(payload->>'taken')::timestamp`
 * reads back what was put in.
 *
 * [LocalDateTime.Companion.DISTANT_FUTURE] and [LocalDateTime.Companion.DISTANT_PAST] mean `infinity` and
 * `-infinity` in a column, and the default serializer writes them out in full at a year a `timestamp` cannot
 * hold, that type reaching 294276 AD. Outside the markers, every year outside `0001`..`9999` is spelled in a
 * way PostgreSQL will not read - see [PgDateText].
 *
 * Registered contextually by [octaviusSerializersModule]; `@Contextual` on the property is what selects it.
 */
object LocalDateTimeAsPgTimestampSerializer : KSerializer<LocalDateTime> by PgDateTimeSerializer(
    "io.github.octaviusframework.serializer.LocalDateTimeAsPgTimestampSerializer",
    future = LocalDateTime.DISTANT_FUTURE,
    past = LocalDateTime.DISTANT_PAST,
    parse = { LocalDateTime.parse(it) }
)
