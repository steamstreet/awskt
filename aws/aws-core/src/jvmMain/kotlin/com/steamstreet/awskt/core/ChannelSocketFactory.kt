package com.steamstreet.awskt.core

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.SocketChannel
import javax.net.SocketFactory

/**
 * Opens ordinary sockets that are backed by a [SocketChannel], so that [StaleConnectionGuard] can ask
 * the operating system whether one has anything to read without waiting for an answer. A socket made
 * by `Socket()` cannot be asked: its shortest question is a read with a 1 ms timeout. A TLS socket
 * wrapped around one of these returns the same channel.
 */
internal object ChannelSocketFactory : SocketFactory() {
    override fun createSocket(): Socket = SocketChannel.open().socket()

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
