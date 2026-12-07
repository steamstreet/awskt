package com.steamstreet.events

import com.steamstreet.awskt.core.AwsServiceClient
import com.steamstreet.awskt.eventbridgev2.DeduplicationConfiguration
import com.steamstreet.awskt.eventbridgev2.DeduplicationType
import com.steamstreet.awskt.eventbridgev2.EventBridgeV2
import com.steamstreet.awskt.eventbridgev2.PutEventsRequest
import com.steamstreet.awskt.eventbridgev2.PutEventsResponse
import com.steamstreet.awskt.eventbridgev2.PutEventsResultEntry
import com.steamstreet.awskt.eventbridgev2.PutRawEventsRequest
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val V2_ARN = "arn:aws:events:us-west-2:123456789012:event-busv2/orders/abcdefghijklmnopqrstuvwxy"

/** Answers each `PutEvents` with [answer], recording every request. */
private class FakeEventBridgeV2(
    val answer: (call: Int, request: PutEventsRequest) -> List<PutEventsResultEntry>,
) : EventBridgeV2 {
    val requests = mutableListOf<PutEventsRequest>()
    override val client: AwsServiceClient get() = throw UnsupportedOperationException()

    override suspend fun putEvents(request: PutEventsRequest): PutEventsResponse {
        val results = answer(requests.size, request)
        requests += request
        return PutEventsResponse(results.count { !it.isPublished }, results)
    }

    override suspend fun putRawEvents(request: PutRawEventsRequest): PutEventsResponse =
        throw UnsupportedOperationException()

    override fun close() {}
}

private fun published(request: PutEventsRequest) =
    request.entries.indices.map { PutEventsResultEntry(eventId = "id-$it", successCode = "PUBLISHED") }

private data class TestEvent(override val type: String, override val detail: String?, override val source: String?) : Event

class EventBridgeV2SubmitterTest {

    @Test
    fun postsOneEventToTheBusArn() = runTest {
        val fake = FakeEventBridgeV2 { _, r -> published(r) }
        val id = EventBridgeV2Submitter(V2_ARN, "app.orders", fake).post("OrderPlaced", """{"id":1}""")

        assertEquals("id-0", id)
        val request = fake.requests.single()
        assertEquals(V2_ARN, request.eventBusArn)
        val entry = request.entries.single()
        assertEquals("app.orders", entry.source)
        assertEquals("OrderPlaced", entry.detailType)
        assertEquals("""{"id":1}""", entry.detail)
        assertNull(request.deduplicationConfiguration)
    }

    @Test
    fun anEventsOwnSourceWins() = runTest {
        val fake = FakeEventBridgeV2 { _, r -> published(r) }
        EventBridgeV2Submitter(V2_ARN, "default", fake).post(listOf(TestEvent("T", "{}", "custom"), TestEvent("T", "{}", null)))
        assertEquals(listOf("custom", "default"), fake.requests.single().entries.map { it.source })
    }

    @Test
    fun postsMoreThanTenEventsInOneCall() = runTest {
        val fake = FakeEventBridgeV2 { _, r -> published(r) }
        val ids = EventBridgeV2Submitter(V2_ARN, "s", fake).post(List(150) { TestEvent("T", "{}", null) })
        assertEquals(150, ids.size)
        assertTrue(ids.all { it != null })
        assertEquals(listOf(100, 50), fake.requests.map { it.entries.size })
    }

    @Test
    fun passesDeduplicationThrough() = runTest {
        val fake = FakeEventBridgeV2 { _, r -> published(r) }
        val config = DeduplicationConfiguration(DeduplicationType.CONTENT_BASED)
        EventBridgeV2Submitter(V2_ARN, "s", fake, config).post("T", "{}")
        assertEquals(config, fake.requests.single().deduplicationConfiguration)
    }

    /** The v1 contract: an event that did not publish is a null, not an exception. */
    @Test
    fun aRejectedEventIsANullAndTheRestKeepTheirIds() = runTest {
        val fake = FakeEventBridgeV2 { _, _ ->
            listOf(
                PutEventsResultEntry(eventId = "a"),
                PutEventsResultEntry(errorCode = "MalformedDetail", errorMessage = "bad"),
                PutEventsResultEntry(eventId = "c"),
            )
        }
        val ids = EventBridgeV2Submitter(V2_ARN, "s", fake).post(List(3) { TestEvent("T", "{}", null) })
        assertEquals(listOf("a", null, "c"), ids)
    }

    @Test
    fun eventsInChunksThatWereNeverSentAreNulls() = runTest {
        val fake = FakeEventBridgeV2 { call, r ->
            if (call == 0) published(r).toMutableList().also { it[0] = PutEventsResultEntry(errorCode = "MalformedDetail") }
            else published(r)
        }
        val ids = EventBridgeV2Submitter(V2_ARN, "s", fake).post(List(120) { TestEvent("T", "{}", null) })
        assertEquals(1, fake.requests.size, "the batch stops at a non-retryable failure")
        assertNull(ids[0])
        assertEquals("id-1", ids[1])
        assertTrue(ids.drop(100).all { it == null })
    }

    @Test
    fun anEmptyBatchSendsNothing() = runTest {
        val fake = FakeEventBridgeV2 { _, r -> published(r) }
        assertEquals(emptyList(), EventBridgeV2Submitter(V2_ARN, "s", fake).post(emptyList()))
        assertTrue(fake.requests.isEmpty())
    }

    @Test
    fun recognisesV2BusArns() {
        assertTrue(isEventBridgeV2BusArn(V2_ARN))
        assertTrue(isEventBridgeV2BusArn("arn:aws-us-gov:events:us-gov-west-1:123456789012:event-busv2/b/abc"))
        assertFalse(isEventBridgeV2BusArn("arn:aws:events:us-west-2:123456789012:event-bus/orders"))
        assertFalse(isEventBridgeV2BusArn("orders"))
        assertFalse(isEventBridgeV2BusArn("event-busv2/orders"))
    }
}
