package com.steamstreet.awskt.core

import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.security.KeyStore
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [StaleConnectionGuard] over TLS, which every AWS endpoint uses. The guard can check
 * without waiting only while the JDK's TLS socket returns the channel of the socket it wraps, which
 * these tests hold it to. And a TLS connection that is healthy can still have something to read, such as a TLS 1.3 session ticket.
 *
 * The client is a plain [OkHttpClient] wired to the guard as [awsHttpClient] wires it, because
 * [awsHttpClient] has no way to trust a test certificate.
 */
class StaleConnectionGuardTlsTest {
    private val directory: File = createTempDirectory("awskt-tls").toFile()
    private val trust: X509TrustManager
    private val context: SSLContext
    private val serverSocket: SSLServerSocket
    private val requestCounts: MutableList<AtomicInteger> = Collections.synchronizedList(mutableListOf())

    @Volatile
    private var closeAfterAnswering = false
    private val closed = CountDownLatch(1)

    private val guard = StaleConnectionGuard()
    private val channelsFound: MutableList<Boolean> = Collections.synchronizedList(mutableListOf())
    private val client: OkHttpClient

    init {
        val file = File(directory, "server.p12")
        val exit = ProcessBuilder(
            File(System.getProperty("java.home"), "bin/keytool").path, "-genkeypair", "-alias", "server",
            "-keyalg", "EC", "-dname", "CN=localhost", "-ext", "SAN=dns:localhost", "-validity", "2",
            "-storetype", "PKCS12", "-keystore", file.path, "-storepass", PASSWORD,
        ).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor()
        check(exit == 0) { "keytool failed with $exit" }

        val identity = KeyStore.getInstance("PKCS12").apply { file.inputStream().use { load(it, PASSWORD.toCharArray()) } }
        val trusted = KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setCertificateEntry("server", identity.getCertificate("server"))
        }
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            .apply { init(identity, PASSWORD.toCharArray()) }
        trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            .apply { init(trusted) }.trustManagers.filterIsInstance<X509TrustManager>().single()
        context = SSLContext.getInstance("TLS").apply { init(keys.keyManagers, arrayOf(trust), null) }
        serverSocket = context.serverSocketFactory
            .createServerSocket(0, 50, InetAddress.getLoopbackAddress()) as SSLServerSocket
        thread(isDaemon = true) { acceptConnections() }

        client = OkHttpClient.Builder()
            .connectionPool(ConnectionPool())
            .retryOnConnectionFailure(false)
            .socketFactory(ChannelSocketFactory)
            .sslSocketFactory(context.socketFactory, trust)
            .eventListener(guard.eventListener)
            .addInterceptor(guard.applicationInterceptor)
            .addNetworkInterceptor(guard.networkInterceptor)
            .addNetworkInterceptor { chain ->
                channelsFound += chain.connection()!!.socket().channel != null
                chain.proceed(chain.request())
            }
            .build()
    }

    @AfterTest
    fun cleanUp() {
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdown()
        serverSocket.close()
        directory.deleteRecursively()
    }

    @Test
    fun aHealthyConnectionIsReusedAndGivesItsChannel() {
        repeat(20) { assertEquals("{}", call()) }

        assertEquals(listOf(20), requests(), "a healthy connection was discarded")
        assertEquals(20, channelsFound.size)
        assertTrue(channelsFound.all { it }, "the guard would fall back to the read that waits")
    }

    @Test
    fun aConnectionTheServerClosedIsNotWrittenTo() {
        closeAfterAnswering = true
        assertEquals("{}", call())
        assertTrue(closed.await(5, TimeUnit.SECONDS), "the server did not close the connection")
        Thread.sleep(20)
        closeAfterAnswering = false
        assertEquals("{}", call())

        assertEquals(listOf(1, 1), requests(), "the request was written onto a closed connection")
    }

    private fun call(): String =
        client.newCall(Request.Builder().url("https://localhost:${serverSocket.localPort}/").build())
            .execute().use { it.body.string() }

    private fun requests(): List<Int> = synchronized(requestCounts) { requestCounts.map { it.get() } }

    private fun acceptConnections() {
        while (true) {
            val socket = try {
                serverSocket.accept()
            } catch (_: IOException) {
                return
            }
            val requests = AtomicInteger().also { requestCounts += it }
            thread(isDaemon = true) {
                try {
                    socket.use {
                        val input = it.getInputStream().bufferedReader()
                        while (generateSequence { input.readLine() }.takeWhile(String::isNotEmpty).count() > 0) {
                            requests.incrementAndGet()
                            it.getOutputStream().apply {
                                write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n{}".toByteArray())
                                flush()
                            }
                            if (closeAfterAnswering) break
                        }
                    }
                    closed.countDown()
                } catch (_: IOException) {
                    // The client went away. There is nothing to record.
                }
            }
        }
    }

    private companion object {
        const val PASSWORD = "changeit"
    }
}
