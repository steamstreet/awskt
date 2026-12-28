package bench

import aws.sdk.kotlin.services.dynamodb.DynamoDbClient
import aws.sdk.kotlin.services.dynamodb.getItem
import aws.sdk.kotlin.services.dynamodb.model.AttributeValue

// The documented setup. The region, the credentials and AWS_ENDPOINT_URL come from the environment.
private var dynamo: DynamoDbClient? = null

private suspend fun dynamo(): DynamoDbClient =
    dynamo ?: DynamoDbClient.fromEnvironment().also { dynamo = it }

class Handler : JsonHandler({ event ->
    val item = dynamo().getItem {
        tableName = TABLE
        key = mapOf("pk" to AttributeValue.S(idOf(event)))
    }.item
    response("value" to item?.get("value")?.asSOrNull())
})
