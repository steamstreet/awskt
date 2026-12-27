---
name: awskt-testing
description: Test awskt Lambda handlers, events and DynamoDB code in Kotlin without deploying. Use when writing or fixing tests for code that uses awskt, choosing between a fake, DynamoDB Local and LocalStack, or checking a native Lambda before release.
license: MIT
---

# Testing awskt code

Every handler's logic is common code, so test it in `commonTest`. `./gradlew jvmTest` runs it quickly
on any machine. `./gradlew macosArm64Test` runs the same tests natively on a Mac.
A Mac uses a different HTTP engine from Lambda, so its native tests do not cover the one that is
deployed. `./gradlew linuxX64Test` on Linux does, if the module declares `linuxX64()`.

Test through the function that parses the real payload, not only your own function. That covers
decoding, routing and failure reporting.

## Handlers

This tests a queue handler's partial failures and an EventBridge handler, with no AWS.

```kotlin commonTest
import com.steamstreet.aws.lambda.eventbridge.EventBridgeEvent
import com.steamstreet.aws.lambda.eventbridge.on
import com.steamstreet.aws.lambda.eventbridge.processEventBridgePayload
import com.steamstreet.aws.sqs.SQSEvent
import com.steamstreet.aws.sqs.SQSRecord
import com.steamstreet.aws.sqs.processBatch
import com.steamstreet.events.eventSchema
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

@Serializable
data class Shipment(val id: String)

val ShipmentSent = eventSchema<Shipment>("ShipmentSent")

fun sqsRecord(id: String, body: String) = SQSRecord(
    messageId = id, receiptHandle = "r-$id", body = body,
    eventSource = "aws:sqs", eventSourceARN = "arn:aws:sqs:us-east-1:123456789012:q", awsRegion = "us-east-1",
)

class HandlerTest {
    @Test
    fun onlyTheFailedMessageIsReported() = runTest {
        val batch = SQSEvent(listOf(sqsRecord("m1", """{"id":"a"}"""), sqsRecord("m2", """{"id":"b"}""")))

        val response = batch.processBatch(Shipment.serializer()) { check(it.id != "b") }

        assertEquals(listOf("m2"), response.batchItemFailures.map { it.itemIdentifier })
    }

    @Test
    fun aFailedEventFailsTheInvocation() = runTest {
        val event = EventBridgeEvent(
            detailType = ShipmentSent.type,
            detail = Json.encodeToJsonElement(Shipment("a")).jsonObject,
        )
        assertFailsWith<IllegalStateException> {
            processEventBridgePayload(Json.encodeToJsonElement(event)) {
                on(ShipmentSent) { error("warehouse is down") }
            }
        }
    }
}
```

## Published events

`poster` from `com.steamstreet.events` is the process-wide publisher. Pass an `ApplicationEventPoster`
to your code, or assign a fake to `poster` in a test. Make the fake able to return null, because that is
how a rejected event is reported.

```kotlin commonTest
import com.steamstreet.events.ApplicationEventPoster
import com.steamstreet.events.Event
import com.steamstreet.events.post
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class FakePoster(var rejecting: Boolean = false) : ApplicationEventPoster {
    val posted = mutableListOf<Pair<String, String>>()

    override suspend fun post(eventType: String, eventDetail: String, source: String?): String? {
        if (rejecting) return null
        posted += eventType to eventDetail
        return "event-${posted.size}"
    }

    override suspend fun post(events: Collection<Event>): List<String?> =
        events.map { post(it.type, it.detail ?: "{}", it.source) }
}

class PublishingTest {
    @Test
    fun publishes() = runTest {
        val poster = FakePoster()
        poster.post(ShipmentSent, Shipment("a"))
        assertEquals(listOf("ShipmentSent" to """{"id":"a"}"""), poster.posted)

        poster.rejecting = true
        assertNull(poster.post(ShipmentSent, Shipment("b")))
    }
}
```

## HTTP APIs

