---
name: awskt-aws-clients
description: Call AWS services from Kotlin/Native or the JVM with awskt's own clients (S3, SQS, SNS, EventBridge, Scheduler, Secrets Manager, KMS, STS, SES, Kinesis, Lambda, Bedrock, OpenSearch, CloudWatch Logs). Use when code needs an AWS call beyond DynamoDB, when credentials or region fail to resolve, when sending batches, or when tempted to add aws.sdk.kotlin.
license: MIT
---

# awskt's AWS clients

Each `aws-<service>` module is a small client that works on native and the JVM. They keep a native
Lambda small. **Do not add `aws.sdk.kotlin` to reach an operation.** Use a module below, or extend one.

| Artifact | Package under `com.steamstreet.awskt` | Factory |
|---|---|---|
| `aws-s3` | `s3` | `S3()`, `S3Presigner()` |
| `aws-sqs` | `sqs` | `Sqs()` |
| `aws-sns` | `sns` | `Sns()` |
| `aws-eventbridge` / `aws-eventbridgev2` | `eventbridge` / `eventbridgev2` | `EventBridge()` / `EventBridgeV2()` |
| `aws-scheduler` | `scheduler` | `Scheduler()` |
| `aws-secretsmanager` | `secretsmanager` | `SecretsManager()` |
| `aws-bedrock-runtime` | `bedrock` | `BedrockRuntime()` |
| `aws-kinesis`, `aws-kms`, `aws-lambda`, `aws-ses`, `aws-sts`, `aws-opensearch` | `kinesis`, `kms`, `lambda`, `ses`, `sts`, `opensearch` | the service's name |
| `aws-cloudwatch-logs` | `logs` | see the module |

Create a client once and reuse it. Creating one makes no call. Requests are data classes with named
arguments, not builder lambdas as in the AWS SDK.

```kotlin commonMain
import com.steamstreet.awskt.s3.GetObjectRequest
import com.steamstreet.awskt.s3.NoSuchKeyException
import com.steamstreet.awskt.s3.PutObjectRequest
import com.steamstreet.awskt.s3.S3
import com.steamstreet.awskt.s3.S3Presigner
import com.steamstreet.awskt.scheduler.Scheduler
import com.steamstreet.awskt.scheduler.Target
import com.steamstreet.awskt.scheduler.scheduleOnce
import com.steamstreet.awskt.secretsmanager.SecretsManager
import com.steamstreet.awskt.secretsmanager.getSecretString
import com.steamstreet.awskt.sqs.SendMessageBatchRequestEntry
import com.steamstreet.awskt.sqs.Sqs
import com.steamstreet.awskt.sqs.sendMessage
import com.steamstreet.awskt.sqs.sendMessagesAll
import kotlin.time.Duration.Companion.minutes

class Invoices(private val s3: S3, private val presigner: S3Presigner, private val bucket: String) {
    suspend fun save(id: String, pdf: ByteArray) {
        s3.putObject(PutObjectRequest(bucket, "invoices/$id.pdf", pdf, contentType = "application/pdf"))
    }

    suspend fun load(id: String): ByteArray? = try {
        s3.getObject(GetObjectRequest(bucket, "invoices/$id.pdf")).body
    } catch (e: NoSuchKeyException) {
        null
    }

    suspend fun link(id: String): String =
        presigner.presignGetObject(bucket, "invoices/$id.pdf", expiresIn = 15.minutes).url
}

suspend fun enqueue(sqs: Sqs, queueUrl: String, body: String) {
    sqs.sendMessage(queueUrl, body)
}

/** Any number of messages. Throws SendMessageBatchPartialFailureException if some were not sent. */
suspend fun enqueueAll(sqs: Sqs, queueUrl: String, bodies: List<String>) {
    sqs.sendMessagesAll(queueUrl, bodies.mapIndexed { index, body ->
        SendMessageBatchRequestEntry(id = index.toString(), messageBody = body)
    })
}

/** Runs once at a UTC time such as 2026-08-20T17:00:00 (no zone), then deletes itself. */
suspend fun remindLater(scheduler: Scheduler, orderId: String, at: String, lambdaArn: String, roleArn: String) {
    scheduler.scheduleOnce(
        name = "reminder-$orderId",
        at = at,
        target = Target(arn = lambdaArn, roleArn = roleArn, input = """{"orderId":"$orderId"}"""),
    )
}

suspend fun apiKey(secrets: SecretsManager): String =
    checkNotNull(secrets.getSecretString("orders/api-key")) { "orders/api-key has no value" }
```

## Batch calls

AWS reports a partly failed batch inside a successful response. The plain operation, such as
`sendMessageBatch` or `putEvents`, returns that response and does not throw. **Use the `...All`
function**, which splits the list, retries throttled entries, and throws if anything was not sent.

| Plain call | Use |
|---|---|
| `Sqs.sendMessageBatch`, `deleteMessageBatch` | `sendMessagesAll`, `deleteMessagesAll` |
| `EventBridge.putEvents` | `putEventsAll` |
| `Sns.publishBatch` | `publishAll` |
| `SecretsManager.batchGetSecretValue` | `getSecretValues` |
| `DynamoDb.batchGetItem`, `batchWriteItem` | `batchGetAll`, `batchWriteAll` |

These exceptions carry what succeeded and what failed. Resend only what failed.

## Credentials and region

- Clients read credentials from **environment variables only**. That is what Lambda provides. ECS task
  roles, EC2 roles, `~/.aws` profiles and SSO are not read.
- On a JVM outside Lambda, add `aws-sdk-credentials` and set
  `AwsCredentialsDefaults.provider = sdkDefaultChainCredentialsProvider()` once at startup.
- For a native program on your own machine, export the credentials first:
  `eval "$(aws configure export-credentials --format env)"`.
- The region comes from the client's `region`, `AWS_REGION` or `AWS_DEFAULT_REGION`, and never from
  `~/.aws/config`.
- To act as another role, use `AssumeRoleCredentialsProvider` from `aws-sts`.

## Retries and timeouts

Clients retry throttling and server errors. A call that could take effect twice, such as `sendMessage`
to a standard queue, is not repeated when the connection fails after sending. The exception reaches
you. Let the event source retry, or give the operation an idempotency key. Do not wrap calls in a
retry loop.

Every client takes `retryConfig`, `httpTimeouts`, `endpointUrl` (for LocalStack), `observer` and
`credentialsProvider` in its configuration block.

## An operation that is missing

Every client exposes its signed transport as `client`. Add the operation as an extension function.

```kotlin commonMain
import com.steamstreet.awskt.core.callJson
import com.steamstreet.awskt.sqs.Sqs as SqsClient
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class GetQueueAttributesRequest(
    @SerialName("QueueUrl") val queueUrl: String,
    @SerialName("AttributeNames") val attributeNames: List<String>,
)

@Serializable
data class GetQueueAttributesResponse(
    @SerialName("Attributes") val attributes: Map<String, String> = emptyMap(),
)

suspend fun SqsClient.queueDepth(queueUrl: String): Int? = client.callJson(
    "GetQueueAttributes",
    GetQueueAttributesRequest(queueUrl, listOf("ApproximateNumberOfMessages")),
    GetQueueAttributesRequest.serializer(),
    GetQueueAttributesResponse.serializer(),
).attributes["ApproximateNumberOfMessages"]?.toIntOrNull()
```

`callJson` is for JSON services. The KDoc on each client's interface shows the right call for its
protocol. If the call is not idempotent, pass the `safety` argument to say so.

All service errors extend `AwsServiceException` from `com.steamstreet.awskt.core`, with `code`,
`statusCode` and `requestId`.
