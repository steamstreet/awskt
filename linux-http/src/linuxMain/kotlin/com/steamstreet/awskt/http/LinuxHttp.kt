package com.steamstreet.awskt.http

import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.engines
import io.ktor.utils.io.InternalAPI
import kotlinx.io.IOException

/** Settings for [LinuxHttp]. */
public class LinuxHttpConfig : HttpClientEngineConfig() {
    /**
     * Path to a PEM file of trusted root certificates. Null uses the file named by `SSL_CERT_FILE`
     * if that is set, and otherwise the distribution's own bundle.
     */
    public var caInfo: String? = null

    /**
     * How long an unused connection may be kept for reuse. AWS closes idle connections, and a
     * request written to one it has just closed fails in a way that cannot safely be retried, so
     * this stays well under the server's own limit. It is the limit awskt's JVM client uses.
     */
    public var maxIdleMillis: Long = 15_000

    /**
     * Whether to use the proxy named by `https_proxy`, `http_proxy` or `all_proxy` when [proxy] is
     * not set. `no_proxy` is honoured. On by default, as it is in curl.
     */
    public var proxyFromEnvironment: Boolean = true
}

/**
 * A Ktor client engine for Kotlin/Native on Linux that speaks HTTP/1.1 over plain sockets, and TLS
 * through the OpenSSL 3 installed on the machine.
 *
 * It replaces Ktor's Curl engine, which links its own copies of libcurl, nghttp2 and OpenSSL into
 * every executable. Those made up more than half of a native Lambda. Here OpenSSL is
 * loaded with `dlopen` on the first `https` request, so it adds nothing to the executable, security
 * fixes to it come from the operating system, and a function that makes no `https` request never
 * loads it.
 *
 * ### What it needs
 *
 * `libssl.so.3` and `libcrypto.so.3` for `https`, which `provided.al2023` includes. An image without
 * them fails the first `https` request with a [TlsHandshakeException] that says so.
 *
 * ### What it does not do
 *
 * HTTP/2 and WebSockets. It also does not ask for compressed responses, or decompress them, where
 * the Curl engine did both. Install Ktor's `ContentEncoding` plugin if you need that.
 *
 * ### Timeouts
 *
 * The `HttpTimeout` plugin's connect timeout covers name lookup, the TCP connection and the TLS
 * handshake. Its request timeout is enforced by the plugin. **The socket timeout is not
 * implemented**, as it was not in the Curl engine: set a request timeout to bound a response that
 * stalls.
 */
@OptIn(InternalAPI::class)
public data object LinuxHttp : HttpClientEngineFactory<LinuxHttpConfig> {
    init {
        // So that a bare `HttpClient()` finds an engine, as it did when Curl was on the classpath.
        engines.append(this)
    }

    override fun create(block: LinuxHttpConfig.() -> Unit): HttpClientEngine =
        LinuxHttpEngine(LinuxHttpConfig().apply(block))
}

@Suppress("unused", "DEPRECATION")
@OptIn(ExperimentalStdlibApi::class)
@EagerInitialization
private val registerEngine = LinuxHttp

// aws-core treats these three as proof that a write can safely be sent again
// (`platformTransportFailureHint`), so none may be thrown once any of the request has been written.

/** The host name could not be resolved. Nothing was sent. */
public class UnknownHostException(message: String) : IOException(message)

/** No connection could be made to the server, or to the proxy. Nothing was sent. */
public class HttpConnectException(message: String) : IOException(message)

/** TLS could not be set up, including when the certificate is not trusted. Nothing was sent. */
public class TlsHandshakeException(message: String) : IOException(message)
