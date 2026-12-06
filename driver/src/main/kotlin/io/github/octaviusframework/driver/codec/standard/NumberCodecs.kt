package io.github.octaviusframework.driver.codec.standard

import io.github.octaviusframework.driver.io.PgByteWriter
import io.github.octaviusframework.driver.codec.TypeCodec
import io.github.octaviusframework.driver.io.*
import java.math.BigDecimal
import java.math.BigInteger


internal object SmallIntCodec : TypeCodec<Short> {
    override val pgTypeName = "int2"
    override val pgSchema: String = "pg_catalog"
    override val oid: Int = 21
    override val kotlinClass = Short::class
    override val isDefaultForKotlinType = true
    override val fromBinary: (ByteArray, Int, Int) -> Short = { data, offset, _ -> data.getShortBE(offset) }
    override val toBinary: (Short, PgByteWriter) -> Unit = { value, writer -> writer.writeShort(value) }
}

internal object IntCodec : TypeCodec<Int> {
    override val pgTypeName = "int4"
    override val pgSchema: String = "pg_catalog"
    override val oid: Int = 23
    override val kotlinClass = Int::class
    override val isDefaultForKotlinType = true
    override val fromBinary: (ByteArray, Int, Int) -> Int = { data, offset, _ -> data.getIntBE(offset) }
    override val toBinary: (Int, PgByteWriter) -> Unit = { value, writer -> writer.writeInt(value) }
}

internal object BigIntCodec : TypeCodec<Long> {
    override val pgTypeName = "int8"
    override val pgSchema: String = "pg_catalog"
    override val oid: Int = 20
    override val kotlinClass = Long::class
    override val isDefaultForKotlinType = true
    override val fromBinary: (ByteArray, Int, Int) -> Long = { data, offset, _ -> data.getLongBE(offset) }
    override val toBinary: (Long, PgByteWriter) -> Unit = { value, writer -> writer.writeLong(value) }
}

internal object RealCodec : TypeCodec<Float> {
    override val pgTypeName = "float4"
    override val pgSchema: String = "pg_catalog"
    override val oid: Int = 700
    override val kotlinClass = Float::class
    override val isDefaultForKotlinType = true
    override val fromBinary: (ByteArray, Int, Int) -> Float = { data, offset, _ -> data.getFloatBE(offset) }
    override val toBinary: (Float, PgByteWriter) -> Unit = { value, writer -> writer.writeFloat(value) }
}

internal object DoubleCodec : TypeCodec<Double> {
    override val pgTypeName = "float8"
    override val pgSchema: String = "pg_catalog"
    override val oid: Int = 701
    override val kotlinClass = Double::class
    override val isDefaultForKotlinType = true
    override val fromBinary: (ByteArray, Int, Int) -> Double = { data, offset, _ -> data.getDoubleBE(offset) }
    override val toBinary: (Double, PgByteWriter) -> Unit = { value, writer -> writer.writeDouble(value) }
}

internal object NumericCodec : TypeCodec<BigDecimal> {
    override val pgTypeName = "numeric"
    override val pgSchema: String = "pg_catalog"
    override val oid: Int = 1700
    override val kotlinClass = BigDecimal::class
    override val isDefaultForKotlinType = true

    /** `NUMERIC_DSCALE_MAX`: the most digits `numeric` holds after the decimal point. */
    private const val MAX_SCALE = 16_383

    /** The most digits `numeric` holds before the decimal point, 4 for each weight up to `NUMERIC_WEIGHT_MAX`. */
    private const val MAX_INTEGER_DIGITS = 131_072

    override val fromBinary: (ByteArray, Int, Int) -> BigDecimal = { data, offset, _ ->
        // Unsigned, as numeric_recv reads it: a numeric at its widest has 36864 base-10000 digits.
        val ndigits = data.getShortBE(offset + 0).toInt() and 0xFFFF
        val weight = data.getShortBE(offset + 2).toInt()
        val sign = data.getShortBE(offset + 4).toInt() and 0xFFFF
        val dscale = data.getShortBE(offset + 6).toInt() and 0xFFFF

        if (sign == 0xC000) {
            throw IllegalArgumentException("NaN is not supported by java.math.BigDecimal")
        }
        if (sign == 0xD000) {
            throw IllegalArgumentException("Infinity is not supported by java.math.BigDecimal")
        }
        if (sign == 0xF000) {
            throw IllegalArgumentException("-Infinity is not supported by java.math.BigDecimal")
        }

        if (ndigits == 0) {
            BigDecimal.ZERO.setScale(dscale)
        } else {
            val parsedScale = -4 * (weight - ndigits + 1)

            // FAST PATH: If the number is max 4 "digits" base-10000 (up to 16 decimal digits),
            // it fits safely in primitive 64-bit Long type. Computations take a fraction of a second.
            if (ndigits <= 4) {
                var unscaled = 0L
                for (i in 0 until ndigits) {
                    val digit = data.getShortBE(offset + 8 + i * 2).toLong()
                    unscaled = unscaled * 10000L + digit
                }
                if (sign == 0x4000) {
                    unscaled = -unscaled
                }
                var result = BigDecimal.valueOf(unscaled, parsedScale)
                if (result.scale() != dscale) {
                    result = result.setScale(dscale)
                }
                result
            } else {
                // SLOW PATH: Extremely large numbers are processed as String. This avoids
                // O(N^2) BigInteger creation. We simply concatenate 4-digit groups.
                val sb = StringBuilder(ndigits * 4 + 1)
                if (sign == 0x4000) {
                    sb.append('-')
                }
                for (i in 0 until ndigits) {
                    val digit = data.getShortBE(offset + 8 + i * 2).toInt()
                    if (i == 0) {
                        sb.append(digit) // No leading zeros for the first group
                    } else {
                        // Fast padding
                        if (digit < 10) sb.append("000")
                        else if (digit < 100) sb.append("00")
                        else if (digit < 1000) sb.append('0')
                        sb.append(digit)
                    }
                }

                var result = BigDecimal(BigInteger(sb.toString()), parsedScale)
                if (result.scale() != dscale) {
                    result = result.setScale(dscale)
                }
                result
            }
        }
    }

