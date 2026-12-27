package com.steamstreet.awskt.core

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.SocketChannel
import java.util.Collections
import java.util.WeakHashMap
import javax.net.SocketFactory

/**
 * Opens ordinary sockets that are backed by a [SocketChannel], so that [StaleConnectionGuard] can ask
 * the operating system whether one has anything to read without waiting for an answer. A socket made
 * by `Socket()` cannot be asked: its shortest question is a read with a 1 ms timeout.
 */
internal class ChannelSocketFactory : SocketFactory() {
    /** Weak, so that a connection the pool has dropped is not kept alive. */
    private val opened: MutableSet<SocketChannel> =
        Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))

    override fun createSocket(): Socket = SocketChannel.open().also { opened += it }.socket()

    override fun createSocket(host: String, port: Int): Socket =
        createSocket().connectOrClose(InetSocketAddress(host, port))

    override fun createSocket(host: String, port: Int, localHost: InetAddress?, localPort: Int): Socket =
        createSocket().connectOrClose(InetSocketAddress(host, port), InetSocketAddress(localHost, localPort))

    override fun createSocket(host: InetAddress, port: Int): Socket =
        createSocket().connectOrClose(InetSocketAddress(host, port))

    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
        createSocket().connectOrClose(InetSocketAddress(address, port), InetSocketAddress(localAddress, localPort))

    private fun Socket.connectOrClose(remote: InetSocketAddress, local: InetSocketAddress? = null): Socket {
        try {
            if (local != null) bind(local)
            connect(remote)
        } catch (failure: Throwable) {
            close()
            throw failure
        }
        return this
    }

    /**
     * The channel under [socket], or null if this factory did not open it. A TLS socket does not give
     * up the socket it wraps, but it does report that socket's addresses, and no two open connections
     * share both.
     */
    fun channelOf(socket: Socket): SocketChannel? {
        socket.channel?.let { return it }
        val local = socket.localSocketAddress
        val remote = socket.remoteSocketAddress ?: return null
        return synchronized(opened) {
            opened.firstOrNull {
                it.isOpen && it.socket().localSocketAddress == local && it.socket().remoteSocketAddress == remote
            }
        }
    }
}

/**
 * True when a read would return at once, with data, EOF or an error. Never waits. The channel must be
 * between exchanges, because it is in non-blocking mode while it is asked.
 */
internal fun SocketChannel.isReadable(): Boolean {
    configureBlocking(false)
    try {
        // Closing the selector deregisters the channel, which must happen before it can block again.
        return Selector.open().use { selector ->
            register(selector, SelectionKey.OP_READ)
            selector.selectNow() > 0
        }
    } finally {
        configureBlocking(true)
    }
}
