package com.steamstreet.awskt.core

import com.steamstreet.awskt.http.LinuxHttp
import io.ktor.client.HttpClient

/**
 * Runs on [LinuxHttp], awskt's own engine, which uses the OpenSSL that Amazon Linux provides.
 *
 * ### Timeouts
 *
 * The connect timeout covers name lookup, the TCP connection and the TLS handshake. The request
 * timeout is enforced by the `HttpTimeout` plugin, which cancels the call. **The socket timeout is
 * ignored**, as it was by Ktor's Curl engine, which this replaced. So leaving
 * [AwsHttpTimeouts.requestTimeoutMillis] unset lets a stalled response hang.
 *
 * ### Connection reuse
 *
 * An idle connection is reused for up to 15 seconds, the same limit as on the JVM, and is checked just
 * before each request is written. The server can still close it in the moment between, so a write
 * that fails after that is [TransportFailure.AMBIGUOUS] and is not repeated unless the operation is
 * idempotent.
 */
public actual fun awsHttpClient(caInfo: String?, timeouts: AwsHttpTimeouts): HttpClient = HttpClient(LinuxHttp) {
    configureAwsClient(timeouts)
    engine {
        this.caInfo = caInfo
    }
}
