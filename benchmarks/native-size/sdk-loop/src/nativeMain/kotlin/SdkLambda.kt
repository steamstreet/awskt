package bench

import aws.smithy.kotlin.runtime.InternalApi
import aws.smithy.kotlin.runtime.http.Headers
import aws.smithy.kotlin.runtime.http.HttpBody
import aws.smithy.kotlin.runtime.http.HttpMethod
import aws.smithy.kotlin.runtime.http.SdkHttpClient
import aws.smithy.kotlin.runtime.http.complete
import aws.smithy.kotlin.runtime.http.engine.DefaultHttpEngine
import aws.smithy.kotlin.runtime.http.isSuccess
import aws.smithy.kotlin.runtime.http.readAll
import aws.smithy.kotlin.runtime.http.request.HttpRequest
import aws.smithy.kotlin.runtime.http.toHttpBody
import aws.smithy.kotlin.runtime.net.url.Url
import kotlinx.coroutines.runBlocking
import kotlin.time.Duration

/**
 * The Runtime API loop for the SDK binaries, on the SDK's own default HTTP engine.
 *
 * They cannot use awskt's `nativeLambda`. It polls through Ktor's Curl engine, whose static OpenSSL
 * and the SDK's static libcrypto define the same symbols, so the two do not link into one binary.
 * This loop does less than awskt's: it has no structured logging, retry or invocation context.
 */
@OptIn(InternalApi::class)
fun sdkLambda(handler: suspend (String) -> String): Unit = runBlocking {
    val base = "http://${env("AWS_LAMBDA_RUNTIME_API")}/2018-06-01/runtime"
    // An idle function's poll has no time limit.
    val client = SdkHttpClient(DefaultHttpEngine { socketReadTimeout = Duration.INFINITE })

    suspend fun call(method: HttpMethod, path: String, body: String? = null): Pair<Headers, String> {
        val headers = Headers { if (body != null) append("Content-Type", "application/json") }
        val request = HttpRequest(
            method, Url.parse("$base/$path"), headers,
            body?.encodeToByteArray()?.toHttpBody() ?: HttpBody.Empty,
        )
        val call = client.call(request)
        try {
            val text = call.response.body.readAll()?.decodeToString().orEmpty()
            check(call.response.status.isSuccess()) { "$path: ${call.response.status} $text" }
            return call.response.headers to text
        } finally {
            call.complete()
        }
    }

    while (true) {
        val (headers, event) = call(HttpMethod.GET, "invocation/next")
        val id = checkNotNull(headers["Lambda-Runtime-Aws-Request-Id"])
        try {
            call(HttpMethod.POST, "invocation/$id/response", handler(event))
        } catch (t: Throwable) {
            call(HttpMethod.POST, "invocation/$id/error", response("errorMessage" to t.stackTraceToString()))
        }
    }
}
