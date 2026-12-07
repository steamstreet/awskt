package com.steamstreet.awskt.core

import kotlin.math.pow
import kotlin.time.Instant

/**
 * A decoded CBOR data item (RFC 8949), the body format of the **Smithy RPC v2 CBOR** protocol.
 *
 * A value tree rather than a `kotlinx.serialization` format, for the reason the query protocol is
 * hand-written too: what an rpcv2 service puts on the wire is not quite what a generic format
 * emits. Timestamps are tag 1 wrapped around an integer *or* a float, and a server is free to send
 * either; blobs are byte strings, not base64 text; and a server may answer with indefinite-length
 * maps and strings. A tree decodes all of that without a custom serializer per field, and a service
 * module maps its handful of shapes by hand — see `aws-eventbridgev2`.
 *
 * Map keys are text. Smithy structures and maps only ever have string keys, and a decoder that met
 * a non-text key in an AWS response would be reading something that is not an rpcv2 body.
 */
public sealed interface CborValue {
    /** Major types 0 and 1. Integers outside the `Long` range are rejected on decode. */
    public data class Integer(public val value: Long) : CborValue

    /** Major type 7 floats, of any width on decode; always written as a double. */
    public data class Float(public val value: Double) : CborValue

    /** Major type 3. */
    public data class Text(public val value: String) : CborValue

    /** Major type 2: a Smithy `blob`. */
    public class Bytes(public val value: ByteArray) : CborValue {
        override fun equals(other: Any?): Boolean = other is Bytes && value.contentEquals(other.value)
        override fun hashCode(): Int = value.contentHashCode()
        override fun toString(): String = "Bytes(${value.size})"
    }

    /** Major type 4. */
    public data class Array(public val items: List<CborValue>) : CborValue

    /** Major type 5, insertion-ordered. */
    public data class Map(public val entries: kotlin.collections.Map<String, CborValue>) : CborValue {
        public operator fun get(key: String): CborValue? = entries[key]
    }

    /** Major type 6. Tag 1 (epoch-based date/time) is the only one rpcv2 uses. */
    public data class Tagged(public val tag: Long, public val value: CborValue) : CborValue

    /** `true` / `false`. */
    public data class Bool(public val value: Boolean) : CborValue

    /** `null` — and `undefined`, which decodes to this. */
    public data object Null : CborValue

    public companion object {
        /**
         * A Smithy `timestamp`: tag 1 around epoch seconds.
         *
         * Written as a float only when there are milliseconds to carry, so a whole-second
         * timestamp is the integer form every rpcv2 server accepts.
         */
        public fun timestamp(instant: Instant): CborValue {
            val millis = instant.toEpochMilliseconds()
            return Tagged(
                1,
                if (millis % 1000 == 0L) Integer(millis / 1000) else Float(millis / 1000.0),
            )
        }
    }
}

/** Builds a [CborValue.Map], dropping null values so absent members stay absent on the wire. */
public fun cborMapOf(vararg entries: Pair<String, CborValue?>): CborValue.Map =
    CborValue.Map(buildMap { entries.forEach { (k, v) -> if (v != null) put(k, v) } })

public fun String.toCbor(): CborValue = CborValue.Text(this)
public fun Int.toCbor(): CborValue = CborValue.Integer(toLong())
public fun Long.toCbor(): CborValue = CborValue.Integer(this)
public fun Boolean.toCbor(): CborValue = CborValue.Bool(this)
public fun ByteArray.toCbor(): CborValue = CborValue.Bytes(this)

/** The text of a [CborValue.Text], or null for anything else. */
public val CborValue?.textOrNull: String? get() = (this as? CborValue.Text)?.value

/** The value of a [CborValue.Integer], or null for anything else. */
public val CborValue?.longOrNull: Long? get() = (this as? CborValue.Integer)?.value

/** The items of a [CborValue.Array], or null for anything else. */
public val CborValue?.arrayOrNull: List<CborValue>? get() = (this as? CborValue.Array)?.items

/** A [CborValue.Map], or null for anything else. */
public val CborValue?.mapOrNull: CborValue.Map? get() = this as? CborValue.Map

/**
 * Reads a Smithy `timestamp`: epoch seconds, integer or float, with or without tag 1.
 *
 * The tag is accepted rather than required because the spec says a timestamp *is* tag 1 and a
 * lenient reader costs nothing; rejecting an untagged one would turn a server's formatting choice
 * into a failed call.
 */
