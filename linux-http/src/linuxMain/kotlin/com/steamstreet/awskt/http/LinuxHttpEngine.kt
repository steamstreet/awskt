@file:OptIn(InternalAPI::class)

package com.steamstreet.awskt.http

import io.ktor.client.engine.HttpClientEngineBase
import io.ktor.client.engine.HttpClientEngineCapability
import io.ktor.client.engine.callContext
import io.ktor.client.engine.mergeHeaders
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.plugins.ConnectTimeoutException
import io.ktor.client.plugins.HttpTimeoutCapability
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.client.request.ResponseAdapterAttributeKey
import io.ktor.http.Headers
import io.ktor.http.HeadersBuilder
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpProtocolVersion
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.content.OutgoingContent
import io.ktor.http.encodedPath
import io.ktor.http.hostWithPort
import io.ktor.http.isSecure
import io.ktor.util.date.GMTDate
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.InternalAPI
import io.ktor.utils.io.locks.SynchronizedObject
import io.ktor.utils.io.locks.synchronized
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
import io.ktor.utils.io.writer
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.io.IOException
import kotlin.coroutines.CoroutineContext
import kotlin.io.encoding.Base64

internal class LinuxHttpEngine(override val config: LinuxHttpConfig) : HttpClientEngineBase("awskt-linux") {
    override val supportedCapabilities: Set<HttpClientEngineCapability<*>> = setOf(HttpTimeoutCapability)

    // Nothing here blocks, so a request needs no thread of its own. It starts on the caller's and
    // carries on, after each wait, on the reactor's. Code that is not the engine's must not run there.
    override val dispatcher: CoroutineDispatcher = config.dispatcher ?: Dispatchers.Unconfined

    private val lock = SynchronizedObject()
    private val idle = HashMap<String, ArrayDeque<Connection>>()
    private var closed = false

    override suspend fun execute(data: HttpRequestData): HttpResponseData {
        val callContext = callContext()
        val requestTime = GMTDate()
        val route = Route(data.url)
        val connection = takeIdle(route.key) ?: connect(data, route)
        val head: ResponseHead
        val body: ByteReadChannel
        try {
            head = send(connection, data, route, callContext)
            body = receiveBody(connection, data.method, head, route.key, callContext)
        } catch (t: Throwable) {
            connection.close()
            throw t
        }
        // From here the connection may already be carrying someone else's request.

        // On native, Ktor runs the caller's `execute { }` block in the response's context. That code may
        // block, and on the reactor's thread it would hold up every request in the process.
        val responseContext = if (config.dispatcher == null) callContext + Dispatchers.IO else callContext
        val adapted = data.attributes.getOrNull(ResponseAdapterAttributeKey)
            ?.adapt(data, head.status, head.headers, body, data.body, responseContext)
        return HttpResponseData(
            head.status, requestTime, head.headers, head.version, adapted ?: body, responseContext
        )
    }

    // ---- Connections

    /** Where to connect for a URL, and what makes one connection interchangeable with another. */
    private inner class Route(val target: Url) {
        val proxy: Url? = config.proxy?.url ?: if (config.proxyFromEnvironment) environmentProxy(target) else null
        val secure: Boolean = target.protocol.isSecure()
        val key: String = "${target.protocol.name}://${target.hostWithPort} $proxy"

        /** A plain request goes to the proxy itself. A secure one goes through a tunnel. */
        val isForwarded: Boolean get() = proxy != null && !secure
    }

    private suspend fun connect(data: HttpRequestData, route: Route): Connection {
        val timeout = data.getCapabilityOrNull(HttpTimeoutCapability)?.connectTimeoutMillis
            ?.takeIf { it != Long.MAX_VALUE }
            ?: return connect(route)
        return openWithin(timeout) { connect(route) } ?: throw ConnectTimeoutException(data)
    }

    private suspend fun connect(route: Route): Connection {
        if (!route.secure) return openSocket(route)
        // Loads OpenSSL, and reports it missing, before anything goes out.
        val context = TlsContext.forFile(config.caInfo)
        return try {
            openSecure(route, context)
        } catch (e: UntrustedCertificateException) {
            if (!context.loadAllRoots()) throw TlsHandshakeException(e.message!!)
            try {
                openSecure(route, context)
            } catch (e: UntrustedCertificateException) {
                throw TlsHandshakeException(e.message!!)
            }
        }
    }

    private suspend fun openSecure(route: Route, context: TlsContext): Connection {
        val connection = openSocket(route)
        try {
            if (route.proxy != null) openTunnel(connection, route.proxy, route.target)
            connection.startTls(context, route.target.host.removeSurrounding("[", "]"))
            return connection
        } catch (t: Throwable) {
            connection.close()
            throw when (t) {
                is IOException if t !is UntrustedCertificateException && t !is HttpConnectException ->
                    t as? TlsHandshakeException ?: TlsHandshakeException(t.message ?: "The TLS handshake failed")
                else -> t
            }
        }
    }

