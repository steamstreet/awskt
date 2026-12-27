package com.steamstreet.awskt.core

import io.ktor.client.HttpClient
import io.ktor.client.engine.curl.Curl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The curl engine defect [retiringOnCancellation] guards against, against a real server. */
class CurlStaleCancellationTest {
    /**
     * The defect itself, through the plain curl engine: the second request fails at once with the
     * first one's cancellation. Run three times on macOS, it failed three times, in under a
     * millisecond each. Whether the request reaches the server first depends on the platform: on
     * macOS it does not, and in the Lambda runtime's image it did, and its answer was discarded.
     *
     * **If this test fails, Ktor's curl engine no longer has the defect**, and
     * [retiringOnCancellation] can be removed from [awsHttpClient] along with this test.
     */
    @Test
    fun thePlainCurlEngineStillHasTheDefect() = runBlocking {
        val server = StallingServer(stallFirstMillis = 1_500)
        val client = HttpClient(Curl) { expectSuccess = false }

        val outcome = sendAfterCancellation(server, client)

        assertIs<CancellationException>(outcome.failure, "the second request was answered: $outcome")
        assertTrue(outcome.millis < 100, "the failure was not immediate: $outcome")
    }
}
