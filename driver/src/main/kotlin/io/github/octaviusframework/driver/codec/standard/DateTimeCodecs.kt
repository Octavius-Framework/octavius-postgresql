package io.github.octaviusframework.driver.codec.standard

import io.github.octaviusframework.driver.codec.TypeCodec
import io.github.octaviusframework.driver.io.PgByteWriter
import io.github.octaviusframework.driver.io.getIntBE
import io.github.octaviusframework.driver.io.getLongBE
import io.github.octaviusframework.driver.type.datetime.PgInterval
import io.github.octaviusframework.type.datetime.DISTANT_FUTURE
import io.github.octaviusframework.type.datetime.DISTANT_PAST
import io.github.octaviusframework.type.datetime.MAX
import kotlinx.datetime.*
import kotlin.time.Instant

/** 2000-01-01, PostgreSQL's epoch, in seconds since 1970-01-01. */
private const val PG_EPOCH_SECONDS = 946684800L
private const val PG_EPOCH_DAYS = 10957

// Both ways go through seconds: microseconds from 1970 run out at 294247 AD, while PostgreSQL goes on to 294276.

private fun microsToInstant(pgMicros: Long): Instant =
    Instant.fromEpochSeconds(
        PG_EPOCH_SECONDS + Math.floorDiv(pgMicros, 1_000_000L),
        Math.floorMod(pgMicros, 1_000_000L) * 1000
    )

private fun instantToPgMicros(instant: Instant): Long {
    try {
        val pgSeconds = Math.subtractExact(instant.epochSeconds, PG_EPOCH_SECONDS)
        val micros = (instant.nanosecondsOfSecond / 1000).toLong()
        val pgMicros = Math.addExact(Math.multiplyExact(pgSeconds, 1_000_000L), micros)
        require(!(pgMicros == Long.MAX_VALUE || pgMicros == Long.MIN_VALUE)) { "Instant value overlaps with PostgreSQL infinity representation" }
        return pgMicros
    } catch (e: ArithmeticException) {
        throw IllegalArgumentException("Instant is out of range for PostgreSQL timestamp: ${e.message}")
    }
}

internal object TimestamptzCodec : TypeCodec<Instant> {
    override val pgTypeName = "timestamptz"
    override val pgSchema: String = "pg_catalog"
    override val oid: Int = 1184
    override val kotlinClass = Instant::class
    override val isDefaultForKotlinType = true

    override val fromBinary: (ByteArray, Int, Int) -> Instant = { data, offset, _ ->
        when (val micros = data.getLongBE(offset)) {
            Long.MAX_VALUE -> Instant.DISTANT_FUTURE
            Long.MIN_VALUE -> Instant.DISTANT_PAST
            else -> microsToInstant(micros)
        }
    }

    override val toBinary: (Instant, PgByteWriter) -> Unit = { value, writer ->
        when (value) {
            Instant.DISTANT_FUTURE -> writer.writeLong(Long.MAX_VALUE)
            Instant.DISTANT_PAST -> writer.writeLong(Long.MIN_VALUE)
            else -> writer.writeLong(instantToPgMicros(value))
        }
    }
}

internal object TimestampCodec : TypeCodec<LocalDateTime> {
    override val pgTypeName = "timestamp"
    override val pgSchema: String = "pg_catalog"
    override val oid: Int = 1114
    override val kotlinClass = LocalDateTime::class
    override val isDefaultForKotlinType = true

    override val fromBinary: (ByteArray, Int, Int) -> LocalDateTime = { data, offset, _ ->
        when (val micros = data.getLongBE(offset)) {
            Long.MAX_VALUE -> LocalDateTime.DISTANT_FUTURE
            Long.MIN_VALUE -> LocalDateTime.DISTANT_PAST
            else -> microsToInstant(micros).toLocalDateTime(TimeZone.UTC)
        }
    }

    override val toBinary: (LocalDateTime, PgByteWriter) -> Unit = { value, writer ->
        when (value) {
            LocalDateTime.DISTANT_FUTURE -> writer.writeLong(Long.MAX_VALUE)
            LocalDateTime.DISTANT_PAST -> writer.writeLong(Long.MIN_VALUE)
            else -> writer.writeLong(instantToPgMicros(value.toInstant(TimeZone.UTC)))
        }
    }
}

