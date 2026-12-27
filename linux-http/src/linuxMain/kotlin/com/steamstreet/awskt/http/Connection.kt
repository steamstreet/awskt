@file:OptIn(ExperimentalForeignApi::class)

package com.steamstreet.awskt.http

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocPointerTo
import kotlinx.cinterop.convert
import kotlinx.cinterop.cstr
import kotlinx.cinterop.invoke
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.IOException
import platform.posix.AF_UNSPEC
import platform.posix.AI_ADDRCONFIG
import platform.posix.AI_NUMERICHOST
import platform.posix.CLOCK_BOOTTIME
import platform.posix.EAGAIN
import platform.posix.EINPROGRESS
import platform.posix.EINTR
import platform.posix.IPPROTO_TCP
import platform.posix.MSG_DONTWAIT
import platform.posix.MSG_NOSIGNAL
import platform.posix.MSG_PEEK
import platform.posix.SOCK_CLOEXEC
import platform.posix.SOCK_NONBLOCK
import platform.posix.SOCK_STREAM
import platform.posix.SOL_SOCKET
import platform.posix.SO_ERROR
import platform.posix.TCP_NODELAY
import platform.posix.addrinfo
import platform.posix.clock_gettime
import platform.posix.close
import platform.posix.connect
import platform.posix.errno
import platform.posix.freeaddrinfo
import platform.posix.gai_strerror
import platform.posix.getaddrinfo
import platform.posix.getenv
import platform.posix.getsockopt
import platform.posix.recv
import platform.posix.send
import platform.posix.setsockopt
import platform.posix.socket
import platform.posix.strerror
import platform.posix.timespec

/** A socket and, once [startTls] has run, the TLS session on it. Used by one request at a time. */
internal class Connection private constructor(private val fd: Int) {
    private var tls: TlsContext? = null
    private var session: COpaquePointer? = null
    private var closed = false

    // What has been read from the network and not yet consumed. 16 KB is the largest TLS record.
    private val buffer = ByteArray(16 * 1024)
    private var position = 0
    private var limit = 0

    var idleSince: Long = 0

    /** Whether this connection has bytes nobody asked for, which means it cannot be reused. */
    val hasUnreadBytes: Boolean get() = position < limit

    suspend fun write(bytes: ByteArray, start: Int = 0, end: Int = bytes.size) {
        var offset = start
        while (offset < end) offset += writeSome(bytes, offset, end)
    }

    private suspend fun writeSome(bytes: ByteArray, start: Int, end: Int): Int {
        while (true) {
            val count = bytes.usePinned { pinned ->
                val tls = tls
                if (tls != null) {
                    tls.api.ERR_clear_error()
                    tls.api.SSL_write(session, pinned.addressOf(start), end - start)
                } else {
                    send(fd, pinned.addressOf(start), (end - start).convert(), MSG_NOSIGNAL).toInt()
                }
            }
            if (count > 0) return count
            try {
                if (!awaitAfter(count, "write", reading = false)) throw IOException("The server ended the connection")
            } catch (e: IOException) {
                throw WriteFailedException(e.message!!)
            }
        }
    }

    /** Reads more into the buffer. Returns false at the end of the stream. */
    private suspend fun fill(): Boolean {
        check(position == limit)
        position = 0
        limit = 0
        while (true) {
            val count = buffer.usePinned { pinned ->
                val tls = tls
                if (tls != null) {
                    tls.api.ERR_clear_error()
                    tls.api.SSL_read(session, pinned.addressOf(0), buffer.size)
                } else {
                    recv(fd, pinned.addressOf(0), buffer.size.convert(), 0).toInt()
                }
            }
            if (count > 0) {
                limit = count
                return true
            }
            if (!awaitAfter(count, "read", reading = true)) return false
        }
    }

    /**
     * Deals with a read or write that returned [result] instead of moving any bytes: waits until it is
     * worth repeating, returns false if the server has ended the stream, or throws.
     */
    private suspend fun awaitAfter(result: Int, what: String, reading: Boolean): Boolean {
        val error = errno
        val tls = tls
        if (tls == null) {
            when {
                result == 0 -> return false
                error == EINTR -> {}
                error == EAGAIN -> if (reading) Reactor.awaitReadable(fd) else Reactor.awaitWritable(fd)
                else -> throw IOException("Could not $what: ${errorText(error)}")
            }
            return true
        }
        when (tls.api.SSL_get_error(session, result)) {
            SSL_ERROR_WANT_READ -> Reactor.awaitReadable(fd)
            SSL_ERROR_WANT_WRITE -> Reactor.awaitWritable(fd)
            SSL_ERROR_ZERO_RETURN -> return false
            SSL_ERROR_SYSCALL -> throw IOException("Could not $what: ${errorText(error)}")
            else -> throw IOException("Could not $what: ${tls.api.lastError()}")
        }
        return true
    }