```kotlin commonTest
import com.steamstreet.aws.lambda.apigateway.ApiGatewayV2Http
import com.steamstreet.aws.lambda.apigateway.ApiGatewayV2HttpRequest
import com.steamstreet.aws.lambda.apigateway.ApiGatewayV2RequestContext
import com.steamstreet.aws.lambda.apigateway.ktor.APIGatewayV2KtorServer
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class ApiTest {
    private val server = APIGatewayV2KtorServer {
        routing { get("/health") { call.respondText("ok") } }
    }

    private fun request(method: String, path: String) = ApiGatewayV2HttpRequest(
        rawPath = path,
        requestContext = ApiGatewayV2RequestContext(http = ApiGatewayV2Http(method = method, path = path)),
    )

    @Test
    fun health() = runTest {
        val response = server.processRequest(request("GET", "/health"))
        assertEquals(200, response.statusCode)
        assertEquals("ok", response.body)
        assertEquals(404, server.processRequest(request("GET", "/missing")).statusCode)
    }
}
```

To test a signed-in route, set `mockPrincipal` when installing `ApiGatewayAuth`, or put the claims in
the request's `authorizer`.

## DynamoDB

**Run DynamoDB code against a real implementation.** A hand-written fake does not evaluate conditions,
key schemas or expressions, which is where the mistakes are. Start DynamoDB Local:

```bash
docker run --rm -p 8000:8000 amazon/dynamodb-local
```

Then point awskt's own client at it. This works from the JVM and from `macosArm64Test`.

```kotlin commonTest
import com.steamstreet.awskt.core.StaticCredentialsProvider
import com.steamstreet.awskt.dynamodb.AttributeDefinition
import com.steamstreet.awskt.dynamodb.BillingMode
import com.steamstreet.awskt.dynamodb.CreateTableRequest
import com.steamstreet.awskt.dynamodb.DynamoDb
import com.steamstreet.awskt.dynamodb.KeySchemaElement
import com.steamstreet.awskt.dynamodb.KeyType
import com.steamstreet.awskt.dynamodb.ScalarAttributeType
import com.steamstreet.awskt.signing.AwsCredentials
import com.steamstreet.dynamokt.DynamoKt
import com.steamstreet.dynamokt.DynamoKtSession
import kotlin.random.Random

/** A session on a new, empty table, so that tests do not see each other's items. */
suspend fun newTestTable(endpoint: String = "http://localhost:8000"): DynamoKtSession {
    val client = DynamoDb {
        region = "us-east-1"
        endpointUrl = endpoint
        credentialsProvider = StaticCredentialsProvider(AwsCredentials("local", "local"))
    }
    val table = "test-${Random.nextLong().toULong()}"
    client.createTable(
        CreateTableRequest(
            tableName = table,
            attributeDefinitions = listOf("pk", "sk").map { AttributeDefinition(it, ScalarAttributeType.S) },
            keySchema = listOf(KeySchemaElement("pk", KeyType.Hash), KeySchemaElement("sk", KeyType.Range)),
            billingMode = BillingMode.PayPerRequest,
        )
    )
    return DynamoKt(table, builder = { client }, ttlAttribute = "expiresAt").session()
}
```

For each write, test the case where its condition fails, and call the handler twice with the same
event.

To test a stream handler, build an `Item` with `session.facade(pk, sk, attributes)` and pass it as the
old or new item.

The JVM-only `test` artifact also has `EventBridgeMock`, which matches rule patterns, and
`DynamoStreamRunner`, which feeds a local table's stream to a handler. Use them for a test that spans
several functions. They need the AWS SDK, so keep them in `jvmTest`.

## Before release

Kotlin cannot run `linuxArm64` tests. A link of the release executable finds missing symbols, and only
a deployed function proves the rest:

1. `./gradlew jvmTest`, and `macosArm64Test` on a Mac.
2. `./gradlew linkReleaseExecutableLinuxArm64`.
3. Deploy to a test stage, and invoke each function once with a real event.
