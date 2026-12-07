package com.steamstreet.awskt.eventbridgev2

import com.steamstreet.awskt.core.CborValue
import com.steamstreet.awskt.core.arrayOrNull
import com.steamstreet.awskt.core.cborMapOf
import com.steamstreet.awskt.core.longOrNull
import com.steamstreet.awskt.core.textOrNull
import com.steamstreet.awskt.core.toCbor
import kotlin.time.Instant

/*
 * Wire DTOs for the two publishing operations, named after the `eventbridgev2` 2025-05-15 model's
 * shapes. Plain data classes with hand-written CBOR mapping rather than `@Serializable` types: see
 * `aws-core`'s `CborValue` for why the rpcv2 protocol is mapped by hand.
 */

/**
 * One entry in a `PutEvents` request: an EventBridge-shaped event.
 *
 * A subscriber with no transformer receives it in the classic envelope (`source`, `detail-type`,
 * `detail`, ...), so filters written for a v1 bus match it unchanged.
 *
 * @property detail a JSON document carried as a string, as in v1.
 * @property time when the event happened. The bus uses its receive time when this is null.
 */
public data class PutEventsEntry(
    public val source: String,
    public val detailType: String,
    public val detail: String? = null,
    public val resources: List<String>? = null,
    public val time: Instant? = null,
    public val systemMetadata: PutEventsSystemMetadata? = null,
)

/**
 * Ordering and deduplication for one `PutEvents` entry.
 *
 * @property eventGroupId events with the same group are delivered in publish order to a `FIFO`
 *   subscriber. Leave null for unordered events.
 * @property deduplicationId a caller-chosen token. A second publish with the same token inside the
 *   bus's deduplication window is answered `DEDUPLICATED` with the first publish's `EventId`, and
 *   is not delivered again. See [EventBridgeV2.putEvents] on what this does to retries.
 */
public data class PutEventsSystemMetadata(
    public val eventGroupId: String? = null,
    public val deduplicationId: String? = null,
)

/**
 * One entry in a `PutRawEvents` request: an arbitrary payload, delivered as-is.
 *
 * Filters on a raw event match under `data` rather than `detail`. A filter written for `PutEvents`
 * matches nothing here, and that is not an error.
 *
 * @property data the payload bytes, which may be JSON, Avro, Protobuf or anything else.
 * @property metadata caller-defined key-value pairs. Keys may not contain `/`.
 */
public data class PutRawEventsEntry(
    public val data: ByteArray,
    public val systemMetadata: PutRawEventsSystemMetadata,
    public val metadata: Map<String, String>? = null,
) {
    override fun equals(other: Any?): Boolean = other is PutRawEventsEntry &&
        data.contentEquals(other.data) && systemMetadata == other.systemMetadata && metadata == other.metadata

    override fun hashCode(): Int =
        (data.contentHashCode() * 31 + systemMetadata.hashCode()) * 31 + (metadata?.hashCode() ?: 0)
}

/**
 * System metadata for one `PutRawEvents` entry.
 *
 * @property contentType required, and must start `application/`: the bus documents
 *   `application/json`, `application/avro`, `application/protobuf` and `application/octet-stream`.
 */
public data class PutRawEventsSystemMetadata(
    public val contentType: String,
    public val eventGroupId: String? = null,
    public val deduplicationId: String? = null,
)

/** How duplicates are detected across a whole request. */
public enum class DeduplicationType {
    /**
     * By a hash of each entry's content. Use it when the events themselves are unique; set a
     * `deduplicationId` per entry instead when the same content may legitimately be sent twice.
     */
    CONTENT_BASED,
}

/** Request-level deduplication, applied to every entry of the request. */
public data class DeduplicationConfiguration(
    public val deduplicationType: DeduplicationType,
)

/** A `PutEvents` call. At most 100 entries and 1 MB in total. */
public data class PutEventsRequest(
    public val eventBusArn: String,
    public val entries: List<PutEventsEntry>,
    public val deduplicationConfiguration: DeduplicationConfiguration? = null,
)

/** A `PutRawEvents` call. At most 100 entries and 1 MB in total. */
public data class PutRawEventsRequest(
    public val eventBusArn: String,
    public val entries: List<PutRawEventsEntry>,
    public val deduplicationConfiguration: DeduplicationConfiguration? = null,
    public val schemaRegistryConfiguration: SchemaRegistryConfiguration? = null,
)

/**
 * A schema registry the bus validates raw events against.
 *
 * @property registryUri a Glue registry ARN or an `https://` registry URL.
 */
public data class SchemaRegistryConfiguration(
    public val registryUri: String,
    public val confluentPublicRegistryConfiguration: ConfluentPublicRegistryConfiguration? = null,
)

