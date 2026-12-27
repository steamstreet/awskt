@file:OptIn(ExperimentalForeignApi::class)

package com.steamstreet.awskt.http

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.cstr
import kotlinx.cinterop.invoke
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.posix.AF_INET
import platform.posix.MSG_NOSIGNAL
import platform.posix.RTLD_NOW
import platform.posix.SHUT_RDWR
import platform.posix.SOCK_STREAM
import platform.posix.accept
import platform.posix.bind
import platform.posix.close
import platform.posix.dlopen
import platform.posix.dlsym
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fputs
import platform.posix.getpid
import platform.posix.getsockname
import platform.posix.listen
import platform.posix.recv
import platform.posix.send
import platform.posix.shutdown
import platform.posix.sockaddr_in
import platform.posix.socket
import platform.posix.socklen_tVar
import kotlin.concurrent.AtomicInt
import kotlin.native.concurrent.ObsoleteWorkersApi
import kotlin.native.concurrent.TransferMode
import kotlin.native.concurrent.Worker

/** A blocking HTTP server on every local address that gives each connection its own thread and runs [serve] on it. */
@OptIn(ObsoleteWorkersApi::class)
internal class TestServer(private val tls: Boolean = false, private val serve: Peer.() -> Unit) {
    private val listener = socket(AF_INET, SOCK_STREAM, 0)
    val connections = AtomicInt(0)
    val port: Int

    init {
        port = memScoped {
            val address = alloc<sockaddr_in>()
            address.sin_family = AF_INET.convert()
            address.sin_addr.s_addr = 0u
            address.sin_port = 0u
            check(bind(listener, address.ptr.reinterpret(), sizeOf<sockaddr_in>().convert()) == 0)
            check(listen(listener, 256) == 0)
            val size = alloc<socklen_tVar>().apply { value = sizeOf<sockaddr_in>().convert() }
            getsockname(listener, address.ptr.reinterpret(), size.ptr)
            val raw = address.sin_port.toInt()
            ((raw and 0xff) shl 8) or (raw shr 8)
        }
        Worker.start().execute(TransferMode.SAFE, { this }) { server -> server.acceptAll() }
    }

    private fun acceptAll() {
        while (true) {
            val fd = accept(listener, null, null)
            if (fd < 0) {
                close(listener)
                return
            }
            connections.incrementAndGet()
            Worker.start().execute(TransferMode.SAFE, { this to fd }) { (server, fd) -> server.handle(fd) }
        }
    }

    private fun handle(fd: Int) {
        val peer = Peer(fd)
        try {
            if (tls) peer.startTls()
            peer.serve()
        } catch (_: PeerGone) {
        }
        peer.close()
    }

    /** The accepting thread closes the socket, so that its descriptor is not reused under it. */
    fun stop() {
        shutdown(listener, SHUT_RDWR)
    }
}

private class PeerGone : RuntimeException()

internal class Request(val line: String, val headers: List<String>, val body: ByteArray) {
    fun header(name: String): String? =
        headers.firstOrNull { it.startsWith("$name:", ignoreCase = true) }?.substringAfter(':')?.trim()
}

/** The server's end of one connection. */
internal class Peer(private val fd: Int) {
    private var session: COpaquePointer? = null
    private val pending = ArrayDeque<Byte>()
    private var closed = false

    fun startTls() {
        val accepted = ServerTls.newSession(serverContext)
        ServerTls.setFd(accepted, fd)
        if (ServerTls.accept(accepted) != 1) throw PeerGone()
        session = accepted
    }

    private fun more(): Boolean {
        val buffer = ByteArray(65536)
        val count = buffer.usePinned {
            if (session != null) {
                ServerTls.read(session, it.addressOf(0), buffer.size)
            } else {
                recv(fd, it.addressOf(0), buffer.size.convert(), 0).toInt()
            }
        }
        if (count <= 0) return false
        repeat(count) { pending.addLast(buffer[it]) }
        return true
    }

    private fun next(): Byte {
        if (pending.isEmpty() && !more()) throw PeerGone()
        return pending.removeFirst()
    }

    private fun line(): String {
        val line = StringBuilder()
        while (true) {
            val char = next().toInt().toChar()
            if (char == '\n') return line.toString().removeSuffix("\r")
            line.append(char)
        }
    }

