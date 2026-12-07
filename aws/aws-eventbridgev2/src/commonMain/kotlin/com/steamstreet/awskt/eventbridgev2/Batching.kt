package com.steamstreet.awskt.eventbridgev2

import com.steamstreet.awskt.core.BatchRetry

/** Both publishing operations accept at most this many entries per request. */
internal const val MAX_ENTRIES_PER_REQUEST: Int = 100

/** Both publishing operations reject a request whose entries total more than this. */
internal const val MAX_REQUEST_BYTES: Int = 1_048_576

/**
 * The per-entry `ErrorCode`s treated as worth resubmitting.
 *
 * **An assumption, not a documented list.** The v2 API reference does not enumerate per-entry
 * codes (as of 2026-12). These are the throttling and internal-fault names the v2 API uses for
 * whole-request errors, plus v1's per-entry `InternalFailure`. Any other code is taken to describe
 * the entry itself, which a byte-for-byte resubmission would fail identically.
 */
private val RETRYABLE_ENTRY_ERROR_CODES: Set<String> = setOf(
    "ThrottlingException",
    "InternalException",
    "InternalFailure",
)

/**
 * `PutEvents` for a batch of any size: packed into requests of at most 100 entries and 1 MB, with
 * retryable per-entry failures resubmitted.
 *
 * The same contract as `aws-eventbridge`'s `putEventsAll` — read its KDoc for the terminal-failure
 * rule and the per-chunk backoff budget — with two differences. Chunks are packed by **size** as
 * well as count, because v2's 1 MB limit is on the whole request rather than per entry. And a
 * failure names entries by index; see [PutEventsPartialFailureException].
 *
 * ### Ordering
 *
 * Entries are sent in order, and a chunk is not sent until the one before it is fully published.
 * **Within a chunk, a resubmitted entry lands after entries that followed it.** If entries share an
 * `eventGroupId` and order within the group matters, a retried entry can arrive at a `FIFO`
 * subscriber out of order. Callers that need strict order should publish each group's entries with
 * [EventBridgeV2.putEvents] and stop at the first failure.
 *
 * @param deduplicationConfiguration applied to every request this sends.
 * @return one result per entry, in request order. Only returned when every entry was published,
 *   which includes `DEDUPLICATED`.
 * @throws InvalidInputException before anything is sent, if one entry alone is over 1 MB.
 * @throws PutEventsPartialFailureException if any entry could not be published.
 */
public suspend fun EventBridgeV2.putEventsAll(
    eventBusArn: String,
    entries: List<PutEventsEntry>,
    deduplicationConfiguration: DeduplicationConfiguration? = null,
    maxRounds: Int = 10,
    backoff: BatchRetry = BatchRetry.Default,
): List<PutEventsResultEntry> = publishAll(entries, PutEventsEntry::estimatedSize, maxRounds, backoff) { chunk ->
    putEvents(PutEventsRequest(eventBusArn, chunk, deduplicationConfiguration))
}

/** [putEventsAll] for `PutRawEvents`. The same packing, retry and failure rules. */
public suspend fun EventBridgeV2.putRawEventsAll(
    eventBusArn: String,
    entries: List<PutRawEventsEntry>,
    deduplicationConfiguration: DeduplicationConfiguration? = null,
    schemaRegistryConfiguration: SchemaRegistryConfiguration? = null,
    maxRounds: Int = 10,
    backoff: BatchRetry = BatchRetry.Default,
): List<PutEventsResultEntry> = publishAll(entries, PutRawEventsEntry::estimatedSize, maxRounds, backoff) { chunk ->
    putRawEvents(PutRawEventsRequest(eventBusArn, chunk, deduplicationConfiguration, schemaRegistryConfiguration))
}

/**
 * The shared loop. [send] publishes one chunk; everything else is identical for the two operations.
 */
