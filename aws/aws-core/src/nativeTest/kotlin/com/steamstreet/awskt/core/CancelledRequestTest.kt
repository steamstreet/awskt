package com.steamstreet.awskt.core

import io.ktor.client.HttpClient
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/**
 * A request is cancelled while the server holds it; once the server has answered it and the engine
 * has gone idle, the next request is sent, and must be answered. Ktor's curl engine, which awskt uses
 * on macOS, gets this wrong without [retiringOnCancellation]. `CurlStaleCancellationTest` shows that.
 */
class CancelledRequestTest {
    @Test
    fun theRequestAfterACancelledOneIsAnswered() = runBlocking {
        val server = StallingServer(stallFirstMillis = 1_500)
        val client = awsHttpClient(timeouts = AwsHttpTimeouts(requestTimeoutMillis = 10_000))

        val outcome = sendAfterCancellation(server, client)

        assertEquals(404, outcome.status, "the second request is answered: $outcome")
        assertEquals(2, server.requests)
    }
}

/** What became of the request sent after a cancelled one. */
internal data class Outcome(val status: Int?, val failure: Throwable?, val millis: Long)

internal suspend fun sendAfterCancellation(server: StallingServer, client: HttpClient): Outcome {
    val url = "http://127.0.0.1:${server.port}/semantic-index/_search"

    // The first request outlives its caller's bound, as a search did the resolver's.
    assertNull(withTimeoutOrNull(300.milliseconds) { client.post(url) { setBody("{}") } })

    // The server answers it, the engine finishes the transfer and goes idle; only then does the
    // engine record the cancellation it was given.
    while (server.answered < 1) delay(50)
    delay(500)

    val start = TimeSource.Monotonic.markNow()
    return try {
        val response: HttpResponse = client.post(url) { setBody("{}") }
        Outcome(response.status.value, null, start.elapsedNow().inWholeMilliseconds)
    } catch (t: Throwable) {
        Outcome(null, t, start.elapsedNow().inWholeMilliseconds)
    }
}