    private suspend fun openSocket(route: Route): Connection {
        val server = route.proxy ?: route.target
        if (route.proxy != null && server.protocol.name != "http") {
            throw HttpConnectException("Only http:// proxies are supported, not ${server.protocol.name}://")
        }
        return Connection.open(server.host.removeSurrounding("[", "]"), server.port)
    }

    private suspend fun openTunnel(connection: Connection, proxy: Url, target: Url) {
        val request = StringBuilder("CONNECT ${target.hostWithPort} HTTP/1.1\r\nHost: ${target.hostWithPort}\r\n")
        proxyAuthorization(proxy)?.let { request.append("Proxy-Authorization: $it\r\n") }
        val status = try {
            connection.write(request.append("\r\n").toString().encodeToByteArray())
            readHead(connection).status
        } catch (e: IOException) {
            throw HttpConnectException("The proxy did not open a tunnel to ${target.hostWithPort}: ${e.message}")
        }
        if (status.value !in 200..299) {
            throw HttpConnectException("The proxy did not open a tunnel to ${target.hostWithPort}: it answered $status")
        }
    }

    private fun proxyAuthorization(proxy: Url): String? {
        val user = proxy.user ?: return null
        return "Basic " + Base64.encode("$user:${proxy.password.orEmpty()}".encodeToByteArray())
    }

    private fun takeIdle(key: String): Connection? {
        while (true) {
            val connection = synchronized(lock) { idle[key]?.removeLastOrNull() } ?: return null
            if (uptimeMillis() - connection.idleSince < config.maxIdleMillis && connection.isReusable()) {
                return connection
            }
            connection.close(clean = true)
        }
    }

    private fun release(connection: Connection, key: String) {
        val now = uptimeMillis()
        connection.idleSince = now
        val expired = ArrayList<Connection>()
        synchronized(lock) {
            if (closed || connection.hasUnreadBytes) {
                expired.add(connection)
            } else {
                idle.getOrPut(key) { ArrayDeque() }.addLast(connection)
            }
            val routes = idle.values.iterator()
            while (routes.hasNext()) {
                val connections = routes.next()
                // Oldest first, because the newest is always taken first.
                while (connections.isNotEmpty() && now - connections.first().idleSince >= config.maxIdleMillis) {
                    expired.add(connections.removeFirst())
                }
                if (connections.isEmpty()) routes.remove()
            }
        }
        expired.forEach { it.close(clean = true) }
    }

    override fun close() {
        super.close()
        val connections = synchronized(lock) {
            closed = true
            idle.values.flatten().also { idle.clear() }
        }
        connections.forEach { it.close(clean = true) }
    }

    // ---- Requests

    private suspend fun send(
        connection: Connection,
        data: HttpRequestData,
        route: Route,
        callContext: CoroutineContext,
    ): ResponseHead {
        try {
            sendRequest(connection, data, route, callContext)
        } catch (writeFailure: WriteFailedException) {
            // A server that rejects a large body answers and closes without reading the rest of it.
            // The answer says more than the broken pipe does.
            val head = try {
                readFinalHead(connection)
            } catch (_: IOException) {
                throw writeFailure
            }
            return head.copy(keepAlive = false)
        }
        return readFinalHead(connection)
    }

