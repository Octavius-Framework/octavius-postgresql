package io.github.octaviusframework.driver.codec.standard

import io.github.octaviusframework.driver.io.PgByteWriter
import io.github.octaviusframework.driver.codec.TypeCodec
import java.net.InetAddress

private fun formatMac(data: ByteArray, offset: Int, length: Int): String {
    val hex = "0123456789abcdef"
    val sb = StringBuilder(length * 3 - 1)
    for (i in 0 until length) {
        val b = data[offset + i].toInt() and 0xFF
        sb.append(hex[b shr 4])
        sb.append(hex[b and 0x0F])
        if (i < length - 1) sb.append(':')
    }
    return sb.toString()
}

private fun parseMac(value: String, length: Int, writer: PgByteWriter) {
    val cleanStr = value.replace(":", "").replace("-", "").replace(".", "")
    require(cleanStr.length == length * 2) { "Invalid MAC address format: $value" }
    val bytes = ByteArray(length)
    for (i in 0 until length) {
        val hexIndex = i * 2
        val b = cleanStr.substring(hexIndex, hexIndex + 2).toInt(16)
        bytes[i] = b.toByte()
    }
    writer.writeBytes(bytes)
}

internal object MacAddrCodec : TypeCodec<String> {
    override val pgTypeName = "macaddr"
    override val pgSchema: String = "pg_catalog"
    override val oid: Int = 829
    override val kotlinClass = String::class
    override val isDefaultForKotlinType = false

    override fun fromBinary(data: ByteArray, offset: Int, length: Int): String = formatMac(data, offset, 6)
    override fun toBinary(value: String, writer: PgByteWriter) {
        parseMac(value, 6, writer)
    }
}

internal object MacAddr8Codec : TypeCodec<String> {
    override val pgTypeName = "macaddr8"
    override val pgSchema: String = "pg_catalog"
    override val oid: Int = 774
    override val kotlinClass = String::class
    override val isDefaultForKotlinType = false

    override fun fromBinary(data: ByteArray, offset: Int, length: Int): String = formatMac(data, offset, 8)
    override fun toBinary(value: String, writer: PgByteWriter) {
        parseMac(value, 8, writer)
    }
}

/** The first 12 bytes of an IPv4-mapped IPv6 address, `::ffff:0:0/96`. */
private val IPV4_MAPPED_PREFIX = ByteArray(12).also { it[10] = -1; it[11] = -1 }

/**
 * The bytes of the literal [address]: 4 of a dotted quad, 16 of IPv6.
 *
 * `InetAddress` alone will not do. It resolves a host name, takes `10.1` for `10.0.0.1`, and gives an IPv4-mapped
 * address as IPv4.
 */
private fun parseAddress(address: String): ByteArray {
    if (':' !in address) {
        val octets = address.split('.').map { octet -> octet.takeIf { it.isDecimal() }?.toIntOrNull() ?: -1 }
        require(octets.size == 4 && octets.all { it in 0..255 }) { "Invalid IPv4 address: $address" }
        return ByteArray(4) { octets[it].toByte() }
    }

    // Leaves out the brackets and the zone InetAddress would take. With a colon in it, it never asks a name service.
    require(address.all { it == ':' || it == '.' || it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
        "Invalid IPv6 address: $address"
    }
    val bytes = InetAddress.getByName(address).address
    return if (bytes.size == 4) IPV4_MAPPED_PREFIX + bytes else bytes
}

/** The 4 bytes of [data] at [offset] as a dotted quad. */
private fun formatIpv4(data: ByteArray, offset: Int): String =
    (offset until offset + 4).joinToString(".") { (data[it].toInt() and 0xFF).toString() }

/**
 * The 16 bytes of [data] at [offset] as PostgreSQL writes an IPv6 address: the longest run of zero groups, the first
 * of equal ones, as `::`, and the last two groups as a dotted quad where only zeros, or zeros and `ffff`, precede them.
 */
private fun formatIpv6(data: ByteArray, offset: Int): String {
    val groups = IntArray(8) {
        (data[offset + it * 2].toInt() and 0xFF shl 8) or (data[offset + it * 2 + 1].toInt() and 0xFF)
    }

    var runStart = -1
    var runLength = 1 // a single zero group is written out
    var start = 0
    while (start < 8) {
        var end = start
        while (end < 8 && groups[end] == 0) end++
        if (end - start > runLength) {
            runStart = start
            runLength = end - start
        }
        start = end + 1
    }
    val endsInIpv4 = runStart == 0 && (runLength == 6 || runLength == 5 && groups[5] == 0xFFFF)

    val sb = StringBuilder(39)
    var i = 0
    while (i < 8) {
        if (i == runStart) {
            sb.append("::")
            i += runLength
            continue
        }
        if (i > 0 && i != runStart + runLength) sb.append(':')
        if (i == 6 && endsInIpv4) {
            sb.append(formatIpv4(data, offset + 12))
            break
        }
        sb.append(groups[i].toString(16))
        i++
    }
    return sb.toString()
}

private fun String.isDecimal(): Boolean = isNotEmpty() && all { it in '0'..'9' }

internal abstract class NetworkCodec(
    override val pgTypeName: String,
    override val oid: Int,
    private val isCidr: Boolean
) : TypeCodec<String> {
    override val pgSchema: String = "pg_catalog"
    override val kotlinClass = String::class
    override val isDefaultForKotlinType = false

    override fun fromBinary(data: ByteArray, offset: Int, length: Int): String {
        val bits = data[offset + 1].toInt() and 0xFF
        val isIpv4 = data[offset + 3].toInt() == 4
        val host = if (isIpv4) formatIpv4(data, offset + 4) else formatIpv6(data, offset + 4)

        val maxBits = if (isIpv4) 32 else 128
        return if (bits == maxBits && !isCidr) {
            host
        } else {
            "$host/$bits"
        }
    }

    override fun toBinary(value: String, writer: PgByteWriter) {
        val address = parseAddress(value.substringBefore('/'))

        val maxBits = if (address.size == 4) 32 else 128
        val prefix = value.substringAfter('/', missingDelimiterValue = "$maxBits")
        val bits = prefix.takeIf { it.isDecimal() }?.toIntOrNull()
        require(bits != null && bits <= maxBits) { "Invalid prefix length in network address: $value" }

        val family = if (address.size == 4) 2 else 3

        writer.writeByte(family.toByte())
        writer.writeByte(bits.toByte())
        writer.writeByte(if (isCidr) 1.toByte() else 0.toByte())
        writer.writeByte(address.size.toByte())
        writer.writeBytes(address)
    }
}

internal object InetCodec : NetworkCodec("inet", 869, false)
internal object CidrCodec : NetworkCodec("cidr", 650, true)
