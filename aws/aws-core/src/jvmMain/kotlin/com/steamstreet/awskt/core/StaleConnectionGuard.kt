package com.steamstreet.awskt.core

import okhttp3.Call
import okhttp3.Connection
import okhttp3.EventListener
import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Response
import java.io.IOException
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.channels.SocketChannel
import java.util.Collections
import java.util.WeakHashMap

/**
 * Keeps [awsHttpClient] from writing a request onto a pooled connection that the server has
 * already closed, or has very probably forgotten.
 *
 * ### The defect this closes (3.1.2 and 3.1.3)
 *
 * The JVM engine turns OkHttp's `retryOnConnectionFailure` off, so that OkHttp cannot resend a
 * write that AWS may already have applied. That also stopped OkHttp from hiding the stale
 * keep-alive race: AWS closes an idle pooled connection, OkHttp hands it to the next call, the
 * request is written, and the read finds EOF before a status line
 * (`IOException: unexpected end of stream`). [classifyTransportFailure] calls that AMBIGUOUS, which
 * is correct, and so a non-idempotent write such as `PutEvents` surfaced the failure instead of
 * retrying. In production, a DynamoDB-stream Lambda that posts to EventBridge failed 24
 * invocations in its first burst after the upgrade. Lambda makes it worse: pooled connections
 * survive a freeze, and the server's idle timeout runs out while the process is frozen.
 *
 * ### Why the failure is not reclassified
 *
 * The obvious fix is to call "EOF before any response byte, on a reused connection" retryable,
 * which is roughly what browsers do. It cannot be made safe. From the client's side that failure is
 * the same as a server that read the whole request, perhaps applied it, and closed the connection
 * without answering. `AwsHttpClientJvmTest.theEngineDoesNotReplayARequestTheServerMayHaveApplied`
 * is exactly that case, and it must stay AMBIGUOUS. RFC 9110 §9.2.2 allows an automatic retry of a
 * non-idempotent request only with "some means to detect that the original request was never
 * applied", and an EOF after the write is not such a means. OkHttp does not claim otherwise:
 * `RetryAndFollowUpInterceptor.recover` treats every failure except `ConnectionShutdownException`
 * as possibly sent, and retries it anyway.
 *
 * ### What is done instead: decide before the first byte is written
 *
 * The only moment at which "the server has not seen this request" can be proved is before the
 * request is written. [networkInterceptor] runs after OkHttp has chosen a connection and before
 * `CallServerInterceptor` writes anything to it. For a reused HTTP/1.x connection it asks two
 * questions:
 *
 * 1. **Has it been idle for [maxIdleMillis] or longer?** Then it is closed without being probed.
 *    The limit is well under the idle timeouts AWS applies in practice, and it covers the cases a
 *    probe cannot see: a connection that a NAT or load balancer dropped silently, with no FIN, and
 *    a FIN that has not arrived yet because the process has just been thawed. Idle time is measured
 *    on both the monotonic clock and the wall clock, and the larger is taken, because a Lambda
 *    freeze is not guaranteed to advance the monotonic clock and the wall clock may step backwards.
 *    OkHttp's own pool measures only the monotonic clock, and it evicts from a background task that
 *    may not yet have run when the first call after a thaw takes a connection.
 * 2. **Has the peer already closed it?** The operating system says, without waiting, whether the
 *    socket has anything to read. If it has nothing, the connection is healthy. If it has something,
 *    a one-byte read with a 1 ms timeout finds out what: EOF, a reset or any unexpected byte means
 *    the connection is unusable, and a timeout means it was only a TLS record such as a session
 *    ticket. OkHttp runs that read itself, but only after 10 seconds of idleness. Here the check
 *    runs on every reuse, however briefly the connection was idle.
 *
 * ### Why every reuse is probed (3.1.13)
 *
 * Through 3.1.12 the probe ran only after a second of idleness, so that back-to-back calls would
 * not pay for it. The reasoning was that a server's idle timer cannot fire within a second. In the
 * EPG service on 3.1.11, about one `PutEvents` in a million still failed with
 * `unexpected end of stream` (`EOFException: \n not found: limit=0`), thrown from inside
 * [networkInterceptor]. The guard had passed the connection without probing it. Two things defeat
 * an idle threshold:
 *
 * - A server closes connections for reasons other than idleness, such as a connection's age, its
 *   request count or a host being drained. Such a close can come a moment after a response.
 * - Inside Lambda, neither clock is guaranteed to count the time the environment spent frozen. A
 *   connection that the server closed during a long freeze can then read as idle for milliseconds.
 *
 * In both cases the FIN has already arrived when the next call takes the connection, so the probe
 * sees it however short the measured idle time. `AwsHttpClientJvmTest` reproduces both cases, and
 * before 3.1.13 each failed with the production exception.
 *
 * ### Why the operating system is asked first (3.1.18)
 *
 * Through 3.1.17 every reuse ran the one-byte read, and a healthy connection cost its whole timeout,
 * well over a millisecond a call. That is most of the time a call to DynamoDB Local takes, and a
 * consumer's test suite ran 2.8 times as long. Only a [ChannelSocketFactory] socket can be asked
 * without waiting, so the client must open its connections through [socketFactory]. A connection
 * opened any other way, such as through a SOCKS proxy, still gets the timed read.
 *
 * A connection that fails either test is closed, and the attempt fails with
 * [StalePooledConnectionException] before anything is written. [applicationInterceptor] catches
 * that and runs the call again. OkHttp's route planner then finds the closed socket unhealthy and
 * moves on to another pooled connection or a new one. The retry is invisible to awskt's retry loop:
 * it costs no backoff and spends no retry budget. Should [MAX_STALE_DISCARDS] connections in a row
 * all be stale, the exception surfaces, and `platformTransportFailureHint` classifies it NOT_SENT,
 * which it provably is.
 *
 * ### What is left
 *
 * A server can still close a connection between the probe and the write, or close it for reasons
 * of its own after reading the request. Both remain AMBIGUOUS, as they must: retried for an
 * idempotent operation and surfaced for a write. The window is the gap between the probe and the
 * write. Two cases fall outside the guard altogether:
 *
 * - A FIN that has not reached the client yet. If a frozen environment did not receive the FIN,
 *   it may not arrive until after the thaw. Only the idle limit covers this, and only when a clock
 *   saw the freeze.
 * - A new connection that the server closes before reading the request. The guard checks only
 *   connections that have been released to the pool.
 *
 * An operation that needs to survive these can opt in to `RetryConfig.retryAmbiguousWrites`, but
 * only if a replayed write is acceptable to it.
 *
 * HTTP/2 connections are left alone. OkHttp reads their frames on a thread of its own, so a probe
 * would steal them, and it handles GOAWAY itself. Such a connection may also carry other calls'
 * streams, so closing it would break them.
 *
 * One guard serves every client that shares a pool, because a connection released by one client can
 * be acquired by another, and only the guard that saw it released knows how long it has been idle.
 */
