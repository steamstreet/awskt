---
name: awskt-handlers
description: Write AWS Lambda handlers in Kotlin with awskt for HTTP APIs (Ktor routing), DynamoDB streams and SQS queues, native first. Use when adding or changing a Lambda entry point, handling batch failures and retries, making a handler idempotent, or publishing events from a DynamoDB stream. For EventBridge handlers use awskt-events.
license: MIT
---

# Lambda handlers with awskt

Put the handler in `commonMain` and a short `main` in `nativeMain`. Create clients once, in `main` or
in `initialize`.

| Source | Native entry point | Function to call in tests |
|---|---|---|
| HTTP API (payload 2.0, the default) | `apiGatewayV2KtorLambda` | `APIGatewayV2KtorServer(module).processRequest` |
| REST API (payload 1.0) | `apiGatewayKtorLambda` | `APIGatewayKtorServer(module).processRequest` |
| DynamoDB stream | `dynamoKtStreamLambda` | call the handler function |
| SQS queue | `sqsBatchLambda` | `SQSEvent.processBatch` |
| EventBridge, direct or through SQS | `eventBridgeLambda` | `processEventBridgePayload` |
| Anything else | `nativeLambdaIO`, `nativeLambdaInput` | call the handler function |

## Rules for every handler

1. **Throw to report a failure.** A handler that catches an exception and returns has told Lambda that
   the record succeeded, and it will not be delivered again.
2. **Expect the same work twice.** Store a marker in the same transaction as the work, as `applyPayment`
   in the `awskt-dynamodb` skill does. Key it by the business fact, such as `OrderPlaced/<order id>`,
   and not by the event's id, which changes when a stream handler publishes the event again.
3. **Match the event source mapping.** An entry point that reports partial failures needs
   `ReportBatchItemFailures`. Without it, Lambda drops the failed records.

## HTTP API

The adapter runs a Ktor `Application` in process. There is no server or port, so do not add a Ktor
engine.

```kotlin commonMain
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.principal
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import com.steamstreet.aws.lambda.apigateway.ktor.ApiGatewayAuth
import com.steamstreet.aws.lambda.apigateway.ktor.ApiGatewayPrincipal
import kotlinx.serialization.Serializable

@Serializable
data class PlaceOrder(val sku: String, val quantity: Int)

@Serializable
data class PlacedOrder(val orderId: String)

fun interface OrderStore {
    suspend fun place(customer: String, order: PlaceOrder): String
}

fun Application.ordersApi(store: OrderStore) {
    install(ContentNegotiation) { json() }
    install(ApiGatewayAuth)
    routing {
        authenticate("api-gateway-jwt") {
            post("/orders") {
                val customer = call.principal<ApiGatewayPrincipal>()?.subject
                if (customer == null) {
                    call.respond(HttpStatusCode.Unauthorized)
                } else {
                    val id = store.place(customer, call.receive<PlaceOrder>())
                    call.respond(HttpStatusCode.Created, PlacedOrder(id))
                }
            }
        }
    }
}
```

```kotlin nativeMain
import com.steamstreet.aws.lambda.apigateway.ktor.apiGatewayV2KtorLambda

fun main() {
    val store = OrderStore { _, _ -> TODO("write the order to DynamoDB") }
    apiGatewayV2KtorLambda { ordersApi(store) }
}
```

- **`ApiGatewayAuth` does not reject anyone.** It exposes claims that API Gateway already verified.
  Put a JWT or Cognito authorizer on the route, and still check that `subject` is not null.
- An uncaught exception becomes a bare 500 response, and the adapter does not log it. Install Ktor's
  `StatusPages`, and log the exception in its handler.
- Choose the entry point by the API's payload format. The wrong one fails to decode every request.
- Dependencies: `lambda-api-gateway-ktor`, `lambda-api-gateway-ktor-auth`, and
  `io.ktor:ktor-server-content-negotiation` with `io.ktor:ktor-serialization-kotlinx-json` at 3.5 or
  later.

## DynamoDB stream

This is where domain events are published. Decide from the old and new item what happened.

