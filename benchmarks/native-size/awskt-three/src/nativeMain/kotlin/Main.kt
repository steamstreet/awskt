package bench

import com.steamstreet.aws.lambda.native.nativeLambda
import com.steamstreet.awskt.dynamodb.DynamoDb
import com.steamstreet.awskt.dynamodb.GetItemRequest
import com.steamstreet.awskt.eventbridge.EventBridge
import com.steamstreet.awskt.eventbridge.PutEventsEntry
import com.steamstreet.awskt.s3.GetObjectRequest
import com.steamstreet.awskt.s3.S3
import com.steamstreet.dynamokt.AttributeValue

private const val CA_BUNDLE = "/etc/pki/tls/certs/ca-bundle.crt"

private val dynamo by lazy { DynamoDb { endpointUrl = env("AWS_ENDPOINT_URL"); caInfo = CA_BUNDLE } }
private val events by lazy { EventBridge { endpointUrl = env("AWS_ENDPOINT_URL"); caInfo = CA_BUNDLE } }
private val s3 by lazy {
    S3 {
        endpointUrl = env("AWS_ENDPOINT_URL")
        forcePathStyle = true
        allowInsecureEndpoint = true
        caInfo = CA_BUNDLE
    }
}

fun main() = nativeLambda { event ->
    val id = idOf(event)
    val item = dynamo.getItem(GetItemRequest(TABLE, mapOf("pk" to AttributeValue.S(id)))).item
    val value = (item?.get("value") as? AttributeValue.S)?.value
    val body = s3.getObject(GetObjectRequest(BUCKET, id)).body.decodeToString()
    val put = events.putEvents(listOf(PutEventsEntry(BUS, "bench", "Read", response("value" to value))))
    response("value" to value, "object" to body, "eventId" to put.entries?.firstOrNull()?.eventId)
}