    /** One line of a response's head, without its line ending. */
    suspend fun readLine(): String {
        var line: ByteArray? = null
        while (true) {
            if (position == limit && !fill()) {
                throw IOException("The server closed the connection before the response was complete")
            }
            var end = position
            while (end < limit && buffer[end] != LF) end++
            val piece = buffer.copyOfRange(position, end)
            line = if (line == null) piece else line + piece
            if (line.size > MAX_LINE) throw IOException("The response has a line longer than $MAX_LINE bytes")
            if (end < limit) {
                position = end + 1
                val length = if (line.isNotEmpty() && line.last() == CR) line.size - 1 else line.size
                return line.decodeToString(0, length)
            }
            position = limit
        }
    }

    /**
     * Hands [consume] up to [max] bytes as a range of an array that is only valid during the call.
     * Returns how many there were, or -1 at the end of the stream.
     */
    suspend inline fun read(max: Long, consume: (ByteArray, Int, Int) -> Unit): Int {
        if (!ensureBuffered()) return -1
        val count = minOf(max, (limit - position).toLong()).toInt()
        val start = position
        position += count
        consume(buffer, start, start + count)
        return count
    }

    private suspend fun ensureBuffered(): Boolean = position < limit || fill()

    /** Runs the TLS handshake and checks the certificate. [host] may be a name or an address. */
    suspend fun startTls(context: TlsContext, host: String) {
        val api = context.api
        val session = api.SSL_new(context.pointer)
            ?: throw TlsHandshakeException("SSL_new failed: ${api.lastError()}")
        tls = context
        this.session = session

        memScoped {
            val name = host.cstr.ptr
            val checked = if (isAddress(host)) {
                api.X509_VERIFY_PARAM_set1_ip_asc(api.SSL_get0_param(session), name)
            } else {
                api.SSL_ctrl(session, SSL_CTRL_SET_TLSEXT_HOSTNAME, 0, name)
                api.SSL_set1_host(session, name)
            }
            // Without this the certificate would be accepted for any host at all.
            if (checked != 1) throw TlsHandshakeException("Could not set the host name to verify: $host")
        }
        if (api.SSL_set_fd(session, fd) != 1) throw TlsHandshakeException("SSL_set_fd failed: ${api.lastError()}")

        while (true) {
            api.ERR_clear_error()
            val result = api.SSL_connect(session)
            if (result == 1) return
            val error = errno
            when (api.SSL_get_error(session, result)) {
                SSL_ERROR_WANT_READ -> Reactor.awaitReadable(fd)
                SSL_ERROR_WANT_WRITE -> Reactor.awaitWritable(fd)
                else -> {
                    val verification = api.SSL_get_verify_result(session)
                    if (verification != X509_V_OK) {
                        val reason = api.X509_verify_cert_error_string(verification)?.toKString()
                        throw UntrustedCertificateException("The certificate for $host was not accepted: $reason")
                    }
                    val detail = api.lastError()
                    throw TlsHandshakeException("The TLS handshake with $host failed: $detail (${errorText(error)})")
                }
            }
        }
    }

    /**
     * Whether the connection can carry another request. The server may have closed it since the last
     * one, and a request written to it then fails after it may have been received.
     */
    fun isReusable(): Boolean {
        if (hasUnreadBytes) return false
        val byte = ByteArray(1)
        return byte.usePinned { pinned ->
            val tls = tls
            if (tls != null) {
                // Not a peek at the socket: a healthy TLS 1.3 connection can hold session tickets
                // that have not been read yet. OpenSSL consumes those here and still wants more.
                tls.api.ERR_clear_error()
                val result = tls.api.SSL_peek(session, pinned.addressOf(0), 1)
                result <= 0 && tls.api.SSL_get_error(session, result) == SSL_ERROR_WANT_READ
            } else {
                recv(fd, pinned.addressOf(0), 1u, MSG_PEEK or MSG_DONTWAIT) < 0 && errno == EAGAIN
            }
        }
    }

    /** Closes the connection. [clean] tells the server so, which is only valid between requests. */
    fun close(clean: Boolean = false) {
        if (closed) return
        closed = true
        session?.let { session ->
            val api = tls!!.api
            if (clean) {
                api.ERR_clear_error()
                api.SSL_shutdown(session)
            }
            api.SSL_free(session)
        }
        close(fd)
    }

