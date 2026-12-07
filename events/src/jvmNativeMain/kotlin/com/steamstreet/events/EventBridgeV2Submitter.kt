package com.steamstreet.events

import com.steamstreet.awskt.eventbridgev2.DeduplicationConfiguration
import com.steamstreet.awskt.eventbridgev2.EventBridgeV2
import com.steamstreet.awskt.eventbridgev2.PutEventsEntry
import com.steamstreet.awskt.eventbridgev2.PutEventsPartialFailureException
import com.steamstreet.awskt.eventbridgev2.PutEventsResultEntry
import com.steamstreet.awskt.eventbridgev2.putEventsAll
import com.steamstreet.awskt.logging.`is`
import com.steamstreet.awskt.logging.log

/**
 * Posts to an EventBridge **v2** event bus (`eventsv2`), the counterpart of [EventBridgeSubmitter].
 *
 * [poster] picks this one when `EventBusArn` names a v2 bus (`...:event-busv2/<name>/<id>`), so a
 * service moves to a v2 bus by changing that variable and nothing else.
 *
 * Events go out as `PutEvents` entries, so a subscriber with no transformer receives the classic
 * envelope (`source`, `detail-type`, `detail`) and `lambda-eventbridge` handlers read them as before.
 *
 * ### Differences from [EventBridgeSubmitter]
 *
 * - A batch of any size is accepted: it goes through [putEventsAll], which packs requests by 100
 *   entries and 1 MB and resubmits throttled entries with backoff. [EventBridgeSubmitter] sends one
 *   raw `PutEvents`, which v1 rejects above 10 entries.
 * - The contract is otherwise the same: an event that could not be published is a **null** in the
 *   returned list, and is logged, rather than an exception. Whole-request failures (a missing bus,
 *   no permission) still throw, as they do in v1.
 *
 * @param busArn the v2 bus's ARN. v2 buses are addressed by ARN only.
 * @param deduplicationConfiguration applied to every publish. `CONTENT_BASED` makes a republished
 *   event a no-op inside the bus's deduplication window, and lets the client retry a publish whose
 *   response was lost. See `EventBridgeV2.putEvents`.
 */
public class EventBridgeV2Submitter(
    private val busArn: String,
    private val source: String,
    private val eventBridge: EventBridgeV2 = EventBridgeV2(),
    private val deduplicationConfiguration: DeduplicationConfiguration? = null,
) : ApplicationEventPoster {

    override suspend fun post(eventType: String, eventDetail: String, source: String?): String? =
        publish(listOf(entry(eventType, eventDetail, source))).single()

    override suspend fun post(events: Collection<Event>): List<String?> =
        publish(events.map { entry(it.type, it.detail, it.source) })

    private fun entry(type: String, detail: String?, source: String?) = PutEventsEntry(
        source = source ?: this.source,
        detailType = type,
        detail = detail,
    )

    private suspend fun publish(entries: List<PutEventsEntry>): List<String?> {
        if (entries.isEmpty()) return emptyList()
        return try {
            eventBridge.putEventsAll(busArn, entries, deduplicationConfiguration).map { it.eventId }
        } catch (failure: PutEventsPartialFailureException) {
            // Entries after the failure that stopped the batch were never sent: their slots are
            // null and they report as unpublished, which is what they are.
            failure.outcomes.map { outcome ->
                if (outcome?.isPublished == true) outcome.eventId else {
                    logFailure(outcome)
                    null
                }
            }
        }
    }

    private suspend fun logFailure(outcome: PutEventsResultEntry?) {
        log.warning("Unable to publish event") {
            "errorCode" `is` (outcome?.errorCode ?: "NotSent")
            "errorMessage" `is` (outcome?.errorMessage ?: "an earlier entry's failure stopped the batch")
        }
    }
}

/** Whether [arn] names an EventBridge v2 bus, which [poster] then publishes to with [EventBridgeV2Submitter]. */
public fun isEventBridgeV2BusArn(arn: String): Boolean =
    arn.startsWith("arn:") && arn.split(':', limit = 6).getOrNull(5)?.startsWith("event-busv2/") == true