public val CborValue?.instantOrNull: Instant?
    get() = when (val v = if (this is CborValue.Tagged && tag == 1L) value else this) {
        is CborValue.Integer -> Instant.fromEpochSeconds(v.value)
        is CborValue.Float -> Instant.fromEpochMilliseconds(kotlin.math.round(v.value * 1000).toLong())
        else -> null
    }

/** Raised for a body that is not well-formed CBOR. */
public class CborDecodingException(message: String) : Exception(message)

/** Encodes [value] with definite lengths throughout, which is what every rpcv2 server accepts. */
public fun encodeCbor(value: CborValue): ByteArray = CborWriter().apply { write(value) }.toByteArray()

/**
 * Decodes one CBOR data item, which must span the whole of [bytes].
 *
 * @throws CborDecodingException on malformed input or trailing bytes.
 */
public fun decodeCbor(bytes: ByteArray): CborValue {
    val reader = CborReader(bytes)
    val value = reader.read()
    if (!reader.atEnd) throw CborDecodingException("Trailing bytes after the CBOR data item.")
    return value
}

private class CborWriter {
    private var buffer = ByteArray(256)
    private var size = 0

    fun toByteArray(): ByteArray = buffer.copyOf(size)

    private fun ensure(extra: Int) {
        if (size + extra > buffer.size) buffer = buffer.copyOf(maxOf(buffer.size * 2, size + extra))
    }

    private fun byte(b: Int) {
        ensure(1)
        buffer[size++] = b.toByte()
    }

    private fun bytes(b: ByteArray) {
        ensure(b.size)
        b.copyInto(buffer, size)
        size += b.size
    }

    /** A head with an unsigned argument, in the shortest form — the preferred serialization. */
    private fun head(major: Int, argument: Long) {
        val m = major shl 5
        when {
            argument < 24 -> byte(m or argument.toInt())
            argument <= 0xFF -> { byte(m or 24); byte(argument.toInt()) }
            argument <= 0xFFFF -> { byte(m or 25); bigEndian(argument, 2) }
            argument <= 0xFFFF_FFFFL -> { byte(m or 26); bigEndian(argument, 4) }
            else -> { byte(m or 27); bigEndian(argument, 8) }
        }
    }

    private fun bigEndian(value: Long, width: Int) {
        for (i in width - 1 downTo 0) byte(((value ushr (8 * i)) and 0xFF).toInt())
    }

    fun write(value: CborValue) {
        when (value) {
            // A negative n is encoded as major 1 with argument -1 - n, which `inv()` computes
            // without overflowing at Long.MIN_VALUE.
            is CborValue.Integer -> if (value.value >= 0) head(0, value.value) else head(1, value.value.inv())
            is CborValue.Float -> { byte(0xFB); bigEndian(value.value.toRawBits(), 8) }
            is CborValue.Text -> value.value.encodeToByteArray().let { head(3, it.size.toLong()); bytes(it) }
            is CborValue.Bytes -> { head(2, value.value.size.toLong()); bytes(value.value) }
            is CborValue.Array -> { head(4, value.items.size.toLong()); value.items.forEach(::write) }
            is CborValue.Map -> {
                head(5, value.entries.size.toLong())
                value.entries.forEach { (k, v) -> write(CborValue.Text(k)); write(v) }
            }

            is CborValue.Tagged -> { head(6, value.tag); write(value.value) }
            is CborValue.Bool -> byte(if (value.value) 0xF5 else 0xF4)
            CborValue.Null -> byte(0xF6)
        }
    }
}

/** Marks the end of an indefinite-length item, internally only. */
private object Break

private class CborReader(private val bytes: ByteArray) {
    private var position = 0
    private var depth = 0

    val atEnd: Boolean get() = position == bytes.size

    private fun next(): Int {
        if (position >= bytes.size) throw CborDecodingException("Unexpected end of CBOR input.")
        return bytes[position++].toInt() and 0xFF
    }

    private fun take(count: Long): ByteArray {
        if (count < 0 || count > bytes.size - position) {
            throw CborDecodingException("CBOR length $count runs past the end of the input.")
        }
        return bytes.copyOfRange(position, position + count.toInt()).also { position += count.toInt() }
    }

    private fun bigEndian(width: Int): Long {
        var v = 0L
        repeat(width) { v = (v shl 8) or next().toLong() }
        return v
    }

