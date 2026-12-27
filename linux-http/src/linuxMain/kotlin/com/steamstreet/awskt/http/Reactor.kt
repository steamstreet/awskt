@file:OptIn(ExperimentalForeignApi::class, InternalAPI::class)

package com.steamstreet.awskt.http

import io.ktor.utils.io.InternalAPI
import io.ktor.utils.io.locks.SynchronizedObject
import io.ktor.utils.io.locks.synchronized
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.io.IOException
import platform.linux.EPOLLIN
import platform.linux.EPOLLONESHOT
import platform.linux.EPOLLOUT
import platform.linux.EPOLLRDHUP
import platform.linux.EPOLL_CLOEXEC
import platform.linux.EPOLL_CTL_ADD
import platform.linux.EPOLL_CTL_MOD
import platform.linux.epoll_create1
import platform.linux.epoll_ctl
import platform.linux.epoll_event
import platform.linux.epoll_wait
import platform.posix.EINTR
import platform.posix.ENOENT
import platform.posix.errno
import kotlin.coroutines.resume

/**
 * Wakes a coroutine when a socket is ready. One thread, shared by every engine in the process and
 * started on first use, blocks in `epoll_wait`; nothing else in the engine blocks a thread except
 * name lookup.
 *
 * Each wait is one-shot and numbered. The number travels through epoll with the descriptor, so an
 * event left over from a cancelled wait, or from a closed socket whose descriptor has been reused,
 * matches no waiter and is dropped.
 */
internal object Reactor {
    private class Waiter(val id: Int, val continuation: CancellableContinuation<Unit>)

    private val lock = SynchronizedObject()
    private val waiters = HashMap<Int, Waiter>()
    private var nextId = 0

    private val epoll: Int by lazy {
        val fd = epoll_create1(EPOLL_CLOEXEC.convert())
        if (fd < 0) throw IOException("epoll_create1 failed: ${errorText(errno)}")
        startThread(fd)
        fd
    }

    suspend fun awaitReadable(fd: Int) = await(fd, EPOLLIN or EPOLLRDHUP)

    suspend fun awaitWritable(fd: Int) = await(fd, EPOLLOUT)

    /** Returns when [fd] is ready, or has failed: the caller's next read or write says which. */
    private suspend fun await(fd: Int, events: Int) {
        val epoll = epoll
        suspendCancellableCoroutine { continuation ->
            val waiter = synchronized(lock) {
                Waiter(nextId++, continuation).also { waiters[fd] = it }
            }
            continuation.invokeOnCancellation { remove(fd, waiter.id) }
            val error = register(epoll, fd, events, waiter.id)
            if (error != 0 && remove(fd, waiter.id) != null) {
                continuation.resumeWith(Result.failure(IOException("epoll_ctl failed: ${errorText(error)}")))
            }
        }
    }

    private fun remove(fd: Int, id: Int): Waiter? = synchronized(lock) {
        if (waiters[fd]?.id == id) waiters.remove(fd) else null
    }

    private fun register(epoll: Int, fd: Int, events: Int, id: Int): Int = memScoped {
        val event = alloc<epoll_event>()
        event.events = (events or EPOLLONESHOT).toUInt()
        event.data.u64 = (id.toUInt().toULong() shl 32) or fd.toUInt().toULong()
        if (epoll_ctl(epoll, EPOLL_CTL_MOD, fd, event.ptr) == 0) return 0
        if (errno != ENOENT) return errno
        if (epoll_ctl(epoll, EPOLL_CTL_ADD, fd, event.ptr) == 0) 0 else errno
    }

    @OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class)
    private fun startThread(epoll: Int) {
        CoroutineScope(newSingleThreadContext("awskt-http")).launch {
            memScoped {
                val events = allocArray<epoll_event>(MAX_EVENTS)
                while (true) {
                    val count = epoll_wait(epoll, events, MAX_EVENTS, -1)
                    if (count < 0) {
                        if (errno == EINTR) continue
                        error("epoll_wait failed: ${errorText(errno)}")
                    }
                    for (index in 0 until count) {
                        val data = events[index].data.u64
                        val waiter = remove(data.toUInt().toInt(), (data shr 32).toUInt().toInt())
                        waiter?.continuation?.resume(Unit)
                    }
                }
            }
        }
    }

    private const val MAX_EVENTS = 64
}
