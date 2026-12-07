package com.steamstreet.awskt.eventbridgev2

import com.steamstreet.awskt.core.AwsServiceException

/**
 * Base for every EventBridge v2 failure.
 *
 * Extends `aws-core`'s [AwsServiceException] so every failure carries `code`, `statusCode` and the
 * request ids. [cause] is the transport-level exception this was rebuilt from, and carries the
 * stack trace of the call that failed.
 */
public open class EventBridgeV2Exception(
    code: String?,
    message: String?,
    statusCode: Int,
    requestId: String? = null,
    extendedRequestId: String? = null,
    cause: Throwable? = null,
) : AwsServiceException(code, message, statusCode, requestId, extendedRequestId, cause)

/** The event bus does not exist, or is not visible to the caller. */
public class ResourceNotFoundException(
    message: String?,
    statusCode: Int,
    requestId: String? = null,
    extendedRequestId: String? = null,
    cause: Throwable? = null,
) : EventBridgeV2Exception("ResourceNotFoundException", message, statusCode, requestId, extendedRequestId, cause)

/**
 * The request was rejected as malformed: a bad ARN, too many entries, or a request over 1 MB.
 *
 * The v2 API's name for what v1 calls `ValidationException`. Also raised locally, before anything
 * is sent, by [putEventsAll] and [putRawEventsAll] for an entry that could never fit in a request.
 */
public class InvalidInputException(
    message: String?,
    statusCode: Int,
    requestId: String? = null,
    extendedRequestId: String? = null,
    cause: Throwable? = null,
) : EventBridgeV2Exception("InvalidInputException", message, statusCode, requestId, extendedRequestId, cause)

/** The bus is not in a state that accepts events, such as one still `CREATING`. */
public class InvalidStateException(
    message: String?,
    statusCode: Int,
    requestId: String? = null,
    extendedRequestId: String? = null,
    cause: Throwable? = null,
) : EventBridgeV2Exception("InvalidStateException", message, statusCode, requestId, extendedRequestId, cause)

/** No permission to publish, or the bus's KMS key cannot be used. */
public class AccessDeniedException(
    message: String?,
    statusCode: Int,
    requestId: String? = null,
    extendedRequestId: String? = null,
    cause: Throwable? = null,
) : EventBridgeV2Exception("AccessDeniedException", message, statusCode, requestId, extendedRequestId, cause)

/**
 * The whole request was throttled, after `aws-core`'s own retries.
 *
 * A batch that is only partly throttled raises nothing: it returns 200 with per-entry error codes.
 * See [PutEventsResponse.failedEntryCount].
 */
public class ThrottlingException(
    message: String?,
    statusCode: Int,
    requestId: String? = null,
    extendedRequestId: String? = null,
    cause: Throwable? = null,
) : EventBridgeV2Exception("ThrottlingException", message, statusCode, requestId, extendedRequestId, cause)

/**
 * A batch that [putEventsAll] or [putRawEventsAll] could not publish in full.
 *
 * The code is the synthetic `"PutEventsPartialFailure"` and the status is **200**, because that is
 * what happened: the bus answered 200 and reported the failures per entry. The same shape as
 * `aws-eventbridge`'s exception of the same name, except that the failures are named by **index**
 * into the caller's list rather than by entry. That lets one exception serve both `PutEvents` and
 * `PutRawEvents`, whose entry types differ.
 *
 * **[succeeded] entries are published and cannot be taken back.** Republishing the original list
 * delivers them again, unless the entries carry deduplication IDs and the republish lands inside
 * the bus's deduplication window. Republish `failed.map { entries[it.index] }` instead.
 *
 * @property succeeded every published entry's result, in request order.
 * @property failed every entry that was **not** published, with the last result seen for it.
 * @property outcomes one slot per entry of the caller's list, by index: the last result seen for
 *   it, or null for an entry in a later chunk that was never sent. An entry is published exactly
 *   when its slot is non-null and [PutEventsResultEntry.isPublished].
 */
public class PutEventsPartialFailureException(
    public val succeeded: List<PutEventsResultEntry>,
    public val failed: List<FailedEntry>,
    public val outcomes: List<PutEventsResultEntry?>,
    message: String?,
    statusCode: Int,
    requestId: String? = null,
) : EventBridgeV2Exception("PutEventsPartialFailure", message, statusCode, requestId)

/** One unpublished entry of a batch: its position in the caller's list, and why. */
public data class FailedEntry(
    public val index: Int,
    public val result: PutEventsResultEntry,
)

/**
 * Maps `aws-core`'s protocol-level exception onto this module's hierarchy. Unknown codes fall
 * through to [EventBridgeV2Exception], so an operation added through the extension seam still gets
 * a typed failure.
 */
internal inline fun <T> mapErrors(block: () -> T): T = try {
    block()
} catch (e: AwsServiceException) {
    throw when (e.code) {
        "ResourceNotFoundException" ->
            ResourceNotFoundException(e.message, e.statusCode, e.requestId, e.extendedRequestId, e)

        "InvalidInputException" ->
            InvalidInputException(e.message, e.statusCode, e.requestId, e.extendedRequestId, e)

        "InvalidStateException" ->
            InvalidStateException(e.message, e.statusCode, e.requestId, e.extendedRequestId, e)

        "AccessDeniedException" ->
            AccessDeniedException(e.message, e.statusCode, e.requestId, e.extendedRequestId, e)

        "ThrottlingException" ->
            ThrottlingException(e.message, e.statusCode, e.requestId, e.extendedRequestId, e)

        else -> EventBridgeV2Exception(e.code, e.message, e.statusCode, e.requestId, e.extendedRequestId, e)
    }
}
