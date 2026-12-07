package com.steamstreet.awskt.core

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.time.Instant

private fun hex(s: String): ByteArray = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
private fun ByteArray.hex(): String = joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

class CborTest {

    /** Examples from RFC 8949 Appendix A, the shortest-form encodings a conformant writer emits. */
    @Test
    fun encodesRfcExamples() {
        assertEquals("00", encodeCbor(0.toCbor()).hex())
        assertEquals("17", encodeCbor(23.toCbor()).hex())
        assertEquals("1818", encodeCbor(24.toCbor()).hex())
        assertEquals("1903e8", encodeCbor(1000.toCbor()).hex())
        assertEquals("1a000f4240", encodeCbor(1000000.toCbor()).hex())
        assertEquals("1b000000e8d4a51000", encodeCbor(1000000000000L.toCbor()).hex())
        assertEquals("20", encodeCbor((-1).toCbor()).hex())
        assertEquals("3863", encodeCbor((-100).toCbor()).hex())
        assertEquals("3b7fffffffffffffff", encodeCbor(Long.MIN_VALUE.toCbor()).hex())
        assertEquals("fb3ff199999999999a", encodeCbor(CborValue.Float(1.1)).hex())
        assertEquals("6449455446", encodeCbor("IETF".toCbor()).hex())
        assertEquals("62c3bc", encodeCbor("ü".toCbor()).hex())
        assertEquals("4401020304", encodeCbor(byteArrayOf(1, 2, 3, 4).toCbor()).hex())
        assertEquals("f4", encodeCbor(false.toCbor()).hex())
        assertEquals("f6", encodeCbor(CborValue.Null).hex())
        assertEquals(
            "a26161016162820203",
            encodeCbor(cborMapOf("a" to 1.toCbor(), "b" to CborValue.Array(listOf(2.toCbor(), 3.toCbor())))).hex(),
        )
    }

    @Test
    fun cborMapOfDropsNulls() {
        assertEquals(cborMapOf("a" to 1.toCbor()), cborMapOf("a" to 1.toCbor(), "b" to null))
    }

    @Test
    fun roundTripsEveryKind() {
        val value = cborMapOf(
            "int" to 42.toCbor(),
            "neg" to (-42).toCbor(),
            "big" to Long.MAX_VALUE.toCbor(),
            "float" to CborValue.Float(-2.5),
            "text" to "héllo 😀".toCbor(),
            "bytes" to ByteArray(300) { it.toByte() }.toCbor(),
            "list" to CborValue.Array(List(30) { it.toCbor() }),
            "tag" to CborValue.Tagged(1, 5.toCbor()),
            "t" to true.toCbor(),
            "n" to CborValue.Null,
        )
        assertEquals(value, decodeCbor(encodeCbor(value)))
    }

    /** Servers may answer with indefinite-length items; RFC 8949 Appendix A again. */
    @Test
    fun decodesIndefiniteLengthItems() {
        assertEquals(
            cborMapOf("a" to 1.toCbor(), "b" to CborValue.Array(listOf(2.toCbor(), 3.toCbor()))),
            decodeCbor(hex("bf61610161629f0203ffff")),
        )
        assertEquals("streaming".toCbor(), decodeCbor(hex("7f657374726561646d696e67ff")))
        assertEquals(byteArrayOf(1, 2, 3, 4, 5).toCbor(), decodeCbor(hex("5f42010243030405ff")))
    }

    @Test
    fun decodesEveryFloatWidth() {
        assertEquals(CborValue.Float(1.5), decodeCbor(hex("f93e00")))
        assertEquals(CborValue.Float(-4.0), decodeCbor(hex("f9c400")))
        assertEquals(CborValue.Float(5.960464477539063e-8), decodeCbor(hex("f90001")))
        assertEquals(CborValue.Float(100000.0), decodeCbor(hex("fa47c35000")))
        assertEquals(CborValue.Float(Double.POSITIVE_INFINITY), decodeCbor(hex("f97c00")))
        assertEquals(CborValue.Null, decodeCbor(hex("f7")), "undefined reads as null")
    }

    @Test
    fun timestampsAreTagOneEpochSeconds() {
        assertEquals("c11a514b67b0", encodeCbor(CborValue.timestamp(Instant.fromEpochSeconds(1363896240))).hex())
        assertEquals(
            "c1fb41d452d9ec200000",
            encodeCbor(CborValue.timestamp(Instant.fromEpochMilliseconds(1363896240500))).hex(),
        )
        assertEquals(Instant.fromEpochSeconds(1363896240), decodeCbor(hex("c11a514b67b0")).instantOrNull)
        assertEquals(
            Instant.fromEpochMilliseconds(1363896240500),
            decodeCbor(hex("c1fb41d452d9ec200000")).instantOrNull,
        )
        assertEquals(Instant.fromEpochSeconds(1363896240), decodeCbor(hex("1a514b67b0")).instantOrNull)
        assertNull("x".toCbor().instantOrNull)
    }

    @Test
    fun rejectsMalformedInput() {
        assertFailsWith<CborDecodingException> { decodeCbor(hex("")) }
        assertFailsWith<CborDecodingException> { decodeCbor(hex("62c3")) }
        assertFailsWith<CborDecodingException> { decodeCbor(hex("0000")) }
        assertFailsWith<CborDecodingException> { decodeCbor(hex("ff")) }
        assertFailsWith<CborDecodingException> { decodeCbor(hex("a10101")) }
        assertFailsWith<CborDecodingException> { decodeCbor(hex("9bffffffffffffffff")) }
        assertFailsWith<CborDecodingException> { decodeCbor(ByteArray(10_000) { 0x81.toByte() }) }
    }

    @Test
    fun errorParserReadsTypeAndMessage() {
        val body = encodeCbor(
            cborMapOf(
                "__type" to "com.amazonaws.eventbridgev2#ThrottlingException".toCbor(),
                "message" to "slow down".toCbor(),
            ),
        )
        val details = RpcV2CborErrorParser.parse(429, emptyMap(), body)
        assertEquals("ThrottlingException", details.code)
        assertEquals("slow down", details.message)

        val capital = encodeCbor(cborMapOf("__type" to "X".toCbor(), "Message" to "m".toCbor()))
        assertEquals("m", RpcV2CborErrorParser.parse(400, emptyMap(), capital).message)
    }

    @Test
    fun errorParserPrefersTheQueryCompatibleHeader() {
        val body = encodeCbor(cborMapOf("__type" to "ns#New".toCbor()))
        assertEquals(
            "Legacy",
            RpcV2CborErrorParser.parse(400, mapOf("x-amzn-query-error" to "Legacy;Sender"), body).code,
        )
    }

    @Test
    fun errorParserDegradesOnANonCborBody() {
        val details = RpcV2CborErrorParser.parse(502, emptyMap(), "<html>bad gateway</html>".encodeToByteArray())
        assertNull(details.code)
        assertNull(details.message)
        assertNull(RpcV2CborErrorParser.parse(500, emptyMap(), null).code)
    }

    @Test
    fun theRpcV2ProtocolSendsCborWithNoTarget() {
        val protocol = AwsProtocol.rpcV2Cbor("eventsv2", signingName = "events")
        assertEquals("application/cbor", protocol.contentType)
        assertNull(protocol.targetPrefix)
        assertEquals("events", protocol.signingName)
        assertContentEquals(byteArrayOf(0xa0.toByte()), encodeCbor(cborMapOf()))
    }
}
