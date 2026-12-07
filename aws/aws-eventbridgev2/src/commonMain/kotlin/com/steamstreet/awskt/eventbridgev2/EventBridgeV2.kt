package com.steamstreet.awskt.eventbridgev2

import com.steamstreet.awskt.core.AwsCallObserver
import com.steamstreet.awskt.core.AwsCredentialsProvider
import com.steamstreet.awskt.core.AwsHttpTimeouts
import com.steamstreet.awskt.core.AwsProtocol
import com.steamstreet.awskt.core.AwsServiceClient
import com.steamstreet.awskt.core.OperationSafety
import com.steamstreet.awskt.core.RetryConfig
import com.steamstreet.awskt.core.awsHttpClient
import com.steamstreet.awskt.core.callCbor
import com.steamstreet.awskt.core.defaultCredentialsProvider
import com.steamstreet.awskt.core.resolveEndpoint
import com.steamstreet.awskt.core.resolveRegion
import io.ktor.client.HttpClient

/**
 * EventBridge v2's Smithy RPC v2 CBOR dialect.
 *
 * The endpoint prefix is `eventsv2` but the **signing name is `events`**, the same as v1's. Signing
 * as `eventsv2` is a signature mismatch on every call, which is why both are named here.
 */
public val EVENTBRIDGE_V2_PROTOCOL: AwsProtocol =
    AwsProtocol.rpcV2Cbor(endpointPrefix = "eventsv2", signingName = "events")

/** The Smithy service shape name, which addresses every call: `/service/AWSEventsV2/operation/...`. */
public const val EVENTBRIDGE_V2_SERVICE: String = "AWSEventsV2"

/**
 * A client for EventBridge's **v2 event bus** — the "custom event bus" of late 2026, with ordering,
 * deduplication, retention and replay — which the AWS CLI calls `eventsv2`.
 *
 * It is a different API from v1's, not a new version of it: a separate endpoint
 * (`eventsv2.<region>.amazonaws.com`), a separate wire protocol (CBOR rather than JSON), buses
 * addressed by ARN rather than by name, and up to 100 entries per publish rather than 10. A v1
 * client cannot publish to a v2 bus, so this is a module of its own rather than a mode of
 * `aws-eventbridge`.
 *
 * Like `aws-eventbridge`, this ships the **data plane** only: publishing. Creating buses and
 * subscribers is infrastructure work for CloudFormation or the CLI. An operation it does not ship
 * can be added downstream through [client] with `callCbor`, with the same signing, retry and error
 * handling as these.
 */
public interface EventBridgeV2 : AutoCloseable {
    /** The signed transport. Public because it is the extension seam. */
    public val client: AwsServiceClient

    /**
     * One raw `PutEvents` call: at most 100 entries and 1 MB, with per-entry failures reported in
     * an HTTP 200 for the caller to handle. Most callers want [putEventsAll].
     *
     * ### Retries
     *
     * Without deduplication this is `NOT_IDEMPOTENT`, as in v1: a publish whose response was lost
     * may have landed, and replaying it delivers every entry twice. So an ambiguous transport
     * failure is surfaced, not retried.
     *
     * **With deduplication the call is retried like a read.** When the request sets
     * [DeduplicationType.CONTENT_BASED], or *every* entry carries a `deduplicationId`, a replay
     * inside the bus's deduplication window is answered `DEDUPLICATED` and delivers nothing new.
     * The window is minutes and `aws-core`'s retry budget is seconds, so the replay always falls
     * inside it. This is the main thing v2 gives a publisher that v1 could not.
     */
    public suspend fun putEvents(request: PutEventsRequest): PutEventsResponse

    /**
     * One raw `PutRawEvents` call. The same limits, response and retry rules as [putEvents].
     * Most callers want [putRawEventsAll].
     */
    public suspend fun putRawEvents(request: PutRawEventsRequest): PutEventsResponse
}

/** Configuration for [EventBridgeV2]. The same options as `aws-eventbridge`'s `EventBridgeConfig`. */
public class EventBridgeV2Config {
    public var region: String? = null
    public var endpointUrl: String? = null
    public var credentialsProvider: AwsCredentialsProvider? = null

    /** A client to send on. Supplying one bypasses [caInfo] and [httpTimeouts]. */
    public var httpClient: HttpClient? = null
    public var retryConfig: RetryConfig = RetryConfig()

    /** CA bundle for the native Curl engine. Null uses the system trust store. */
    public var caInfo: String? = null

    /** Per-attempt time limits for the client this factory builds. Ignored when [httpClient] is set. */
    public var httpTimeouts: AwsHttpTimeouts = AwsHttpTimeouts()

    /** Notified of every attempt, retry decision and give-up. Null means no instrumentation. */
    public var observer: AwsCallObserver? = null
}

/**
 * Builds an EventBridge v2 client.
 *
 * The endpoint is the regional `https://eventsv2.<region>.amazonaws.com`, or `AWS_ENDPOINT_URL_EVENTSV2`
 * / [EventBridgeV2Config.endpointUrl] when set. The AWS SDKs may instead route to an account-specific
 * host (`<account>.eventsv2.<region>.amazonaws.com`); the regional host is the documented fallback
 * of the same endpoint rules and serves every bus in the region.
 */
public fun EventBridgeV2(configure: EventBridgeV2Config.() -> Unit = {}): EventBridgeV2 {
    val config = EventBridgeV2Config().apply(configure)
    val region = resolveRegion(config.region)
    val httpClient = config.httpClient ?: awsHttpClient(config.caInfo, config.httpTimeouts)
    return DefaultEventBridgeV2(
        client = AwsServiceClient(
            httpClient = httpClient,
            credentialsProvider = config.credentialsProvider ?: defaultCredentialsProvider(),
            endpoint = resolveEndpoint("eventsv2", region, config.endpointUrl),
            region = region,
            protocol = EVENTBRIDGE_V2_PROTOCOL,
            retryConfig = config.retryConfig,
            observer = config.observer,
        ),
        ownsHttpClient = config.httpClient == null,
        httpClient = httpClient,
    )
}

internal class DefaultEventBridgeV2(
    override val client: AwsServiceClient,
    private val ownsHttpClient: Boolean = false,
    private val httpClient: HttpClient? = null,
) : EventBridgeV2 {

    override suspend fun putEvents(request: PutEventsRequest): PutEventsResponse = mapErrors {
        val safety = publishSafety(
            request.deduplicationConfiguration,
            request.entries.all { it.systemMetadata?.deduplicationId != null },
        )
        client.callCbor(EVENTBRIDGE_V2_SERVICE, "PutEvents", request.toCbor(), safety).toPutEventsResponse()
    }

    override suspend fun putRawEvents(request: PutRawEventsRequest): PutEventsResponse = mapErrors {
        val safety = publishSafety(
            request.deduplicationConfiguration,
            request.entries.all { it.systemMetadata.deduplicationId != null },
        )
        client.callCbor(EVENTBRIDGE_V2_SERVICE, "PutRawEvents", request.toCbor(), safety).toPutEventsResponse()
    }

    override fun close() {
        if (ownsHttpClient) httpClient?.close()
    }
}

/** See [EventBridgeV2.putEvents]: a deduplicated publish is safe to replay, any other is not. */
internal fun publishSafety(
    deduplication: DeduplicationConfiguration?,
    everyEntryHasDeduplicationId: Boolean,
): OperationSafety =
    if (deduplication != null || everyEntryHasDeduplicationId) OperationSafety.IDEMPOTENT
    else OperationSafety.NOT_IDEMPOTENT