    private suspend fun sendRequest(
        connection: Connection,
        data: HttpRequestData,
        route: Route,
        callContext: CoroutineContext,
    ) {
        val content = unwrap(data.body)
        val headers = StringBuilder(1024)
        var hasHost = false
        var length: Long? = null
        mergeHeaders(data.headers, data.body) { name, value ->
            // How the body is framed is decided below.
            if (name.equals(HttpHeaders.TransferEncoding, ignoreCase = true)) return@mergeHeaders
            if (name.equals(HttpHeaders.Host, ignoreCase = true)) hasHost = true
            if (name.equals(HttpHeaders.ContentLength, ignoreCase = true)) length = value.toLong()
            headers.append(name).append(": ").append(value).append("\r\n")
        }

        val head = StringBuilder(headers.length + 256)
        head.append(data.method.value).append(' ')
        if (route.isForwarded) head.append("http://").append(data.url.hostWithPort)
        val path = data.url.encodedPath.ifEmpty { "/" }
        if (!path.startsWith('/')) head.append('/')
        head.append(path)
        if (data.url.encodedQuery.isNotEmpty()) head.append('?').append(data.url.encodedQuery)
        head.append(" HTTP/1.1\r\n")
        if (!hasHost) head.append("Host: ").append(hostHeader(data.url)).append("\r\n")
        if (route.isForwarded) {
            proxyAuthorization(route.proxy!!)?.let { head.append("Proxy-Authorization: ").append(it).append("\r\n") }
        }
        head.append(headers)

        when (content) {
            is OutgoingContent.NoContent -> {
                // A server may otherwise wait for a body it was not told is absent.
                if (length == null && data.method in METHODS_WITH_BODY) head.append("Content-Length: 0\r\n")
                connection.write(head.append("\r\n").toString().encodeToByteArray())
            }

            is OutgoingContent.ByteArrayContent -> {
                val bytes = content.bytes()
                if (length == null) head.append("Content-Length: ").append(bytes.size).append("\r\n")
                val start = head.append("\r\n").toString().encodeToByteArray()
                // One write where possible, so a small request is one packet and one TLS record.
                if (bytes.size <= SMALL_BODY) {
                    connection.write(start + bytes)
                } else {
                    connection.write(start)
                    connection.write(bytes)
                }
            }

            is OutgoingContent.ReadChannelContent ->
                sendStream(connection, head, length, content.readFrom())

            is OutgoingContent.WriteChannelContent -> {
                // This is the caller's code, which may block, so it does not run on the reactor.
                // Its job is separate so that stopping it, when the server has already answered, does
                // not cancel the call as well. Its own failures arrive through the channel.
                val job = SupervisorJob(callContext[Job])
                try {
                    val body = CoroutineScope(callContext + job).writer(Dispatchers.IO) { content.writeTo(channel) }
                    sendStream(connection, head, length, body.channel)
                } finally {
                    job.cancel()
                }
            }

            else -> throw IllegalArgumentException("LinuxHttp cannot send a ${content::class.simpleName}")
        }
    }

    private suspend fun sendStream(connection: Connection, head: StringBuilder, length: Long?, body: ByteReadChannel) {
        try {
            if (length == null) head.append("Transfer-Encoding: chunked\r\n")
            connection.write(head.append("\r\n").toString().encodeToByteArray())
            val buffer = ByteArray(16 * 1024)
            var sent = 0L
            while (true) {
                val count = body.readAvailable(buffer)
                if (count < 0) break
                if (count == 0) continue
                sent += count
                if (length == null) {
                    connection.write("${count.toString(16)}\r\n".encodeToByteArray() + buffer.copyOf(count) + CRLF)
                } else {
                    if (sent > length) throw IOException("The request body is longer than its Content-Length, $length")
                    connection.write(buffer, 0, count)
                }
            }
            // A source that failed also reads as ended. Finishing the request would pass off part of a
            // body as all of it.
            body.closedCause?.let { throw it }
            if (length == null) {
                connection.write("0\r\n\r\n".encodeToByteArray())
            } else if (sent < length) {
                // The server would wait for the rest until something timed out.
                throw IOException("The request body ended after $sent bytes of the $length in its Content-Length")
            }
        } catch (t: Throwable) {
            body.cancel(t)
            throw t
        }
    }

    private fun unwrap(content: OutgoingContent): OutgoingContent =
        if (content is OutgoingContent.ContentWrapper) unwrap(content.delegate()) else content

    private fun hostHeader(url: Url): String =
        if (url.port == url.protocol.defaultPort) url.host else url.hostWithPort

    // ---- Responses

    private data class ResponseHead(
        val version: HttpProtocolVersion,
        val status: HttpStatusCode,
        val headers: Headers,
        val keepAlive: Boolean,
    )

    /** Skips interim responses such as `100 Continue`. */
    private suspend fun readFinalHead(connection: Connection): ResponseHead {
        while (true) {
            val head = readHead(connection)
            if (head.status == HttpStatusCode.SwitchingProtocols) {
                throw IOException("The server switched protocols without being asked to")
            }
            if (head.status.value >= 200) return head
        }
    }