    /** The argument of a head; -1 for an indefinite length (additional info 31). */
    private fun argument(info: Int): Long = when (info) {
        in 0..23 -> info.toLong()
        24 -> bigEndian(1)
        25 -> bigEndian(2)
        26 -> bigEndian(4)
        27 -> bigEndian(8).also {
            if (it < 0) throw CborDecodingException("CBOR argument exceeds the supported range.")
        }

        31 -> -1
        else -> throw CborDecodingException("Reserved CBOR additional information $info.")
    }

    fun read(): CborValue {
        val item = readItem()
        if (item === Break) throw CborDecodingException("Unexpected CBOR break.")
        return item as CborValue
    }

    private fun readItem(): Any {
        // Bounds the recursion: a hostile or corrupt body of nested array heads would otherwise
        // overflow the stack, which on native is a crash rather than an exception.
        if (++depth > MAX_DEPTH) throw CborDecodingException("CBOR nesting exceeds $MAX_DEPTH levels.")
        try {
            val initial = next()
            val major = initial ushr 5
            val info = initial and 0x1F
            return when (major) {
                0 -> CborValue.Integer(argument(info).also { if (it < 0) indefinite(major) })
                1 -> CborValue.Integer(argument(info).also { if (it < 0) indefinite(major) }.inv())
                2 -> CborValue.Bytes(readString(major, info))
                3 -> CborValue.Text(readString(major, info).decodeToString())
                4 -> CborValue.Array(
                    buildList {
                        val n = argument(info)
                        if (n < 0) {
                            while (true) add(readItem().takeUnless { it === Break } as? CborValue ?: break)
                        } else {
                            repeat(checkedCount(n)) { add(read()) }
                        }
                    },
                )

                5 -> CborValue.Map(
                    buildMap {
                        val n = argument(info)
                        if (n < 0) {
                            while (true) {
                                val key = readItem()
                                if (key === Break) break
                                put(keyText(key as CborValue), read())
                            }
                        } else {
                            repeat(checkedCount(n)) { put(keyText(read()), read()) }
                        }
                    },
                )

                6 -> CborValue.Tagged(argument(info).also { if (it < 0) indefinite(major) }, read())
                else -> readSimple(info)
            }
        } finally {
            depth--
        }
    }

    private fun indefinite(major: Int): Nothing =
        throw CborDecodingException("Indefinite length is not allowed for CBOR major type $major.")

    /** Every item takes at least one byte, so a count larger than what remains is malformed. */
    private fun checkedCount(n: Long): Int {
        if (n > bytes.size - position) throw CborDecodingException("CBOR count $n exceeds the input.")
        return n.toInt()
    }

    private fun keyText(key: CborValue): String =
        (key as? CborValue.Text)?.value ?: throw CborDecodingException("Non-text CBOR map key.")

    /** A byte or text string, joining the chunks of an indefinite-length one. */
    private fun readString(major: Int, info: Int): ByteArray {
        val n = argument(info)
        if (n >= 0) return take(n)
        val chunks = mutableListOf<ByteArray>()
        while (true) {
            val initial = next()
            if (initial == 0xFF) break
            if (initial ushr 5 != major) throw CborDecodingException("Mismatched chunk in a CBOR string.")
            val length = argument(initial and 0x1F)
            if (length < 0) throw CborDecodingException("Nested indefinite CBOR string.")
            chunks += take(length)
        }
        val out = ByteArray(chunks.sumOf { it.size })
        var at = 0
        chunks.forEach { it.copyInto(out, at); at += it.size }
        return out
    }

    private fun readSimple(info: Int): Any = when (info) {
        20 -> CborValue.Bool(false)
        21 -> CborValue.Bool(true)
        22, 23 -> CborValue.Null
        25 -> CborValue.Float(halfToDouble(bigEndian(2).toInt()))
        26 -> CborValue.Float(Float.fromBits(bigEndian(4).toInt()).toDouble())
        27 -> CborValue.Float(Double.fromBits(bigEndian(8)))
        31 -> Break
        else -> throw CborDecodingException("Unsupported CBOR simple value $info.")
    }

    private fun halfToDouble(half: Int): Double {
        val exponent = (half ushr 10) and 0x1F
        val mantissa = half and 0x3FF
        val magnitude = when (exponent) {
            0 -> mantissa * 2.0.pow(-24)
            31 -> if (mantissa == 0) Double.POSITIVE_INFINITY else Double.NaN
            else -> (mantissa + 1024) * 2.0.pow(exponent - 25)
        }
        return if (half and 0x8000 != 0) -magnitude else magnitude
    }

    private companion object {
        const val MAX_DEPTH = 64
    }
}