    /** Ends the connection's handler if the client has gone. */
    fun readRequest(readBody: Boolean = true): Request {
        val line = line()
        val headers = generateSequence { line().ifEmpty { null } }.toList()
        val head = Request(line, headers, ByteArray(0))
        if (!readBody) return head
        val body = ArrayList<Byte>()
        if (head.header("Transfer-Encoding") == "chunked") {
            while (true) {
                val size = line().toInt(16)
                repeat(size) { body.add(next()) }
                line()
                if (size == 0) break
            }
        } else {
            repeat(head.header("Content-Length")?.toInt() ?: 0) { body.add(next()) }
        }
        return Request(line, headers, body.toByteArray())
    }

    fun write(text: String) = write(text.encodeToByteArray())

    fun write(bytes: ByteArray) {
        var offset = 0
        while (offset < bytes.size) {
            val count = bytes.usePinned {
                if (session != null) {
                    ServerTls.write(session, it.addressOf(offset), bytes.size - offset)
                } else {
                    send(fd, it.addressOf(offset), (bytes.size - offset).convert(), MSG_NOSIGNAL).toInt()
                }
            }
            if (count <= 0) throw PeerGone()
            offset += count
        }
    }

    fun respond(body: String, headers: String = "", status: String = "200 OK") =
        write("HTTP/1.1 $status\r\nContent-Length: ${body.encodeToByteArray().size}\r\n$headers\r\n$body")

    /** Returns when the client closes the connection. */
    fun awaitClose() {
        while (more()) pending.clear()
    }

    fun close() {
        if (closed) return
        closed = true
        if (session != null) ServerTls.shutdown(session)
        shutdown(fd, SHUT_RDWR)
        close(fd)
    }
}

/** The server half of OpenSSL, which the engine itself has no use for. */
private object ServerTls {
    private val ssl = dlopen("libssl.so.3", RTLD_NOW)!!

    private fun <T : Function<*>> symbol(name: String): CPointer<CFunction<T>> = dlsym(ssl, name)!!.reinterpret()

    val method = symbol<() -> COpaquePointer?>("TLS_server_method")
    val newContext = symbol<(COpaquePointer?) -> COpaquePointer?>("SSL_CTX_new")
    val useCertificate = symbol<(COpaquePointer?, CPointer<ByteVar>?, Int) -> Int>("SSL_CTX_use_certificate_file")
    val useKey = symbol<(COpaquePointer?, CPointer<ByteVar>?, Int) -> Int>("SSL_CTX_use_PrivateKey_file")
    val newSession = symbol<(COpaquePointer?) -> COpaquePointer?>("SSL_new")
    val setFd = symbol<(COpaquePointer?, Int) -> Int>("SSL_set_fd")
    val accept = symbol<(COpaquePointer?) -> Int>("SSL_accept")
    val read = symbol<(COpaquePointer?, COpaquePointer?, Int) -> Int>("SSL_read")
    val write = symbol<(COpaquePointer?, COpaquePointer?, Int) -> Int>("SSL_write")
    val shutdown = symbol<(COpaquePointer?) -> Int>("SSL_shutdown")
}

private val serverContext: COpaquePointer by lazy {
    memScoped {
        val context = ServerTls.newContext(ServerTls.method())!!
        check(ServerTls.useCertificate(context, temporaryFile("leaf.pem", LEAF_CERTIFICATE).cstr.ptr, 1) == 1)
        check(ServerTls.useKey(context, temporaryFile("leaf.key", LEAF_KEY).cstr.ptr, 1) == 1)
        context
    }
}

internal fun temporaryFile(name: String, content: String): String {
    val path = "/tmp/awskt-http-${getpid()}-$name"
    val file = fopen(path, "w")!!
    fputs(content, file)
    fclose(file)
    return path
}

// Made for these tests with `openssl req` and `openssl x509`, valid until 2126. The leaf is for
// `localhost` and 127.0.0.1, and is signed by TEST_CA. Nothing trusts either of them.

