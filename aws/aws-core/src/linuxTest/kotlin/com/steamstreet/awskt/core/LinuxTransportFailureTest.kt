package com.steamstreet.awskt.core

import io.ktor.client.request.post
import io.ktor.client.request.setBody
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails

/** Whether a failed write is safe to send again, for failures the real engine produces. */
class LinuxTransportFailureTest {
    private fun classify(url: String, timeouts: AwsHttpTimeouts = AwsHttpTimeouts()) = runBlocking {
        val client = awsHttpClient(timeouts = timeouts)
        classifyTransportFailure(assertFails { client.post(url) { setBody("{}") } }).also { client.close() }
    }

    @Test
    fun aFailureToReachTheServerIsNotSent() {
        assertEquals(TransportFailure.NOT_SENT, classify("http://no-such-host.invalid/"))
        assertEquals(TransportFailure.NOT_SENT, classify("http://127.0.0.1:1/"))
    }

    @Test
    fun aHandshakeThatFailsOrStallsIsNotSent() {
        // This server speaks no TLS. It waits for a request, so the handshake never gets an answer.
        val server = StallingServer(stallFirstMillis = 0)
        val url = "https://127.0.0.1:${server.port}/"
        assertEquals(TransportFailure.NOT_SENT, classify(url, AwsHttpTimeouts(connectTimeoutMillis = 200)))
    }

    @Test
    fun aRequestThatIsNotAnsweredInTimeIsAmbiguous() {
        val server = StallingServer(stallFirstMillis = 2_000)
        val url = "http://127.0.0.1:${server.port}/"
        assertEquals(TransportFailure.AMBIGUOUS, classify(url, AwsHttpTimeouts(requestTimeoutMillis = 200)))
    }
}
