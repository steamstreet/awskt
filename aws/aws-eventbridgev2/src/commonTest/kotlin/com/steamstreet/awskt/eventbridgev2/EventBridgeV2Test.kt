package com.steamstreet.awskt.eventbridgev2

import com.steamstreet.awskt.core.AwsServiceClient
import com.steamstreet.awskt.core.BatchRetry
import com.steamstreet.awskt.core.CborValue
import com.steamstreet.awskt.core.RetryConfig
import com.steamstreet.awskt.core.StaticCredentialsProvider
import com.steamstreet.awskt.core.cborMapOf
import com.steamstreet.awskt.core.decodeCbor
import com.steamstreet.awskt.core.encodeCbor
import com.steamstreet.awskt.core.resolveEndpoint
import com.steamstreet.awskt.core.toCbor
import com.steamstreet.awskt.signing.AwsCredentials
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Instant

internal class Harness {
    val requests = mutableListOf<HttpRequestData>()
    val bodies = mutableListOf<ByteArray>()
    fun body(i: Int): CborValue.Map = decodeCbor(bodies[i]) as CborValue.Map
}

internal fun harnessClient(harness: Harness, responder: (Int, CborValue.Map) -> Pair<ByteArray, HttpStatusCode>): EventBridgeV2 {
    var call = 0
    val engine = MockEngine { request ->
        harness.requests += request
        val bytes = (request.body as OutgoingContent.ByteArrayContent).bytes()
        harness.bodies += bytes
        val (body, status) = responder(call++, decodeCbor(bytes) as CborValue.Map)
        respond(body, status, headersOf("Content-Type", "application/cbor"))
    }
    return DefaultEventBridgeV2(
        AwsServiceClient(
            httpClient = HttpClient(engine) { followRedirects = false; expectSuccess = false },
            credentialsProvider = StaticCredentialsProvider(AwsCredentials("AKID", "SECRET", "TOKEN")),
            endpoint = resolveEndpoint("eventsv2", "us-west-2", "https://eventsv2.us-west-2.amazonaws.com"),
            region = "us-west-2",
            protocol = EVENTBRIDGE_V2_PROTOCOL,
            clock = { 1_700_000_000_000 },
            random = { 1.0 },
            sleep = {},
        ),
    )
}

internal const val ARN = "arn:aws:events:us-west-2:123456789012:event-busv2/orders/abcdefghijklmnopqrstuvwxy"

private fun hex(s: String): ByteArray = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
private fun ByteArray.hex(): String = joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

/** A success answering every entry of [request] as published. */
internal fun allPublished(request: CborValue.Map): ByteArray {
    val n = (request["Entries"] as CborValue.Array).items.size
    return encodeCbor(
        cborMapOf(
            "FailedEntryCount" to 0.toCbor(),
            "Entries" to CborValue.Array(
                List(n) { cborMapOf("EventId" to "id-$it".toCbor(), "SequenceNumber" to "$it".toCbor(), "SuccessCode" to "PUBLISHED".toCbor()) },
            ),
        ),
    )
}

internal fun errorBody(type: String, message: String = "m"): ByteArray =
    encodeCbor(cborMapOf("__type" to "com.amazonaws.eventbridgev2#$type".toCbor(), "message" to message.toCbor()))

/**
 * The request bodies are compared byte-for-byte with what botocore 1.44.19 sends for the same
 * input, from the `eventbridgev2` 2025-05-15 model. That is the AWS-maintained serializer for this
 * protocol, so a match is evidence the service will read these bytes as intended.
 */
class WireFormatTest {

    @Test
    fun putEventsMatchesBotocore() = runTest {
        val h = Harness()
        harnessClient(h) { _, req -> allPublished(req) to HttpStatusCode.OK }.putEvents(
            PutEventsRequest(
                eventBusArn = ARN,
                entries = listOf(
                    PutEventsEntry(
                        source = "app.orders",
                        detailType = "OrderPlaced",
                        detail = """{"id":1}""",
                        resources = listOf("arn:r"),
                        time = Instant.parse("2026-12-07T12:00:00Z"),
                        systemMetadata = PutEventsSystemMetadata(eventGroupId = "g1", deduplicationId = "d1"),
                    ),
                ),
                deduplicationConfiguration = DeduplicationConfiguration(DeduplicationType.CONTENT_BASED),
            ),
        )
        assertEquals(
            "a36b4576656e7442757341726e785261726e3a6177733a6576656e74733a75732d776573742d323a313233343536373839" +
                "3031323a6576656e742d62757376322f6f72646572732f6162636465666768696a6b6c6d6e6f707172737475767778" +
                "7967456e747269657381a666536f757263656a6170702e6f72646572736a44657461696c547970656b4f7264657250" +
                "6c616365646644657461696c687b226964223a317d695265736f7572636573816561726e3a726454696d65c11a6b16" +
                "9fc06e53797374656d4d65746164617461a26c4576656e7447726f757049646267316f44656475706c69636174696f" +
                "6e4964626431781a44656475706c69636174696f6e436f6e66696775726174696f6ea17144656475706c6963617469" +
                "6f6e547970656d434f4e54454e545f4241534544",
            h.bodies.single().hex(),
        )
    }