```kotlin commonMain
import com.steamstreet.dynamokt.Item
import com.steamstreet.events.ApplicationEventPoster
import com.steamstreet.events.EventSchema
import com.steamstreet.events.eventSchema
import com.steamstreet.events.post
import kotlinx.serialization.Serializable

@Serializable
data class OrderPlacedEvent(val orderId: String, val customerId: String, val totalCents: Long)

val OrderPlaced: EventSchema<OrderPlacedEvent> = eventSchema("OrderPlaced")

suspend fun onOrderChange(old: Item?, new: Item?, events: ApplicationEventPoster) {
    if (new == null) return                              // removed, by a delete or by TTL
    val order = new.sk?.takeIf { it.startsWith("order#") } ?: return

    if (old == null) {
        val event = OrderPlacedEvent(
            orderId = order.removePrefix("order#"),
            customerId = new.pk.removePrefix("customer#"),
            totalCents = new.getLong("totalCents") ?: 0,
        )
        checkNotNull(events.post(OrderPlaced, event)) { "OrderPlaced was not published for $order" }
    }
}
```

```kotlin nativeMain
import com.steamstreet.aws.lambda.dynamoKtStreamLambda
import com.steamstreet.dynamokt.DynamoKt
import com.steamstreet.env.Env
import com.steamstreet.events.poster

fun main() = dynamoKtStreamLambda(
    DynamoKt(table = Env["TABLE_NAME"]),
    enableBatchItemFailures = false,
) { old, new, _ ->
    onOrderChange(old, new, poster)
}
```

- For a change, compare the two items: `old?.getString("status") != "SHIPPED"` and
  `new.getString("status") == "SHIPPED"`.
- The table's stream view type must be `NEW_AND_OLD_IMAGES`. Otherwise `old` or `new` is null.
- **Pass `enableBatchItemFailures = false` on a DynamoDB stream.** One failure then retries the whole
  batch. **Events that were already published are published again, with new ids**, so consumers
  must detect duplicates by a business key. The default, `true`, reports a DynamoDB record by its
  `eventID`, and Lambda documents the sequence number as the identifier. Kinesis records are reported
  correctly.
- Records for one item arrive in order, but the rest of the batch still runs after a record fails. An
  item's later change can therefore be published before its earlier one.
- A batch that keeps failing blocks its shard, so set `MaximumRetryAttempts`,
  `BisectBatchOnFunctionError` and an on-failure destination.
- Leave `async` at `false` if order matters.
- If failed Kinesis batches are sent to a queue and redriven to this function, pass
  `kinesis = Kinesis()`. **Without it, redriven records are skipped and count as handled.**
- A handler that writes to its own table triggers itself. Return early for items it wrote.

## SQS queue

```kotlin commonMain
import com.steamstreet.aws.sqs.SQSRecord
import com.steamstreet.awskt.logging.`is`
import com.steamstreet.awskt.logging.log
import kotlinx.serialization.Serializable

@Serializable
data class SendReceipt(val orderId: String, val email: String)

context(record: SQSRecord)
suspend fun sendReceipt(message: SendReceipt) {
    log.info("Sending receipt") {
        "orderId" `is` message.orderId
        "attempt" `is` record.attributes?.ApproximateReceiveCount
    }
    // Do the work. A throw fails this record only.
}
```

```kotlin nativeMain
import com.steamstreet.aws.sqs.sqsBatchLambda

fun main() = sqsBatchLambda(SendReceipt.serializer()) { message -> sendReceipt(message) }
```

- `sqsBatchLambda` needs `ReportBatchItemFailures`.
- The whole batch is decoded before any message is handled, so one malformed body fails the batch. If
  other systems write to the queue, use `sqsRawLambda` and decode each body yourself.
- Do not use `sqsLambda` for EventBridge events that arrive through a queue. Use `eventBridgeLambda`,
  which unwraps them.

## On the JVM

Subclass `APIGatewayV2LambdaServer`, `DynamoKtStreamHandler` or `SQSBatchHandler<T>` and call the same
common functions. Implement `RequestStreamHandler`, or set the function's handler to `<class>::execute`.
