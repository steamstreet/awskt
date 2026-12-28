package bench

import com.steamstreet.awskt.dynamodb.DynamoDb
import com.steamstreet.awskt.dynamodb.GetItemRequest
import com.steamstreet.dynamokt.AttributeValue

private val dynamo by lazy {
    DynamoDb {
        endpointUrl = env("AWS_ENDPOINT_URL")
    }
}

class Handler : JsonHandler({ event ->
    val item = dynamo.getItem(GetItemRequest(TABLE, mapOf("pk" to AttributeValue.S(idOf(event))))).item
    response("value" to (item?.get("value") as? AttributeValue.S)?.value)
})