    @Test
    fun fractionalTimeIsAFloatLikeBotocore() = runTest {
        val h = Harness()
        harnessClient(h) { _, req -> allPublished(req) to HttpStatusCode.OK }.putEvents(
            PutEventsRequest(
                ARN,
                listOf(PutEventsEntry(source = "s", detailType = "d", time = Instant.parse("2026-12-07T12:00:00.500Z"))),
            ),
        )
        assertTrue(h.bodies.single().hex().endsWith("6454696d65c1fb41dac5a7f0200000"))
    }

    @Test
    fun putRawEventsMatchesBotocore() = runTest {
        val h = Harness()
        harnessClient(h) { _, req -> allPublished(req) to HttpStatusCode.OK }.putRawEvents(
            PutRawEventsRequest(
                ARN,
                listOf(
                    PutRawEventsEntry(
                        data = hex("01026869"),
                        metadata = mapOf("k" to "v"),
                        systemMetadata = PutRawEventsSystemMetadata("application/octet-stream", eventGroupId = "g1"),
                    ),
                ),
            ),
        )
        assertEquals(
            "a26b4576656e7442757341726e785261726e3a6177733a6576656e74733a75732d776573742d323a313233343536373839" +
                "3031323a6576656e742d62757376322f6f72646572732f6162636465666768696a6b6c6d6e6f707172737475767778" +
                "7967456e747269657381a364446174614401026869684d65746164617461a1616b61766e53797374656d4d6574616461" +
                "7461a26b436f6e74656e745479706578186170706c69636174696f6e2f6f637465742d73747265616d6c4576656e74" +
                "47726f75704964626731",
            h.bodies.single().hex(),
        )
    }

    @Test
    fun addressesTheServiceAndOperationByPath() = runTest {
        val h = Harness()
        harnessClient(h) { _, req -> allPublished(req) to HttpStatusCode.OK }
            .putEvents(PutEventsRequest(ARN, listOf(PutEventsEntry("s", "d"))))

        val request = h.requests.single()
        assertEquals("POST", request.method.value)
        assertEquals("/service/AWSEventsV2/operation/PutEvents", request.url.encodedPath)
        assertEquals("rpc-v2-cbor", request.headers["smithy-protocol"])
        assertEquals("application/cbor", request.headers["Accept"])
        assertEquals("application/cbor", request.body.contentType.toString())
        assertEquals(null, request.headers["X-Amz-Target"])
        val auth = request.headers["Authorization"]!!
        assertTrue("/us-west-2/events/aws4_request" in auth, "signs as `events`, not `eventsv2`: $auth")
    }
}

class ResponseAndErrorTest {

    @Test
    fun decodesResultEntries() = runTest {
        val h = Harness()
        val response = harnessClient(h) { _, _ ->
            encodeCbor(
                cborMapOf(
                    "FailedEntryCount" to 1.toCbor(),
                    "Entries" to CborValue.Array(
                        listOf(
                            cborMapOf(
                                "EventId" to "e1".toCbor(), "SequenceNumber" to "7".toCbor(),
                                "SuccessCode" to "DEDUPLICATED".toCbor(), "Unknown" to 1.toCbor(),
                            ),
                            cborMapOf("ErrorCode" to "InternalException".toCbor(), "ErrorMessage" to "x".toCbor()),
                        ),
                    ),
                ),
            ) to HttpStatusCode.OK
        }.putEvents(PutEventsRequest(ARN, listOf(PutEventsEntry("s", "d"), PutEventsEntry("s", "d"))))

        assertEquals(1, response.failedEntryCount)
        assertEquals(PutEventsResultEntry("e1", "7", PutEventsResultEntry.DEDUPLICATED), response.entries[0])
        assertTrue(response.entries[0].isPublished)
        assertEquals(PutEventsResultEntry(errorCode = "InternalException", errorMessage = "x"), response.entries[1])
    }