/** The EventBridge connection that authenticates to a Confluent public registry. */
public data class ConfluentPublicRegistryConfiguration(
    public val connectionArn: String,
)

/**
 * The result of a `PutEvents` or `PutRawEvents` call. The two responses have the same shape.
 *
 * **[failedEntryCount] can be non-zero on an HTTP 200**, exactly as in v1: per-entry failures are
 * reported in the body. [putEventsAll] and [putRawEventsAll] act on them.
 */
public data class PutEventsResponse(
    public val failedEntryCount: Int = 0,
    public val entries: List<PutEventsResultEntry> = emptyList(),
)

/**
 * One entry's outcome, at the same index as its request entry.
 *
 * A published entry has an [eventId], a [sequenceNumber] and a [successCode]; a failed one has an
 * [errorCode] and [errorMessage].
 *
 * @property successCode `PUBLISHED`, or `DEDUPLICATED` when the entry repeated one already on the
 *   bus. Both mean the event is on the bus exactly once. A `String` rather than an enum so that a
 *   value added later is not a decoding failure.
 */
public data class PutEventsResultEntry(
    public val eventId: String? = null,
    public val sequenceNumber: String? = null,
    public val successCode: String? = null,
    public val errorCode: String? = null,
    public val errorMessage: String? = null,
) {
    /** Whether the event is on the bus, whether by this publish or an earlier duplicate. */
    public val isPublished: Boolean get() = eventId != null

    public companion object {
        public const val PUBLISHED: String = "PUBLISHED"
        public const val DEDUPLICATED: String = "DEDUPLICATED"
    }
}

// -- CBOR mapping ---------------------------------------------------------------------------------

private fun DeduplicationConfiguration.toCbor(): CborValue =
    cborMapOf("DeduplicationType" to deduplicationType.name.toCbor())

private fun List<String>.toCbor(): CborValue = CborValue.Array(map { it.toCbor() })

internal fun PutEventsRequest.toCbor(): CborValue.Map = cborMapOf(
    "EventBusArn" to eventBusArn.toCbor(),
    "Entries" to CborValue.Array(entries.map { it.toCbor() }),
    "DeduplicationConfiguration" to deduplicationConfiguration?.toCbor(),
)

private fun PutEventsEntry.toCbor(): CborValue = cborMapOf(
    "Source" to source.toCbor(),
    "DetailType" to detailType.toCbor(),
    "Detail" to detail?.toCbor(),
    "Resources" to resources?.toCbor(),
    "Time" to time?.let(CborValue::timestamp),
    "SystemMetadata" to systemMetadata?.let {
        cborMapOf(
            "EventGroupId" to it.eventGroupId?.toCbor(),
            "DeduplicationId" to it.deduplicationId?.toCbor(),
        )
    },
)

internal fun PutRawEventsRequest.toCbor(): CborValue.Map = cborMapOf(
    "EventBusArn" to eventBusArn.toCbor(),
    "Entries" to CborValue.Array(entries.map { it.toCbor() }),
    "DeduplicationConfiguration" to deduplicationConfiguration?.toCbor(),
    "SchemaRegistryConfiguration" to schemaRegistryConfiguration?.let { registry ->
        cborMapOf(
            "RegistryUri" to registry.registryUri.toCbor(),
            "ConfluentPublicRegistryConfiguration" to registry.confluentPublicRegistryConfiguration?.let {
                cborMapOf("ConnectionArn" to it.connectionArn.toCbor())
            },
        )
    },
)

private fun PutRawEventsEntry.toCbor(): CborValue = cborMapOf(
    "Data" to data.toCbor(),
    "Metadata" to metadata?.let { m -> CborValue.Map(m.mapValues { it.value.toCbor() }) },
    "SystemMetadata" to cborMapOf(
        "ContentType" to systemMetadata.contentType.toCbor(),
        "DeduplicationId" to systemMetadata.deduplicationId?.toCbor(),
        "EventGroupId" to systemMetadata.eventGroupId?.toCbor(),
    ),
)

internal fun CborValue.Map.toPutEventsResponse(): PutEventsResponse = PutEventsResponse(
    failedEntryCount = this["FailedEntryCount"].longOrNull?.toInt() ?: 0,
    entries = this["Entries"].arrayOrNull.orEmpty().map { item ->
        val entry = item as? CborValue.Map
        PutEventsResultEntry(
            eventId = entry?.get("EventId").textOrNull,
            sequenceNumber = entry?.get("SequenceNumber").textOrNull,
            successCode = entry?.get("SuccessCode").textOrNull,
            errorCode = entry?.get("ErrorCode").textOrNull,
            errorMessage = entry?.get("ErrorMessage").textOrNull,
        )
    },
)