internal class StaleConnectionGuard(
    private val maxIdleMillis: Long = DEFAULT_MAX_IDLE_MILLIS,
    private val nanoTime: () -> Long = System::nanoTime,
    private val currentTimeMillis: () -> Long = System::currentTimeMillis,
) {
    private class Release(val nanos: Long, val wallMillis: Long)

    /** Weak keys, so that this map does not keep alive a connection the pool has evicted. */
    private val releases: MutableMap<Connection, Release> = Collections.synchronizedMap(WeakHashMap())

    /** The channel under each connection that has been reused, so that it is looked up only once. */
    private val channels: MutableMap<Connection, SocketChannel> = Collections.synchronizedMap(WeakHashMap())

    /** Must open every connection in the pool, for the check on reuse to be free. */
    val socketFactory: ChannelSocketFactory = ChannelSocketFactory()

    /**
     * Records when each connection went back to the pool. A connection with no entry has never been
     * released, so it is fresh and there is nothing to check.
     */
    val eventListener: EventListener = object : EventListener() {
        override fun connectionReleased(call: Call, connection: Connection) {
            releases[connection] = Release(nanoTime(), currentTimeMillis())
        }
    }

    val networkInterceptor: Interceptor = Interceptor { chain ->
        val connection = chain.connection()
        val reason = if (connection != null) staleReason(connection) else null
        if (connection != null && reason != null) {
            try {
                connection.socket().close()
            } catch (_: IOException) {
                // Closing is best effort. The attempt is abandoned either way.
            }
            throw StalePooledConnectionException(reason)
        }
        chain.proceed(chain.request())
    }

    val applicationInterceptor: Interceptor = Interceptor { chain -> proceedPastStaleConnections(chain) }

    private fun proceedPastStaleConnections(chain: Interceptor.Chain): Response {
        var discarded = 0
        while (true) {
            try {
                return chain.proceed(chain.request())
            } catch (stale: StalePooledConnectionException) {
                if (++discarded >= MAX_STALE_DISCARDS) throw stale
            }
        }
    }

    private fun staleReason(connection: Connection): String? {
        val protocol = connection.protocol()
        if (protocol != Protocol.HTTP_1_1 && protocol != Protocol.HTTP_1_0) return null
        val released = releases[connection] ?: return null

        val idleMillis = maxOf(
            (nanoTime() - released.nanos) / 1_000_000,
            currentTimeMillis() - released.wallMillis,
        )
        if (idleMillis >= maxIdleMillis) return "idle for ${idleMillis}ms, at or over the ${maxIdleMillis}ms limit"
        if (hasSomethingToRead(connection) && peerHasClosed(connection.socket())) {
            return "closed by the server after ${idleMillis}ms idle"
        }
        return null
    }

    /** False only when the connection is certainly silent. True when it is not, or cannot be asked. */
    private fun hasSomethingToRead(connection: Connection): Boolean {
        val channel = channels[connection]
            ?: socketFactory.channelOf(connection.socket())?.also { channels[connection] = it }
            ?: return true
        return try {
            channel.isReadable()
        } catch (_: IOException) {
            true
        }
    }

    /**
     * True when the socket holds something other than silence: EOF, a reset, or bytes that no idle
     * HTTP/1.x connection should have. The connection is between exchanges, so OkHttp's own buffer
     * is empty and the read cannot take anything OkHttp would have wanted. On a TLS socket the read
     * consumes post-handshake records, such as a TLS 1.3 session ticket, without returning them, and
     * a close_notify reads as EOF.
     */
    private fun peerHasClosed(socket: Socket): Boolean {
        val readTimeout = socket.soTimeout
        return try {
            socket.soTimeout = 1
            socket.getInputStream().read()
            true
        } catch (_: SocketTimeoutException) {
            false
        } catch (_: IOException) {
            true
        } finally {
            try {
                socket.soTimeout = readTimeout
            } catch (_: IOException) {
                // A socket that cannot take a timeout is closed, and the exchange will find out.
            }
        }
    }

    internal companion object {
        /**
         * Well under the idle close AWS endpoints apply in practice. The AWS SDK for Java v2 keeps
         * idle connections for up to 60 seconds by default. Erring short costs one TLS handshake on
         * a call that follows a pause of 15 seconds or more.
         */
        const val DEFAULT_MAX_IDLE_MILLIS: Long = 15_000

        /**
         * Enough to walk past the stale connections a thawed Lambda would ordinarily hold for one
         * host. If this many in a row are stale, the failure goes to awskt's retry loop as NOT_SENT.
         */
        const val MAX_STALE_DISCARDS: Int = 32
    }
}

/**
 * A pooled connection was found stale and closed **before any byte of the request was written to
 * it**. That is what makes it [TransportFailure.NOT_SENT]: the server cannot have seen the request.
 * Thrown only by [StaleConnectionGuard.networkInterceptor].
 */
internal class StalePooledConnectionException(reason: String) :
    IOException("Discarded a stale pooled connection before writing the request: $reason")