    companion object {
        /** Connects to the first of [host]'s addresses that answers. */
        suspend fun open(host: String, port: Int): Connection {
            val addresses = resolve(host, port)
            var failure: Throwable? = null
            for ((index, address) in addresses.withIndex()) {
                try {
                    val connected = if (index == addresses.lastIndex) {
                        connectTo(address)
                    } else {
                        // One address that does not answer must not use up the whole connect timeout.
                        openWithin(1_000) { connectTo(address) }
                    }
                    if (connected != null) return connected
                } catch (e: IOException) {
                    failure = e
                }
            }
            throw HttpConnectException("Could not connect to $host:$port: ${failure?.message ?: "no answer"}")
        }

        private suspend fun connectTo(address: Address): Connection {
            val fd = socket(address.family, SOCK_STREAM or SOCK_NONBLOCK or SOCK_CLOEXEC, 0)
            if (fd < 0) throw IOException(errorText(errno))
            try {
                memScoped {
                    val on = alloc<IntVar>().apply { value = 1 }
                    setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, on.ptr, sizeOf<IntVar>().convert())
                }
                val result = address.bytes.usePinned {
                    connect(fd, it.addressOf(0).reinterpret(), address.bytes.size.convert())
                }
                if (result != 0) {
                    if (errno != EINPROGRESS) throw IOException(errorText(errno))
                    Reactor.awaitWritable(fd)
                    val error = pendingError(fd)
                    if (error != 0) throw IOException(errorText(error))
                }
                return Connection(fd)
            } catch (t: Throwable) {
                close(fd)
                throw t
            }
        }

        private fun pendingError(fd: Int): Int = memScoped {
            val error = alloc<IntVar>()
            val size = alloc<platform.posix.socklen_tVar>().apply { value = sizeOf<IntVar>().convert() }
            if (getsockopt(fd, SOL_SOCKET, SO_ERROR, error.ptr, size.ptr) != 0) errno else error.value
        }

        // From openssl/ssl.h, openssl/tls1.h and openssl/x509_vfy.h.
        private const val SSL_ERROR_WANT_READ = 2
        private const val SSL_ERROR_WANT_WRITE = 3
        private const val SSL_ERROR_SYSCALL = 5
        private const val SSL_ERROR_ZERO_RETURN = 6
        private const val SSL_CTRL_SET_TLSEXT_HOSTNAME = 55
        private const val X509_V_OK = 0L

        private const val LF = '\n'.code.toByte()
        private const val CR = '\r'.code.toByte()
        private const val MAX_LINE = 256 * 1024
    }
}

/** Closes a connection that opens just as the time runs out, which `withTimeoutOrNull` would lose. */
internal suspend fun openWithin(millis: Long, open: suspend () -> Connection): Connection? {
    var opened: Connection? = null
    var kept = false
    try {
        withTimeoutOrNull(millis) {
            opened = open()
            kept = true
        } ?: run { kept = false }
        return opened.takeIf { kept }
    } catch (t: Throwable) {
        kept = false
        throw t
    } finally {
        if (!kept) opened?.close()
    }
}

/** The connection broke while the request was being written. The server may still have answered. */
internal class WriteFailedException(message: String) : IOException(message)

/** Kept apart from other handshake failures because it is the one worth another try. */
internal class UntrustedCertificateException(message: String) : IOException(message)

private class Address(val family: Int, val bytes: ByteArray)

/**
 * The lookup blocks and cannot be interrupted, so it runs on an I/O thread, in a scope of its own that
 * a cancelled request can walk away from. An address needs no lookup and stays on this thread.
 */
private suspend fun resolve(host: String, port: Int): List<Address> {
    lookUp(host, port, AI_NUMERICHOST).onSuccess { return it }
    return lookupScope.async { lookUp(host, port, AI_ADDRCONFIG) }.await().getOrThrow()
}

private val lookupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

private fun isAddress(host: String): Boolean = lookUp(host, 0, AI_NUMERICHOST).isSuccess

private fun lookUp(host: String, port: Int, flags: Int): Result<List<Address>> = memScoped {
    val hints = alloc<addrinfo>()
    platform.posix.memset(hints.ptr, 0, sizeOf<addrinfo>().convert())
    hints.ai_family = AF_UNSPEC
    hints.ai_socktype = SOCK_STREAM.convert()
    hints.ai_flags = flags
    val found = allocPointerTo<addrinfo>()
    val error = getaddrinfo(host, port.toString(), hints.ptr, found.ptr)
    if (error != 0) {
        return Result.failure(UnknownHostException("Could not resolve $host: ${gai_strerror(error)?.toKString()}"))
    }
    val addresses = ArrayList<Address>()
    var next = found.value
    while (next != null) {
        val info = next.pointed
        addresses.add(Address(info.ai_family, info.ai_addr!!.reinterpret<ByteVar>().readBytes(info.ai_addrlen.toInt())))
        next = info.ai_next
    }
    freeaddrinfo(found.value)
    Result.success(addresses)
}

internal fun errorText(error: Int): String =
    if (error == 0) "the connection was closed" else strerror(error)?.toKString() ?: "error $error"

internal fun environment(name: String): String? = getenv(name)?.toKString()?.takeIf { it.isNotBlank() }

/** Milliseconds on a clock that keeps going while Lambda has the environment suspended. */
internal fun uptimeMillis(): Long = memScoped {
    val now = alloc<timespec>()
    clock_gettime(CLOCK_BOOTTIME, now.ptr)
    now.tv_sec * 1_000 + now.tv_nsec / 1_000_000
}