    @Test
    fun mapsTypedErrors() = runTest {
        for ((type, status, expected) in listOf(
            Triple("ResourceNotFoundException", HttpStatusCode.NotFound, ResourceNotFoundException::class),
            Triple("InvalidInputException", HttpStatusCode.BadRequest, InvalidInputException::class),
            Triple("InvalidStateException", HttpStatusCode.Conflict, InvalidStateException::class),
            Triple("AccessDeniedException", HttpStatusCode.Forbidden, AccessDeniedException::class),
            Triple("SomethingNew", HttpStatusCode.BadRequest, EventBridgeV2Exception::class),
        )) {
            val failure = assertFailsWith<EventBridgeV2Exception> {
                harnessClient(Harness()) { _, _ -> errorBody(type, "why") to status }
                    .putEvents(PutEventsRequest(ARN, listOf(PutEventsEntry("s", "d"))))
            }
            assertEquals(expected, failure::class)
            assertEquals(type, failure.code)
            assertEquals("why", failure.message)
        }
    }

    @Test
    fun throttlingIsRetriedThenTyped() = runTest {
        val h = Harness()
        assertFailsWith<ThrottlingException> {
            harnessClient(h) { _, _ -> errorBody("ThrottlingException") to HttpStatusCode.TooManyRequests }
                .putEvents(PutEventsRequest(ARN, listOf(PutEventsEntry("s", "d"))))
        }
        assertTrue(h.requests.size > 1)
    }

    @Test
    fun anAmbiguousFailureIsNotRetriedWithoutDeduplication() = runTest {
        val h = Harness()
        assertFailsWith<RuntimeException> {
            harnessClient(h) { _, _ -> throw RuntimeException("read timed out") }
                .putEvents(PutEventsRequest(ARN, listOf(PutEventsEntry("s", "d"))))
        }
        assertEquals(1, h.requests.size, "a replay without deduplication publishes twice")
    }

    @Test
    fun anAmbiguousFailureIsRetriedWhenEveryEntryHasADeduplicationId() = runTest {
        val h = Harness()
        harnessClient(h) { call, req ->
            if (call == 0) throw RuntimeException("read timed out")
            allPublished(req) to HttpStatusCode.OK
        }.putEvents(
            PutEventsRequest(
                ARN,
                listOf(PutEventsEntry("s", "d", systemMetadata = PutEventsSystemMetadata(deduplicationId = "x"))),
            ),
        )
        assertEquals(2, h.requests.size)
    }

    @Test
    fun anAmbiguousRawFailureIsRetriedWithContentBasedDeduplication() = runTest {
        val h = Harness()
        harnessClient(h) { call, req ->
            if (call == 0) throw RuntimeException("read timed out")
            allPublished(req) to HttpStatusCode.OK
        }.putRawEvents(
            PutRawEventsRequest(
                ARN,
                listOf(PutRawEventsEntry(byteArrayOf(1), PutRawEventsSystemMetadata("application/json"))),
                deduplicationConfiguration = DeduplicationConfiguration(DeduplicationType.CONTENT_BASED),
            ),
        )
        assertEquals(2, h.requests.size)
    }

    @Test
    fun oneEntryWithoutAnIdKeepsTheBatchNotIdempotent() = runTest {
        val h = Harness()
        assertFailsWith<RuntimeException> {
            harnessClient(h) { _, _ -> throw RuntimeException("read timed out") }.putEvents(
                PutEventsRequest(
                    ARN,
                    listOf(
                        PutEventsEntry("s", "d", systemMetadata = PutEventsSystemMetadata(deduplicationId = "x")),
                        PutEventsEntry("s", "d"),
                    ),
                ),
            )
        }
        assertEquals(1, h.requests.size)
    }
}

private val NO_WAIT = BatchRetry(RetryConfig(throttlingBaseDelayMillis = 1))

class PutEventsAllTest {

    @Test
    fun chunksByCountAndKeepsOrder() = runTest {
        val h = Harness()
        val results = harnessClient(h) { _, req -> allPublished(req) to HttpStatusCode.OK }
            .putEventsAll(ARN, List(250) { PutEventsEntry("s", "d", detail = "{\"n\":$it}") }, backoff = NO_WAIT)

        assertEquals(listOf(100, 100, 50), h.bodies.indices.map { (h.body(it)["Entries"] as CborValue.Array).items.size })
        assertEquals(250, results.size)
        assertTrue(results.all { it.isPublished })
    }