    override val toBinary: (BigDecimal, PgByteWriter) -> Unit = { value, writer ->
        // Weight and dscale go out as 16 bits, so a value past either limit would reach the server as another number.
        require(value.scale() <= MAX_SCALE) {
            "numeric holds at most $MAX_SCALE digits after the decimal point, this BigDecimal has ${value.scale()}"
        }
        val sign = if (value.signum() == -1) 0x4000 else 0x0000
        val dscale = value.scale().coerceAtLeast(0)

        if (value.compareTo(BigDecimal.ZERO) == 0) {
            writer.writeShort(0) // ndigits
            writer.writeShort(0) // weight
            writer.writeShort(sign.toShort()) // sign
            writer.writeShort(dscale.toShort()) // dscale
        } else {
            // Checked before setScale(0) below, which spells out every digit a negative scale stands for.
            val integerDigits = value.precision().toLong() - value.scale()
            require(integerDigits <= MAX_INTEGER_DIGITS) {
                "numeric holds at most $MAX_INTEGER_DIGITS digits before the decimal point, " +
                    "this BigDecimal has $integerDigits"
            }
            var adjusted = value.abs()
            var adjustedScale = adjusted.scale()
            if (adjustedScale < 0) {
                adjusted = adjusted.setScale(0)
                adjustedScale = 0
            }
            val remainder = adjustedScale % 4
            if (remainder != 0) {
                adjustedScale += (4 - remainder)
                adjusted = adjusted.setScale(adjustedScale)
            }

            val unscaled = adjusted.unscaledValue()

            // FAST PATH: If unscaledValue fits in Long type (bitLength <= 63),
            // we skip Strings and BigInteger math. Simple primitive modulo with Long.
            if (unscaled.bitLength() <= 63) {
                var v = unscaled.toLong()
                val temp = LongArray(16) // Max 5 dumps for Long
                var originalNdigits = 0
                while (v > 0L) {
                    temp[originalNdigits++] = v % 10000L
                    v /= 10000L
                }

                val weight = originalNdigits - 1 - (adjustedScale / 4)

                // Skip trailing zeros in Postgres representation
                var startIdx = 0
                while (startIdx < originalNdigits && temp[startIdx] == 0L) {
                    startIdx++
                }
                val ndigits = originalNdigits - startIdx

                writer.writeShort(ndigits.toShort())
                writer.writeShort(weight.toShort())
                writer.writeShort(sign.toShort())
                writer.writeShort(dscale.toShort())

                for (i in (originalNdigits - 1) downTo startIdx) {
                    writer.writeShort(temp[i].toShort())
                }
            } else {
                // SLOW PATH: Extremely large BigIntegers become a GC nightmare due to `divideAndRemainder()`.
                val str = unscaled.toString()
                val len = str.length
                val originalNdigits = (len + 3) / 4
                val weight = originalNdigits - 1 - (adjustedScale / 4)

                var trailingZeroChunks = 0
                for (i in 0 until originalNdigits) {
                    val end = len - i * 4
                    val start = maxOf(0, end - 4)
                    var isZero = true
                    for (j in start until end) {
                        if (str[j] != '0') {
                            isZero = false
                            break
                        }
                    }
                    if (isZero) trailingZeroChunks++ else break
                }

                val ndigits = originalNdigits - trailingZeroChunks

                writer.writeShort(ndigits.toShort())
                writer.writeShort(weight.toShort())
                writer.writeShort(sign.toShort())
                writer.writeShort(dscale.toShort())

                for (chunkIdx in (originalNdigits - 1) downTo trailingZeroChunks) {
                    val end = len - chunkIdx * 4
                    val start = maxOf(0, end - 4)
                    var digit = 0
                    for (j in start until end) {
                        digit = digit * 10 + (str[j] - '0')
                    }
                    writer.writeShort(digit.toShort())
                }
            }
        }
    }
}