internal val TEST_CA = """
-----BEGIN CERTIFICATE-----
MIIBpzCCAU2gAwIBAgIUXjctXbfvXrPfjxzzjwULfoQx0kkwCgYIKoZIzj0EAwIw
KDEOMAwGA1UECgwFYXdza3QxFjAUBgNVBAMMDWF3c2t0IHRlc3QgQ0EwIBcNMjYx
MjI3MDAyMDM5WhgPMjEyNjEyMDMwMDIwMzlaMCgxDjAMBgNVBAoMBWF3c2t0MRYw
FAYDVQQDDA1hd3NrdCB0ZXN0IENBMFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAE
byzd21PEvc3KY1SwmEpYak/DEq5FlVeQxi7scYMYMYAqNNbUADglr2HY0hJFka6l
gx0sgbVrwYL4VlvRACBUkKNTMFEwHQYDVR0OBBYEFGYzY+oNFnOKv+j4DhnGs6pH
HHX8MB8GA1UdIwQYMBaAFGYzY+oNFnOKv+j4DhnGs6pHHHX8MA8GA1UdEwEB/wQF
MAMBAf8wCgYIKoZIzj0EAwIDSAAwRQIhAJlgc3ibyP6oyIM2MBtZE8Zk1p0Gt+Yk
2llw36Q4D095AiAbpuU8/oE9W7vpupJHzA8q3Nfj+2Czxn5yNFdj6TQX0A==
-----END CERTIFICATE-----
""".trimStart()

internal val ANOTHER_CA = """
-----BEGIN CERTIFICATE-----
MIIBoTCCAUegAwIBAgIUEy3cU+24R2InWx46v9v7Jk3zkbAwCgYIKoZIzj0EAwIw
JTEOMAwGA1UECgwFYXdza3QxEzARBgNVBAMMCmFub3RoZXIgQ0EwIBcNMjYxMjI3
MDAyMDM5WhgPMjEyNjEyMDMwMDIwMzlaMCUxDjAMBgNVBAoMBWF3c2t0MRMwEQYD
VQQDDAphbm90aGVyIENBMFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAExmBBVAp9
qif7LyA05VCmOK5fVBJ1FaaUxIy1wf2zVfMBzin4jqr9ZqCKJvsG2uzqkYggCDCS
ERQuKUlSczyaraNTMFEwHQYDVR0OBBYEFMObsII2m0k5GcshNjRKyQW6KZEXMB8G
A1UdIwQYMBaAFMObsII2m0k5GcshNjRKyQW6KZEXMA8GA1UdEwEB/wQFMAMBAf8w
CgYIKoZIzj0EAwIDSAAwRQIhANaHlHS7uhpi/mRHxhr23vIVL9htcr40Cr/9wx33
mrWqAiADkmYnufUvoXoZCs9yVRo85/5QJqF6MGMm4TN52TRxEA==
-----END CERTIFICATE-----
""".trimStart()

private val LEAF_CERTIFICATE = """
-----BEGIN CERTIFICATE-----
MIIBqTCCAU+gAwIBAgIUHFVRdONZ5eACxSiM9s83Tj926ZkwCgYIKoZIzj0EAwIw
KDEOMAwGA1UECgwFYXdza3QxFjAUBgNVBAMMDWF3c2t0IHRlc3QgQ0EwIBcNMjYx
MjI3MDAyMDM5WhgPMjEyNjEyMDMwMDIwMzlaMBQxEjAQBgNVBAMMCWxvY2FsaG9z
dDBZMBMGByqGSM49AgEGCCqGSM49AwEHA0IABM3Hnc48E+5KsG8Fs56oV2S7bfRU
zy+JMYh+5MSpQL/nNvKjkJ/43mEwanYym3ijiCd6h0Q79zB79MNaZQ5hN5yjaTBn
MBoGA1UdEQQTMBGCCWxvY2FsaG9zdIcEfwAAATAJBgNVHRMEAjAAMB0GA1UdDgQW
BBRslGP230pjmi9MXxmmM8rs2n/2SjAfBgNVHSMEGDAWgBRmM2PqDRZzir/o+A4Z
xrOqRxx1/DAKBggqhkjOPQQDAgNIADBFAiEAjIKxeROrIsRDKhOfOzheJN2S8tEH
6fZhTEFU5EKNBagCIExB8Fh89BvBiDiEDYETAIGbJKgiwlYj38V2ByDaUYhJ
-----END CERTIFICATE-----
""".trimStart()

private val LEAF_KEY = """
-----BEGIN PRIVATE KEY-----
MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQgJez7YZX3453dCEDe
JWQpxGTW8Z5K7n5CULD1nZ8eXAmhRANCAATNx53OPBPuSrBvBbOeqFdku230VM8v
iTGIfuTEqUC/5zbyo5Cf+N5hMGp2Mpt4o4gneodEO/cwe/TDWmUOYTec
-----END PRIVATE KEY-----
""".trimStart()