    private suspend fun readHead(connection: Connection): ResponseHead {
        // "HTTP/1.1 200 OK", where the reason is optional.
        val statusLine = connection.readLine()
        val parts = statusLine.split(' ', limit = 3)
        val code = parts.getOrNull(1)?.takeIf { it.length == 3 }?.toIntOrNull()
        val version = when (parts[0]) {
            "HTTP/1.1" -> HttpProtocolVersion.HTTP_1_1
            "HTTP/1.0" -> HttpProtocolVersion.HTTP_1_0
            else -> null
        }
        if (version == null || code == null) throw IOException("Not an HTTP response: ${statusLine.take(80)}")

        val headers = HeadersBuilder()
        var size = 0
        while (true) {
            val line = connection.readLine()
            if (line.isEmpty()) break
            size += line.length
            if (size > MAX_HEADERS) throw IOException("The response headers are longer than $MAX_HEADERS bytes")
            val colon = line.indexOf(':')
            if (colon <= 0) throw IOException("Not an HTTP header: ${line.take(80)}")
            try {
                headers.append(line.substring(0, colon), line.substring(colon + 1).trim())
            } catch (e: IllegalArgumentException) {
                throw IOException("Not an HTTP header: ${e.message}")
            }
        }
        val built = headers.build()
        val connectionOptions = built.getAll(HttpHeaders.Connection).orEmpty().joinToString(",").lowercase()
        return ResponseHead(
            version = version,
            status = HttpStatusCode.fromValue(code),
            headers = built,
            keepAlive = if (version == HttpProtocolVersion.HTTP_1_1) {
                "close" !in connectionOptions
            } else {
                "keep-alive" in connectionOptions
            },
        )
    }

    /** Returns the body, having taken over [connection]: it is released or closed when the body ends. */
    private suspend fun receiveBody(
        connection: Connection,
        method: HttpMethod,
        head: ResponseHead,
        key: String,
        callContext: CoroutineContext,
    ): ByteReadChannel {
        val chunked = head.headers.getAll(HttpHeaders.TransferEncoding).orEmpty()
            .any { it.contains("chunked", ignoreCase = true) }
        val hasNoBody = method == HttpMethod.Head || head.status.value == 204 || head.status.value == 304
        val length = when {
            hasNoBody -> 0L
            chunked -> null
            else -> contentLength(head.headers)
        }

        // Most AWS responses are small and arrive with their headers. Reading one here costs less
        // than a coroutine and a channel to stream it through.
        if (length != null && length <= SMALL_BODY) {
            val bytes = ByteArray(length.toInt())
            var filled = 0
            while (filled < bytes.size) {
                val count = connection.read((bytes.size - filled).toLong()) { source, start, end ->
                    source.copyInto(bytes, filled, start, end)
                }
                if (count < 0) throw truncated()
                filled += count
            }
            finish(connection, head, key)
            return if (bytes.isEmpty()) ByteReadChannel.Empty else ByteReadChannel(bytes)
        }

        var finished = false
        val writer = CoroutineScope(callContext).writer {
            suspend fun copy(count: Long) {
                var remaining = count
                while (remaining > 0) {
                    val read = connection.read(remaining) { source, start, end ->
                        channel.writeFully(source, start, end)
                    }
                    if (read < 0) throw truncated()
                    remaining -= read
                    // Whoever is reading an event stream needs each event as it arrives.
                    channel.flush()
                }
            }

            when {
                chunked -> {
                    while (true) {
                        val size = chunkSize(connection.readLine())
                        if (size == 0L) break
                        copy(size)
                        if (connection.readLine().isNotEmpty()) throw IOException("A chunk was longer than it said")
                    }
                    // Trailers, which nothing here uses.
                    while (connection.readLine().isNotEmpty()) Unit
                }

                length != null -> copy(length)

                else -> {
                    while (true) {
                        val read = connection.read(Long.MAX_VALUE) { source, start, end ->
                            channel.writeFully(source, start, end)
                        }
                        if (read < 0) break
                        channel.flush()
                    }
                }
            }
            finished = true
            val delimited = chunked || length != null
            finish(connection, if (delimited) head else head.copy(keepAlive = false), key)
        }
        // Not a catch in the block above, which never runs if the call is already cancelled.
        writer.job.invokeOnCompletion { if (!finished) connection.close() }
        return writer.channel
    }

    private fun finish(connection: Connection, head: ResponseHead, key: String) {
        if (head.keepAlive) release(connection, key) else connection.close(clean = true)
    }

    private fun contentLength(headers: Headers): Long? {
        val values = headers.getAll(HttpHeaders.ContentLength).orEmpty()
            .flatMap { it.split(',') }.map { it.trim() }.distinct()
        if (values.isEmpty()) return null
        return values.singleOrNull()?.toLongOrNull()?.takeIf { it >= 0 }
            ?: throw IOException("Not a valid Content-Length: $values")
    }

    private fun chunkSize(line: String): Long =
        line.substringBefore(';').trim().toLongOrNull(16)?.takeIf { it >= 0 }
            ?: throw IOException("Not a valid chunk size: ${line.take(80)}")

    private fun truncated() = IOException("The server closed the connection before the response was complete")

    private companion object {
        const val SMALL_BODY = 64 * 1024
        const val MAX_HEADERS = 1024 * 1024
        val CRLF = "\r\n".encodeToByteArray()
        val METHODS_WITH_BODY = setOf(HttpMethod.Post, HttpMethod.Put, HttpMethod.Patch)
    }
}
