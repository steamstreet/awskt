---
name: awskt-service
description: Start or structure a Kotlin AWS Lambda service with awskt (com.steamstreet.awskt). Use when creating a service or Lambda module, choosing awskt modules, setting up Gradle for Kotlin/Native, packaging a native Lambda, or deploying one. Read this before the other awskt skills on a new project.
license: MIT
---

# Building a service with awskt

awskt is a framework for event-driven applications centered on DynamoDB. Handlers compile to
Kotlin/Native and run on Lambda's `provided.al2023` runtime on arm64. **Default to native.** Use the
JVM for tests, and for a Lambda only when the project already runs on it or needs a JVM-only library.

## The shape of an application

```
API Gateway -> API Lambda -> DynamoDB -> stream Lambda -> EventBridge -> SQS -> worker Lambda
```

1. The API Lambda validates a request and writes to DynamoDB. It publishes nothing.
2. A stream Lambda turns item changes into domain events. The write and its event cannot diverge,
   because the stream replays until the event is published.
3. Workers subscribe to events, usually through an SQS queue with a dead-letter queue.

Do not write to DynamoDB and then publish an event from the same handler. If the publish fails, the
item exists and nobody hears about it.

Every delivery in this chain is at least once. Every handler must be safe to run twice. The
`awskt-handlers` skill has the pattern.

## Modules to depend on

Group `com.steamstreet.awskt`. Add only what the Lambda uses, because each one adds to the binary.

| To do this | Use | Skill |
|---|---|---|
| Read and write DynamoDB | `dynamokt` | `awskt-dynamodb` |
| Define and publish events | `events` | `awskt-events` |
| Handle EventBridge events, direct or through SQS | `lambda-eventbridge` | `awskt-events` |
| Handle an HTTP API with Ktor routing | `lambda-api-gateway-ktor`, `lambda-api-gateway-ktor-auth` | `awskt-handlers` |
| Handle a DynamoDB stream | `lambda-dynamo-streams` | `awskt-handlers` |
| Handle an SQS queue | `lambda-sqs` | `awskt-handlers` |
| Handle anything else | `lambda-native` (native only) | `awskt-handlers` |
| Call S3, SQS, SNS, Scheduler, Bedrock and others | `aws-<service>` | `awskt-aws-clients` |
| Read configuration and secrets | `env` | below |
| Write structured logs | `logging` | below |

**Do not add `aws.sdk.kotlin` to a native Lambda.** awskt has its own small clients so that the
binary stays small. If awskt has no client for an operation, extend one (see `awskt-aws-clients`).

## Project layout

One Gradle module per Lambda, because `packageLambda` zips one executable. Put schemas, tables and
business logic in a shared module that the Lambda modules depend on.

```
core/            commonMain: event schemas, DynamoDB access, domain logic
api/             commonMain: Ktor module    nativeMain: main()
order-stream/    commonMain: handler        nativeMain: main()
```

Write handler logic in `commonMain` and keep `nativeMain` to a `main` function of a few lines.
Tests then run the same handler on the JVM in seconds.

For the Gradle files and packaging tasks, read [references/gradle.md](references/gradle.md).
For the SAM template, event source settings and IAM, read [references/deploy.md](references/deploy.md).

## An entry point

A Lambda is a `main` function that calls one of the `*Lambda` functions. It never returns.

```kotlin commonMain
import com.steamstreet.awskt.logging.`is`
import com.steamstreet.awskt.logging.log
import com.steamstreet.env.Env
import kotlinx.serialization.Serializable

@Serializable
data class Greeting(val name: String)

@Serializable
data class Reply(val message: String)

suspend fun greet(greeting: Greeting): Reply {
    val prefix = Env.optional("GREETING_PREFIX") ?: "Hello"
    log.info("Greeting") { "name" `is` greeting.name }
    return Reply("$prefix ${greeting.name}")
}
```

```kotlin nativeMain
import com.steamstreet.aws.lambda.native.nativeLambdaIO

fun main() = nativeLambdaIO<Greeting, Reply>(
    initialize = { /* open clients and read required configuration here */ }
) { greeting ->
    greet(greeting)
}
```

- Put setup in `initialize`. A failure there is reported to Lambda as an initialization error.
- Create clients once per process, not once per invocation.
- `lambdaContext.requestId` and `lambdaContext.remainingTimeInMillis` (from
  `com.steamstreet.aws.lambda`) work on native and the JVM.

## Configuration and secrets

- `Env["TABLE_NAME"]` throws, naming the variable, when it is missing. `Env.optional(...)` returns
  null.
- A variable whose value is `Secret_<secret id>` or `Secret_<secret id>.<json key>` is read from
  Secrets Manager. Each read makes a call and the result is not cached, so read it once during
  `initialize`.

## Logging

- In suspending code use `log` from `com.steamstreet.awskt.logging`: `log.info`, `log.warning`,
  `log.error`. Wrap work in `log.ctx({ "orderId" `is` id }) { ... }` to add a field to every line.
- `nativeLambdaIO` logs every request and response. When payloads hold personal data or tokens, pass
  `logRedactor = { redactCredentials(it) }`, or turn the lines off with `logIncoming = false` and
  `logOutgoing = false`. A request that fails is logged either way. The Ktor entry points already
  redact credentials.

## Before you finish

1. The handler can process the same event twice without doing its work twice.
2. No result that reports failure by returning null or an error list is ignored.
3. `./gradlew jvmTest` passes, and `./gradlew linkReleaseExecutableLinuxArm64` links.
4. The event source mapping matches the handler. See the table in `references/deploy.md`.