internal object DateCodec : TypeCodec<LocalDate> {
    override val pgTypeName = "date"
    override val pgSchema: String = "pg_catalog"
    override val oid: Int = 1082
    override val kotlinClass = LocalDate::class
    override val isDefaultForKotlinType = true

    override val fromBinary: (ByteArray, Int, Int) -> LocalDate = { data, offset, _ ->
        when (val days = data.getIntBE(offset)) {
            Int.MAX_VALUE -> LocalDate.DISTANT_FUTURE
            Int.MIN_VALUE -> LocalDate.DISTANT_PAST
            else -> LocalDate.fromEpochDays(days + PG_EPOCH_DAYS)
        }
    }

    override val toBinary: (LocalDate, PgByteWriter) -> Unit = { value, writer ->
        when (value) {
            LocalDate.DISTANT_FUTURE -> writer.writeInt(Int.MAX_VALUE)
            LocalDate.DISTANT_PAST -> writer.writeInt(Int.MIN_VALUE)
            else -> {
                try {
                    val pgDays = Math.toIntExact(Math.subtractExact(value.toEpochDays(), PG_EPOCH_DAYS.toLong()))
                    require(pgDays != Int.MAX_VALUE && pgDays != Int.MIN_VALUE) { "LocalDate value overlaps with PostgreSQL infinity representation" }
                    writer.writeInt(pgDays)
                } catch (e: ArithmeticException) {
                    throw IllegalArgumentException("LocalDate is out of range for PostgreSQL date: ${e.message}")
                }
            }
        }
    }
}

internal object TimeCodec : TypeCodec<LocalTime> {
    override val pgTypeName = "time"
    override val pgSchema: String = "pg_catalog"
    override val oid: Int = 1083
    override val kotlinClass = LocalTime::class
    override val isDefaultForKotlinType = true

    private const val PG_TIME_24_HOURS_MICROS = 86400000000L

    override val fromBinary: (ByteArray, Int, Int) -> LocalTime = { data, offset, _ ->
        val micros = data.getLongBE(offset)
        if (micros == PG_TIME_24_HOURS_MICROS) {
            LocalTime.MAX
        } else {
            val secondsOfDay = (micros / 1000000).toInt()
            val nanosOfSecond = ((micros % 1000000) * 1000).toInt()
            val hours = secondsOfDay / 3600
            val minutes = (secondsOfDay % 3600) / 60
            val seconds = secondsOfDay % 60
            LocalTime(hours, minutes, seconds, nanosOfSecond)
        }
    }

    override val toBinary: (LocalTime, PgByteWriter) -> Unit = { value, writer ->
        if (value == LocalTime.MAX) {
            writer.writeLong(PG_TIME_24_HOURS_MICROS)
        } else {
            val micros = value.toSecondOfDay().toLong() * 1000000L + (value.nanosecond / 1000).toLong()
            writer.writeLong(micros)
        }
    }
}

internal object IntervalCodec : TypeCodec<PgInterval> {
    override val pgTypeName = "interval"
    override val pgSchema = "pg_catalog"
    override val oid = 1186
    override val kotlinClass = PgInterval::class
    override val isDefaultForKotlinType = true

    override val fromBinary: (ByteArray, Int, Int) -> PgInterval = { data, offset, _ ->
        val time = data.getLongBE(offset)
        val days = data.getIntBE(offset + 8)
        val months = data.getIntBE(offset + 12)

        when {
            time == Long.MAX_VALUE && days == Int.MAX_VALUE && months == Int.MAX_VALUE ->
                PgInterval.Infinity

            time == Long.MIN_VALUE && days == Int.MIN_VALUE && months == Int.MIN_VALUE ->
                PgInterval.MinusInfinity

            else ->
                PgInterval.Finite(time, days, months)
        }
    }

    override val toBinary: (PgInterval, PgByteWriter) -> Unit = { value, writer ->
        when (value) {
            is PgInterval.Finite -> {
                writer.writeLong(value.time)
                writer.writeInt(value.days)
                writer.writeInt(value.months)
            }

            PgInterval.Infinity -> {
                writer.writeLong(Long.MAX_VALUE)
                writer.writeInt(Int.MAX_VALUE)
                writer.writeInt(Int.MAX_VALUE)
            }

            PgInterval.MinusInfinity -> {
                writer.writeLong(Long.MIN_VALUE)
                writer.writeInt(Int.MIN_VALUE)
                writer.writeInt(Int.MIN_VALUE)
            }
        }
    }
}