package bench

import aws.sdk.kotlin.services.dynamodb.DynamoDbClient
import aws.sdk.kotlin.services.dynamodb.getItem
import aws.sdk.kotlin.services.dynamodb.model.AttributeValue
import aws.sdk.kotlin.services.eventbridge.EventBridgeClient
import aws.sdk.kotlin.services.eventbridge.model.PutEventsRequestEntry
import aws.sdk.kotlin.services.eventbridge.putEvents
import aws.sdk.kotlin.services.s3.S3Client
import aws.sdk.kotlin.services.s3.model.GetObjectRequest
import aws.smithy.kotlin.runtime.content.decodeToString

private class Clients(val dynamo: DynamoDbClient, val s3: S3Client, val events: EventBridgeClient)

private var clients: Clients? = null

// The documented setup, once per service, as in sdk-dynamodb.
private suspend fun clients(): Clients = clients ?: Clients(
    DynamoDbClient.fromEnvironment(),
    S3Client.fromEnvironment { forcePathStyle = true },
    EventBridgeClient.fromEnvironment(),
).also { clients = it }

class Handler : JsonHandler({ event ->
    val id = idOf(event)
    val item = clients().dynamo.getItem {
        tableName = TABLE
        key = mapOf("pk" to AttributeValue.S(id))
    }.item
    val value = item?.get("value")?.asSOrNull()
    val request = GetObjectRequest { bucket = BUCKET; key = id }
    val body = clients().s3.getObject(request) { it.body?.decodeToString() }
    val put = clients().events.putEvents {
        entries = listOf(PutEventsRequestEntry {
            eventBusName = BUS
            source = "bench"
            detailType = "Read"
            detail = response("value" to value)
        })
    }
    response("value" to value, "object" to body, "eventId" to put.entries?.firstOrNull()?.eventId)
})