private suspend fun <E> publishAll(
    entries: List<E>,
    sizeOf: (E) -> Int,
    maxRounds: Int,
    backoff: BatchRetry,
    send: suspend (List<E>) -> PutEventsResponse,
): List<PutEventsResultEntry> {
    val sizes = entries.mapIndexed { index, entry ->
        sizeOf(entry).also { size ->
            if (size > MAX_REQUEST_BYTES) {
                throw InvalidInputException(
                    "Entry $index is about $size bytes, over the $MAX_REQUEST_BYTES byte limit for a " +
                        "whole request, so no request could carry it.",
                    400,
                )
            }
        }
    }

    val outcomes = arrayOfNulls<PutEventsResultEntry>(entries.size)

    for (chunk in packChunks(sizes)) {
        var pending: List<Int> = chunk
        var round = 0
        var slept = 0L

        while (true) {
            val results = send(pending.map { entries[it] }).entries

            val retryable = mutableListOf<Int>()
            val terminal = mutableListOf<Int>()
            pending.forEachIndexed { position, index ->
                // A response shorter than the request is treated as failed for the missing tail,
                // the only reading that cannot invent an EventId.
                val result = results.getOrNull(position) ?: MISSING_RESULT_ENTRY
                outcomes[index] = result
                when {
                    result.isPublished -> Unit
                    result.errorCode in RETRYABLE_ENTRY_ERROR_CODES -> retryable += index
                    else -> terminal += index
                }
            }

            if (terminal.isNotEmpty()) {
                throw partialFailure(
                    outcomes, terminal + retryable,
                    "The bus rejected ${terminal.size} ${plural(terminal.size, "entry", "entries")} with a " +
                        "non-retryable error (${terminal.joinToString { outcomes[it]?.errorCode ?: "unknown" }}); " +
                        "resubmitting them would fail identically, so the batch was stopped.",
                )
            }
            if (retryable.isEmpty()) break

            if (++round >= maxRounds) {
                throw partialFailure(
                    outcomes, retryable,
                    "${retryable.size} retryable per-entry ${plural(retryable.size, "failure", "failures")} " +
                        "remained after $maxRounds rounds.",
                )
            }
            slept = backoff.awaitResubmit(round - 1, slept) ?: throw partialFailure(
                outcomes, retryable,
                "${retryable.size} retryable per-entry ${plural(retryable.size, "failure", "failures")} " +
                    "remained after $round rounds and ${slept}ms of backoff, which exhausted the " +
                    "${backoff.config.maxTotalRetryDuration} budget.",
            )
            pending = retryable
        }
    }

    return outcomes.requireNoNulls().toList()
}

/**
 * Splits entry indices into consecutive runs of at most [MAX_ENTRIES_PER_REQUEST] entries and
 * [MAX_REQUEST_BYTES] estimated bytes. Order is preserved; every size is already known to fit alone.
 */
internal fun packChunks(sizes: List<Int>): List<List<Int>> {
    val chunks = mutableListOf<List<Int>>()
    var current = mutableListOf<Int>()
    var bytes = 0L
    sizes.forEachIndexed { index, size ->
        if (current.size == MAX_ENTRIES_PER_REQUEST || bytes + size > MAX_REQUEST_BYTES) {
            chunks += current
            current = mutableListOf()
            bytes = 0
        }
        current += index
        bytes += size
    }
    if (current.isNotEmpty()) chunks += current
    return chunks
}

private fun plural(count: Int, one: String, many: String): String = if (count == 1) one else many

private val MISSING_RESULT_ENTRY = PutEventsResultEntry(
    errorCode = "MissingResultEntry",
    errorMessage = "The bus returned fewer result entries than the request had entries.",
)

private fun partialFailure(
    outcomes: Array<PutEventsResultEntry?>,
    failedIndices: List<Int>,
    message: String,
): PutEventsPartialFailureException = PutEventsPartialFailureException(
    succeeded = outcomes.filterNotNull().filter { it.isPublished },
    failed = failedIndices.sorted().map { FailedEntry(it, outcomes[it] ?: MISSING_RESULT_ENTRY) },
    outcomes = outcomes.toList(),
    message = message,
    statusCode = 200,
)

/**
 * An entry's share of the 1 MB request limit.
 *
 * The API reference says the limit counts the payload and, for raw events, metadata keys and
 * values; it gives no exact formula for the rest. This counts the UTF-8 bytes of every string the
 * entry carries, plus 8 for a timestamp, which is close to what goes on the wire. A chunk this
 * packs near the limit is still decided by the bus.
 */
internal fun PutEventsEntry.estimatedSize(): Int =
    utf8Length(source) + utf8Length(detailType) + utf8Length(detail) +
        (resources?.sumOf { utf8Length(it) } ?: 0) +
        (if (time != null) 8 else 0) +
        utf8Length(systemMetadata?.eventGroupId) + utf8Length(systemMetadata?.deduplicationId)

internal fun PutRawEventsEntry.estimatedSize(): Int =
    data.size +
        (metadata?.entries?.sumOf { utf8Length(it.key) + utf8Length(it.value) } ?: 0) +
        utf8Length(systemMetadata.contentType) + utf8Length(systemMetadata.eventGroupId) +
        utf8Length(systemMetadata.deduplicationId)

/** UTF-8 byte length without materialising the bytes. The same as `aws-eventbridge`'s. */
internal fun utf8Length(value: String?): Int {
    if (value == null) return 0
    var length = 0
    var i = 0
    while (i < value.length) {
        val c = value[i]
        length += when {
            c.code < 0x80 -> 1
            c.code < 0x800 -> 2
            c.isHighSurrogate() && i + 1 < value.length && value[i + 1].isLowSurrogate() -> {
                i++
                4
            }

            else -> 3
        }
        i++
    }
    return length
}
