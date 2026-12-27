---
name: awskt-events
description: Define, publish and handle EventBridge events in Kotlin with awskt. Use when code uses eventSchema, EventSchema, EventBridgeSubmitter, eventBridgeLambda or EventBridgeFunction, or when adding a domain event, a publisher, or an EventBridge or EventBridge-through-SQS handler to an awskt project.
license: MIT
---

# Events with awskt

An event is a `@Serializable` class and a schema that names its `detail-type`. Publisher and handler
share the schema, so put it in a common module.

```kotlin commonMain
import com.steamstreet.events.EventSchema
import com.steamstreet.events.eventSchema
import kotlinx.serialization.Serializable

@Serializable
data class OrderPlacedEvent(
    val orderId: String,
    val customerId: String,
    val totalCents: Long,
    val couponCode: String? = null,
)

val OrderPlaced: EventSchema<OrderPlacedEvent> = eventSchema("OrderPlaced")
```

Treat a published event as a contract. Add new fields with a default value, and do not rename or
remove a field. For a breaking change, add a new schema with a new type name.

## Publish

Publishing needs the `EventBusArn` and `EventPosterSource` environment variables.

**`post` returns null when EventBridge rejects an event. It does not throw.** Check every result.

```kotlin commonMain
import com.steamstreet.awskt.eventbridge.EventBridge
import com.steamstreet.awskt.eventbridge.PutEventsEntry
import com.steamstreet.awskt.eventbridge.putEventsAll
import com.steamstreet.events.post
import kotlinx.serialization.json.Json

suspend fun publishOrderPlaced(event: OrderPlacedEvent) {
    checkNotNull(OrderPlaced.post(event)) { "OrderPlaced was not published for ${event.orderId}" }
}

/** Any number of events. Throws PutEventsPartialFailureException, naming those that did not publish. */
suspend fun publishAll(eventBridge: EventBridge, bus: String, events: List<OrderPlacedEvent>) {
    eventBridge.putEventsAll(events.map {
        PutEventsEntry(
            eventBusName = bus,
            source = "orders",
            detailType = OrderPlaced.type,
            detail = Json.encodeToString(OrderPlaced.serializer, it),
        )
    })
}
```

- `OrderPlaced.post(list)` on an ordinary bus sends one request, and EventBridge rejects more than 10
  events in a request. Use `putEventsAll`, which splits the list and retries throttled events.
- After a `PutEventsPartialFailureException`, resend only `failed.map { it.first }`. The rest are
  already published.
- The `source` given to `eventSchema(...)` is not used when posting. Set `EventPosterSource`, or pass
  `source` to `post`.
- An `EventBusArn` that names an EventBridge v2 bus (`event-busv2/...`) selects the v2 client with no
  code change. There, `post(list)` accepts any number of events.
- Publish from a DynamoDB stream handler and not from the code that wrote the item. See
  `awskt-handlers`.

## Handle

```kotlin commonMain
import com.steamstreet.aws.lambda.eventbridge.Event
import com.steamstreet.aws.lambda.eventbridge.EventBridgeHandlerConfig
import com.steamstreet.aws.lambda.eventbridge.on

interface Fulfillment {
    /** Must do nothing if [key] was handled before. */
    suspend fun start(key: String, order: OrderPlacedEvent)
}

context(event: Event)
private suspend fun Fulfillment.handle(order: OrderPlacedEvent) =
    start("${event.type}/${order.orderId}", order)

/** The registrations, shared by the native entry point and the tests. */
suspend fun EventBridgeHandlerConfig.fulfillmentHandlers(fulfillment: Fulfillment) {
    on(OrderPlaced) { order -> fulfillment.handle(order) }
}
```

```kotlin nativeMain
import com.steamstreet.aws.lambda.eventbridge.eventBridgeLambda

class WarehouseFulfillment : Fulfillment {
    override suspend fun start(key: String, order: OrderPlacedEvent) = TODO("your work")
}

fun main() {
    val fulfillment = WarehouseFulfillment()
    eventBridgeLambda(batchSqs = true) { fulfillmentHandlers(fulfillment) }
}
```

`eventBridgeLambda` accepts an event from a rule directly, and a batch of events that a rule sent
through an SQS queue. Prefer the queue for real work, because it gives you a dead-letter queue and
controls concurrency.

- **With a queue, set `batchSqs = true` and `ReportBatchItemFailures` on the event source mapping, or
  neither.** With only `batchSqs`, failed events are deleted from the queue.
- Throw to report a failure. Do not catch and log.
- **Do not use `Event.id` to detect duplicates.** A stream handler that is retried publishes the event
  again, and EventBridge gives it a new id. Build the key from the business fact: the event type and the
  id of the thing it happened to. If the fact can happen more than once to the same thing, put
  something in the event that tells the occurrences apart, such as the item's version.
- `Event.messageId` identifies the SQS message, and is null without a queue. It is not a key either.
- An event with no registered handler counts as a success. Keep the rule's `detail-type` list the
  same as the registrations.
- Each event's detail is written to the log. Set `logEventProcessing = false` as the first line of
  the handler block when events hold personal data.

## On the JVM

Implement `EventBridgeFunction` and use the same registrations. `batchRetries` is its name for
`batchSqs`.

```kotlin jvmMain
import com.amazonaws.services.lambda.runtime.Context
import com.amazonaws.services.lambda.runtime.RequestStreamHandler
import com.steamstreet.aws.lambda.eventbridge.EventBridgeFunction
import com.steamstreet.aws.lambda.eventbridge.EventBridgeHandlerConfig
import java.io.InputStream
import java.io.OutputStream

class FulfillmentFunction(private val fulfillment: Fulfillment) : EventBridgeFunction, RequestStreamHandler {
    override val batchRetries: Boolean = true

    override suspend fun EventBridgeHandlerConfig.onEvent() = fulfillmentHandlers(fulfillment)

    override fun handleRequest(input: InputStream, output: OutputStream, context: Context) =
        execute(input, output, context)
}
```

Lambda creates the class itself, so add a no-argument constructor that builds the dependencies.
