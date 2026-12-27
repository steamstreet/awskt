package com.steamstreet.awskt.http

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.ProxyBuilder
import io.ktor.client.engine.http
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.head
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.prepareGet
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.Url
import io.ktor.http.content.ByteArrayContent
import io.ktor.http.content.OutgoingContent
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.readLine
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.io.IOException
import kotlin.concurrent.AtomicInt
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LinuxHttpTest {
    private fun test(
        server: TestServer,
        configure: HttpClientConfig<LinuxHttpConfig>.() -> Unit = {},
        block: suspend CoroutineScope.(HttpClient, String) -> Unit,
    ) = runBlocking {
        val client = HttpClient(LinuxHttp) {
            engine { proxyFromEnvironment = false }
            configure()
        }
        try {
            withTimeout(20_000) { block(client, "http://127.0.0.1:${server.port}") }
        } finally {
            client.close()
            server.stop()
        }
    }

    // ---- Requests and responses

    @Test
    fun sendsARequestAndReadsTheAnswer() = test(TestServer {
        val request = readRequest()
        respond("${request.line}|${request.header("Host")}|${request.header("X-One")}|${request.body.decodeToString()}")
    }) { client, url ->
        val response = client.post("$url/a%20b?c=d%2Fe") {
            header("X-One", "1")
            setBody("héllo")
        }
        assertEquals(200, response.status.value)
        assertEquals("POST /a%20b?c=d%2Fe HTTP/1.1|${url.removePrefix("http://")}|1|héllo", response.bodyAsText())
    }

    @Test
    fun saysThatAPostHasNoBody() = test(TestServer {
        respond(readRequest().header("Content-Length").toString())
    }) { client, url -> assertEquals("0", client.post(url).bodyAsText()) }

    @Test
    fun sendsAndReceivesLargeBodies() {
        val large = ByteArray(5_000_000) { (it * 31).toByte() }
        test(TestServer {
            val body = readRequest().body
            write("HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\n\r\n")
            write(body)
        }) { client, url ->
            assertContentEquals(large, client.post(url) { setBody(ByteArrayContent(large)) }.bodyAsBytes())
        }
    }

    @Test
    fun streamsARequestBodyInChunks() = test(TestServer {
        val request = readRequest()
        respond("${request.header("Transfer-Encoding")} ${request.body.decodeToString()}")
    }) { client, url ->
        val body = object : OutgoingContent.WriteChannelContent() {
            override suspend fun writeTo(channel: ByteWriteChannel) = repeat(3) {
                channel.writeStringUtf8("part$it ")
                channel.flush()
                delay(10)
            }
        }
        assertEquals("chunked part0 part1 part2 ", client.post(url) { setBody(body) }.bodyAsText())
    }

    @Test
    fun aRequestBodyThatFailsFailsTheRequest() = test(TestServer {
        readRequest()
        respond("taken as complete")
    }) { client, url ->
        val body = object : OutgoingContent.WriteChannelContent() {
            override suspend fun writeTo(channel: ByteWriteChannel) {
                channel.writeStringUtf8("part")
                channel.flush()
                throw IOException("the source broke")
            }
        }
        // Many times, because the failure can arrive before, during or after a read of the body.
        repeat(200) {
            val failure = assertFailsWith<IOException> { client.post(url) { setBody(body) } }
            val messages = generateSequence<Throwable>(failure) { it.cause }.joinToString { it.message.orEmpty() }
            assertContains(messages, "source broke")
        }
    }

    @Test
    fun aRequestBodyShorterThanItsLengthFails() = test(TestServer { readRequest() }) { client, url ->
        val body = object : OutgoingContent.WriteChannelContent() {
            override val contentLength = 10L
            override suspend fun writeTo(channel: ByteWriteChannel) = channel.writeStringUtf8("four")
        }
        assertFailsWith<IOException> { client.post(url) { setBody(body) } }
    }

    @Test
    fun readsAnAnswerSentBeforeTheWholeRequestWasRead() = test(TestServer {
        readRequest(readBody = false)
        respond("too large", "Connection: close\r\n", "413 Payload Too Large")
        awaitClose()
    }) { client, url ->
        val body = ByteArray(200_000)
        assertEquals("too large", client.post(url) { setBody(ByteArrayContent(body)) }.bodyAsText())
    }

    @Test
    fun readsAChunkedResponse() = test(TestServer {
        readRequest()
        write("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5;x=y\r\nhello\r\n")
        write("6\r\n world\r\n0\r\nX-Trailer: 1\r\n\r\n")
        readRequest()
        respond("again")
    }) { client, url ->
        assertEquals("hello world", client.get(url).bodyAsText())
        assertEquals("again", client.get(url).bodyAsText())
    }

    @Test
    fun readsAResponseThatEndsWithTheConnection() = test(TestServer {
        readRequest()
        write("HTTP/1.1 200\r\n\r\nall of it")
    }) { client, url -> assertEquals("all of it", client.get(url).bodyAsText()) }

    @Test
    fun aHeadResponseHasNoBody() = test(TestServer {
        readRequest()
        write("HTTP/1.1 200 OK\r\nContent-Length: 500\r\n\r\n")
        readRequest()
        write("HTTP/1.1 204 No Content\r\n\r\n")
        readRequest()
        respond("body")
    }) { client, url ->
        assertEquals("500", client.head(url).headers["Content-Length"])
        assertEquals("", client.get(url).bodyAsText())
        assertEquals("body", client.get(url).bodyAsText())
    }

    @Test
    fun skipsInterimResponses() = test(TestServer {
        readRequest()
        write("HTTP/1.1 100 Continue\r\n\r\nHTTP/1.1 103 Early Hints\r\nLink: x\r\n\r\n")
        respond("final")
    }) { client, url -> assertEquals("final", client.get(url).bodyAsText()) }

    @Test
    fun aResponseCutShortIsAFailure() {
        listOf(
            "HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\nfour",
            "HTTP/1.1 200 OK\r\nContent-Length: 100000\r\n\r\nfour",
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n",
            "HTTP/1.1 200 OK\r\nContent-",
            "",
        ).forEach { answer ->
            test(TestServer {
                readRequest()
                write(answer)
            }) { client, url -> assertFailsWith<IOException>(answer) { client.get(url).bodyAsText() } }
        }
    }

    @Test
    fun aMalformedResponseIsAFailure() {
        listOf(
            "SSH-2.0-OpenSSH\r\n\r\n",
            "HTTP/1.1 OK\r\n\r\n",
            "HTTP/1.1 200 OK\r\nno colon\r\n\r\n",
            "HTTP/1.1 200 OK\r\nContent-Length: -1\r\n\r\n",
            "HTTP/1.1 200 OK\r\nContent-Length: 1\r\nContent-Length: 2\r\n\r\nab",
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\nzz\r\n",
        ).forEach { answer ->
            test(TestServer {
                readRequest()
                write(answer)
                awaitClose()
            }) { client, url -> assertFailsWith<IOException>(answer) { client.get(url).bodyAsText() } }
        }
    }

    @Test
    fun deliversAStreamAsItArrives() {
        val seen = AtomicInt(0)
        test(TestServer {
            readRequest()
            write("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n")
            // Each event goes out only once the client has read the one before.
            repeat(3) {
                while (seen.value < it) platform.posix.usleep(1_000u)
                write("6\r\nline$it\n\r\n")
            }
            write("0\r\n\r\n")
        }) { client, url ->
            client.prepareGet(url).execute { response ->
                val body = response.bodyAsChannel()
                repeat(3) {
                    assertEquals("line$it", body.readLine())
                    seen.incrementAndGet()
                }
                assertNull(body.readLine())
            }
        }
    }

    @Test
    fun aCallerThatBlocksWhileReadingDoesNotHoldUpOtherRequests() = test(TestServer {
        while (true) respond(readRequest().line)
    }) { client, url ->
        client.prepareGet(url).execute { response ->
            // Ktor runs this block in the engine's context, so on the wrong thread it would deadlock.
            assertEquals("GET /inner HTTP/1.1", runBlocking { client.get("$url/inner").bodyAsText() })
            assertEquals("GET / HTTP/1.1", response.bodyAsText())
        }
    }

    // ---- Connections

    @Test
    fun reusesAConnection() {
        val server = TestServer { while (true) respond(readRequest().line) }
        test(server) { client, url ->
            repeat(20) { client.get("$url/$it").bodyAsText() }
            assertEquals(1, server.connections.value)
        }
    }

    @Test
    fun doesNotReuseAConnectionTheServerHasClosed() {
        val server = TestServer {
            readRequest()
            respond("one") // and closes, without having said it would
        }
        test(server) { client, url ->
            repeat(5) {
                assertEquals("one", client.get(url).bodyAsText())
                delay(30)
            }
            assertEquals(5, server.connections.value)
        }
    }

    @Test
    fun doesNotReuseAConnectionThatHasBeenIdleTooLong() {
        val server = TestServer { while (true) respond(readRequest().line) }
        test(server, { engine { maxIdleMillis = 30 } }) { client, url ->
            client.get(url).bodyAsText()
            delay(60)
            client.get(url).bodyAsText()
            assertEquals(2, server.connections.value)
        }
    }

    @Test
    fun neverSendsARequestTwice() {
        val requests = AtomicInt(0)
        test(TestServer {
            readRequest()
            if (requests.incrementAndGet() == 1) {
                respond("first")
                readRequest()
                requests.incrementAndGet()
            }
        }) { client, url ->
            client.get(url).bodyAsText()
            assertFailsWith<IOException> { client.post(url) { setBody("write") } }
            assertEquals(2, requests.value)
        }
    }

    @Test
    fun manyRequestsAtOnceEachGetTheirOwnAnswer() {
        val server = TestServer(tls = true) { while (true) respond(readRequest().line) }
        test(server, trusting(TEST_CA)) { client, url ->
            val secure = url.replace("http:", "https:")
            repeat(5) { round ->
                (0 until 100).map { n -> async { client.get("$secure/$round/$n").bodyAsText() } }
                    .awaitAll().forEachIndexed { n, body -> assertEquals("GET /$round/$n HTTP/1.1", body) }
            }
        }
    }

    // ---- Timeouts, cancellation and failures

    @Test
    fun cancellingARequestClosesItsConnection() {
        val closed = AtomicInt(0)
        val server = TestServer {
            val request = readRequest()
            if (request.line.contains("/stall")) {
                awaitClose()
                closed.incrementAndGet()
            } else {
                respond("fine")
            }
        }
        test(server) { client, url ->
            val request = launch { client.get("$url/stall") }
            while (server.connections.value == 0) delay(5)
            delay(30)
            request.cancel()
            while (closed.value == 0) delay(5)
            assertEquals("fine", client.get(url).bodyAsText())
        }
    }

    @Test
    fun abandoningAStreamClosesItsConnection() {
        val closed = AtomicInt(0)
        test(TestServer {
            readRequest()
            write("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n4\r\none\n\r\n")
            awaitClose()
            closed.incrementAndGet()
        }) { client, url ->
            client.prepareGet(url).execute { assertEquals("one", it.bodyAsChannel().readLine()) }
            while (closed.value == 0) delay(5)
        }
    }

    @Test
    fun enforcesTheRequestTimeout() = test(TestServer {
        readRequest()
        awaitClose()
    }, { install(HttpTimeout) { requestTimeoutMillis = 100 } }) { client, url ->
        assertFailsWith<HttpRequestTimeoutException> { client.get(url) }
    }

    @Test
    fun theConnectTimeoutCoversTheHandshake() = test(TestServer {
        awaitClose() // a server that accepts and then says nothing
    }, { install(HttpTimeout) { connectTimeoutMillis = 100 } }) { client, url ->
        assertFailsWith<ConnectTimeoutException> { client.get(url.replace("http:", "https:")) }
    }

    @Test
    fun namesWhatWentWrongBeforeAnythingWasSent() {
        val server = TestServer {}
        test(server) { client, _ ->
            assertFailsWith<UnknownHostException> { client.get("http://no-such-host.invalid/") }
            assertFailsWith<HttpConnectException> { client.get("http://127.0.0.1:1/") }
        }
    }

    // ---- TLS

    private fun trusting(ca: String): HttpClientConfig<LinuxHttpConfig>.() -> Unit = {
        engine { caInfo = temporaryFile("ca-${ca.hashCode()}.pem", ca) }
    }

    private fun secureServer() = TestServer(tls = true) { while (true) respond(readRequest().line) }

    @Test
    fun acceptsACertificateFromATrustedRoot() {
        val server = secureServer()
        test(server, trusting(ANOTHER_CA + TEST_CA)) { client, _ ->
            repeat(3) {
                assertEquals("GET / HTTP/1.1", client.get("https://localhost:${server.port}/").bodyAsText())
            }
            assertEquals(1, server.connections.value)
            assertEquals("GET / HTTP/1.1", client.get("https://127.0.0.1:${server.port}/").bodyAsText())
        }
        // Still worth loading them all, so the one root was found without that.
        assertTrue(TlsContext.forFile(temporaryFile("ca-${(ANOTHER_CA + TEST_CA).hashCode()}.pem", ANOTHER_CA + TEST_CA)).loadAllRoots())
    }

    @Test
    fun rejectsACertificateFromAnyOtherRoot() {
        val server = secureServer()
        test(server, trusting(ANOTHER_CA)) { client, _ ->
            repeat(2) {
                assertFailsWith<TlsHandshakeException> { client.get("https://localhost:${server.port}/") }
            }
        }
    }

    @Test
    fun rejectsATrustedCertificateForAnotherAddress() {
        val server = secureServer()
        test(server, trusting(TEST_CA)) { client, _ ->
            val failure = assertFailsWith<TlsHandshakeException> { client.get("https://127.0.0.2:${server.port}/") }
            assertContains(failure.message!!, "mismatch")
        }
    }

    @Test
    fun verifiesTheHostBehindATunnel() {
        val proxy = TestServer {
            val target = readRequest().line
            write("HTTP/1.1 200 Connection established\r\n\r\n")
            startTls()
            respond("$target, then ${readRequest().line}")
        }
        test(proxy, {
            trusting(TEST_CA)()
            engine { this.proxy = ProxyBuilder.http(Url("http://127.0.0.1:${proxy.port}")) }
        }) { client, _ ->
            assertEquals(
                "CONNECT localhost:8443 HTTP/1.1, then GET /x HTTP/1.1",
                client.get("https://localhost:8443/x").bodyAsText(),
            )
            val failure = assertFailsWith<TlsHandshakeException> { client.get("https://example.com/") }
            assertContains(failure.message!!, "mismatch")
        }
    }

    @Test
    fun aDamagedRootDoesNotSpoilTheOthers() {
        val server = secureServer()
        val damaged = "-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----\n"
        test(server, trusting(damaged + TEST_CA)) { client, _ ->
            assertEquals("GET / HTTP/1.1", client.get("https://localhost:${server.port}/").bodyAsText())
        }
    }

    // ---- Proxies

    @Test
    fun sendsAPlainRequestThroughAProxy() {
        val proxy = TestServer {
            val request = readRequest()
            respond("${request.line} ${request.header("Host")} ${request.header("Proxy-Authorization")}")
        }
        test(proxy, { engine { this.proxy = ProxyBuilder.http(Url("http://u:p@127.0.0.1:${proxy.port}")) } }) { client, _ ->
            assertEquals(
                "GET http://example.invalid:80/x HTTP/1.1 example.invalid Basic dTpw",
                client.get("http://example.invalid/x").bodyAsText(),
            )
        }
    }

    @Test
    fun asksAProxyForATunnel() {
        val proxy = TestServer {
            respond("", status = if (readRequest().line == "CONNECT example.invalid:443 HTTP/1.1") "403 No" else "500 Bad")
        }
        test(proxy, { engine { this.proxy = ProxyBuilder.http(Url("http://127.0.0.1:${proxy.port}")) } }) { client, _ ->
            assertContains(
                assertFailsWith<HttpConnectException> { client.get("https://example.invalid/") }.message!!,
                "403",
            )
        }
    }

    @Test
    fun readsTheProxyFromTheEnvironmentAsCurlDoes() {
        fun proxy(url: String, vararg env: Pair<String, String>) = environmentProxy(Url(url), env.toMap()::get)?.host
        assertNull(proxy("https://a.com"))
        assertEquals("p", proxy("https://a.com", "https_proxy" to "http://p:1"))
        assertEquals("p", proxy("https://a.com", "HTTPS_PROXY" to "p:1"))
        assertEquals("p", proxy("http://a.com", "http_proxy" to "p:1"))
        assertNull(proxy("http://a.com", "HTTP_PROXY" to "p:1"))
        assertEquals("p", proxy("http://a.com", "ALL_PROXY" to "p:1"))
        assertNull(proxy("https://x.a.com", "https_proxy" to "p:1", "no_proxy" to "b.com, .a.com"))
        assertEquals("p", proxy("https://xa.com", "https_proxy" to "p:1", "no_proxy" to "a.com"))
        assertNull(proxy("https://a.com", "https_proxy" to "p:1", "NO_PROXY" to "*"))
    }

    // ---- Setup

    @Test
    fun aClientWithNoEngineNamedUsesThisOne() {
        val server = TestServer { respond(readRequest().line) }
        runBlocking {
            HttpClient { }.use { client ->
                assertTrue(client.engine is LinuxHttpEngine)
            }
        }
        server.stop()
    }
}