    @Test
    fun chunksBySize() {
        val half = MAX_REQUEST_BYTES / 2
        assertEquals(listOf(listOf(0, 1), listOf(2)), packChunks(listOf(half, half, 1)))
        assertEquals(listOf(listOf(0), listOf(1)), packChunks(listOf(half + 1, half)))
        assertEquals(emptyList(), packChunks(emptyList()))
    }

    @Test
    fun rejectsAnEntryNoRequestCouldCarryBeforeSending() = runTest {
        val h = Harness()
        val failure = assertFailsWith<InvalidInputException> {
            harnessClient(h) { _, req -> allPublished(req) to HttpStatusCode.OK }.putRawEventsAll(
                ARN,
                listOf(
                    PutRawEventsEntry(byteArrayOf(1), PutRawEventsSystemMetadata("application/json")),
                    PutRawEventsEntry(ByteArray(MAX_REQUEST_BYTES + 1), PutRawEventsSystemMetadata("application/json")),
                ),
            )
        }
        assertTrue("Entry 1" in failure.message!!)
        assertEquals(0, h.requests.size)
    }

    @Test
    fun resubmitsOnlyRetryableEntries() = runTest {
        val h = Harness()
        val results = harnessClient(h) { call, req ->
            if (call == 0) {
                encodeCbor(
                    cborMapOf(
                        "FailedEntryCount" to 1.toCbor(),
                        "Entries" to CborValue.Array(
                            listOf(
                                cborMapOf("EventId" to "a".toCbor()),
                                cborMapOf("ErrorCode" to "ThrottlingException".toCbor()),
                                cborMapOf("EventId" to "c".toCbor()),
                            ),
                        ),
                    ),
                ) to HttpStatusCode.OK
            } else {
                allPublished(req) to HttpStatusCode.OK
            }
        }.putEventsAll(ARN, List(3) { PutEventsEntry("s", "d", detail = "$it") }, backoff = NO_WAIT)

        assertEquals(2, h.requests.size)
        val resent = (h.body(1)["Entries"] as CborValue.Array).items.single() as CborValue.Map
        assertEquals("1".toCbor(), resent["Detail"])
        assertEquals(listOf("a", "id-0", "c"), results.map { it.eventId })
    }

    @Test
    fun aTerminalEntryStopsTheBatchAndNamesItByIndex() = runTest {
        val h = Harness()
        val failure = assertFailsWith<PutEventsPartialFailureException> {
            harnessClient(h) { _, _ ->
                encodeCbor(
                    cborMapOf(
                        "FailedEntryCount" to 1.toCbor(),
                        "Entries" to CborValue.Array(
                            listOf(
                                cborMapOf("EventId" to "a".toCbor()),
                                cborMapOf("ErrorCode" to "MalformedDetail".toCbor()),
                            ),
                        ),
                    ),
                ) to HttpStatusCode.OK
            }.putEventsAll(ARN, List(2) { PutEventsEntry("s", "d") }, backoff = NO_WAIT)
        }
        assertEquals(1, h.requests.size)
        assertEquals(listOf("a"), failure.succeeded.map { it.eventId })
        assertEquals(listOf(1), failure.failed.map { it.index })
        assertEquals("MalformedDetail", failure.failed.single().result.errorCode)
        assertEquals(listOf("a", null), failure.outcomes.map { it?.eventId })
        assertEquals(200, failure.statusCode)
    }

    @Test
    fun givesUpAfterMaxRounds() = runTest {
        val h = Harness()
        val failure = assertFailsWith<PutEventsPartialFailureException> {
            harnessClient(h) { _, _ ->
                encodeCbor(
                    cborMapOf(
                        "FailedEntryCount" to 1.toCbor(),
                        "Entries" to CborValue.Array(listOf(cborMapOf("ErrorCode" to "InternalException".toCbor()))),
                    ),
                ) to HttpStatusCode.OK
            }.putEventsAll(ARN, listOf(PutEventsEntry("s", "d")), maxRounds = 3, backoff = NO_WAIT)
        }
        assertEquals(3, h.requests.size)
        assertEquals(listOf(0), failure.failed.map { it.index })
    }

    @Test
    fun measuresUtf8WithoutEncoding() {
        assertEquals(0, utf8Length(null))
        assertEquals("aé€😀".encodeToByteArray().size, utf8Length("aé€😀"))
    }
}
