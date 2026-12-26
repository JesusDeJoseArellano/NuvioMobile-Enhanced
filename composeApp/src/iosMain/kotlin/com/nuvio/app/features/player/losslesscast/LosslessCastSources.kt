@file:OptIn(ExperimentalForeignApi::class)

package com.nuvio.app.features.player.losslesscast

import kotlin.concurrent.AtomicInt
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocPointerTo
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.Foundation.NSURL
import platform.posix.AF_INET
import platform.posix.EAGAIN
import platform.posix.EINTR
import platform.posix.EWOULDBLOCK
import platform.posix.FILE
import platform.posix.F_GETFL
import platform.posix.F_SETFL
import platform.posix.IPPROTO_TCP
import platform.posix.O_NONBLOCK
import platform.posix.POLLOUT
import platform.posix.SEEK_END
import platform.posix.SEEK_SET
import platform.posix.SHUT_RDWR
import platform.posix.SHUT_WR
import platform.posix.SOCK_STREAM
import platform.posix.SOL_SOCKET
import platform.posix.SO_ERROR
import platform.posix.SO_KEEPALIVE
import platform.posix.SO_NOSIGPIPE
import platform.posix.SO_RCVTIMEO
import platform.posix.TCP_NODELAY
import platform.posix.addrinfo
import platform.posix.close
import platform.posix.connect
import platform.posix.errno
import platform.posix.fclose
import platform.posix.fcntl
import platform.posix.fopen
import platform.posix.fread
import platform.posix.freeaddrinfo
import platform.posix.fseeko
import platform.posix.ftello
import platform.posix.getaddrinfo
import platform.posix.getsockopt
import platform.posix.poll
import platform.posix.pollfd
import platform.posix.recv
import platform.posix.send
import platform.posix.setsockopt
import platform.posix.shutdown
import platform.posix.socket
import platform.posix.socklen_tVar
import platform.posix.timeval

private const val CONNECT_TIMEOUT_MS = 6_000

internal val PosixSockets = LosslessCastSocketFactory { host, port -> PosixSocket(openSocket(host, port)) }

private fun openSocket(host: String, port: Int): Int = memScoped {
    val hints = alloc<addrinfo>()
    hints.ai_family = AF_INET
    hints.ai_socktype = SOCK_STREAM
    hints.ai_protocol = 0
    hints.ai_flags = 0
    hints.ai_addrlen = 0.convert()
    hints.ai_canonname = null
    hints.ai_addr = null
    hints.ai_next = null
    val found = allocPointerTo<addrinfo>()
    if (getaddrinfo(host, port.toString(), hints.ptr, found.ptr) != 0) throw LosslessCastIoException("Unknown address")
    val list = found.value ?: throw LosslessCastIoException("Unknown address")
    var fd = -1
    var ready = false
    try {
        val address = list.pointed
        fd = socket(address.ai_family, address.ai_socktype, address.ai_protocol)
        if (fd < 0) throw LosslessCastIoException("No socket")
        val on = alloc<IntVar>()
        on.value = 1
        setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, on.ptr, sizeOf<IntVar>().convert())
        setsockopt(fd, SOL_SOCKET, SO_KEEPALIVE, on.ptr, sizeOf<IntVar>().convert())
        setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, on.ptr, sizeOf<IntVar>().convert())

        // Connect without blocking, so that an address nobody answers at gives up in time.
        val flags = fcntl(fd, F_GETFL, 0)
        fcntl(fd, F_SETFL, flags or O_NONBLOCK)
        if (connect(fd, address.ai_addr, address.ai_addrlen) != 0) {
            val waiting = alloc<pollfd>()
            waiting.fd = fd
            waiting.events = POLLOUT.convert()
            waiting.revents = 0
            if (poll(waiting.ptr, 1.convert(), CONNECT_TIMEOUT_MS) != 1) throw LosslessCastIoException("No answer")
            val problem = alloc<IntVar>()
            problem.value = 0
            val size = alloc<socklen_tVar>()
            size.value = sizeOf<IntVar>().convert()
            getsockopt(fd, SOL_SOCKET, SO_ERROR, problem.ptr, size.ptr)
            if (problem.value != 0) throw LosslessCastIoException("Refused (${problem.value})")
        }
        fcntl(fd, F_SETFL, flags)
        val patience = alloc<timeval>()
        patience.tv_sec = 1.convert()
        patience.tv_usec = 0.convert()
        setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, patience.ptr, sizeOf<timeval>().convert())
        ready = true
        fd
    } finally {
        freeaddrinfo(list)
        if (!ready && fd >= 0) close(fd)
    }
}

private class PosixSocket(private val fd: Int) : LosslessCastSocket {
    private val open = AtomicInt(1)

    override fun read(buffer: ByteArray): Int {
        if (open.value == 0) return -1
        while (true) {
            val count = buffer.usePinned { recv(fd, it.addressOf(0), buffer.size.convert(), 0) }.toInt()
            if (count > 0) return count
            if (count == 0) return -1
            when (errno) {
                EINTR -> continue
                EAGAIN, EWOULDBLOCK -> return 0
                else -> return -1
            }
        }
    }

    override fun write(bytes: ByteArray, count: Int) {
        if (count == 0) return
        bytes.usePinned { pinned ->
            var sent = 0
            while (sent < count) {
                if (open.value == 0) throw LosslessCastIoException("Closed")
                val written = send(fd, pinned.addressOf(sent), (count - sent).convert(), 0).toInt()
                if (written > 0) {
                    sent += written
                } else if (written < 0 && errno == EINTR) {
                    continue
                } else {
                    throw LosslessCastIoException("Connection lost")
                }
            }
        }
    }

    override fun finishWriting() {
        if (open.value == 1) shutdown(fd, SHUT_WR)
    }

    override fun interrupt() {
        if (open.value == 1) shutdown(fd, SHUT_RDWR)
    }

    override fun close() {
        if (open.compareAndSet(1, 0)) platform.posix.close(fd)
    }
}

/** Opens a file on this phone, or one served by this phone's own streaming engines. */
internal fun openLocalContent(url: String, headers: Map<String, String>, position: Long): LosslessCastContent? =
    if (url.startsWith("http://", ignoreCase = true)) {
        openLoopback(url, headers, position)
    } else {
        localPath(url)?.let { path -> fopen(path, "rb")?.let { FileContent(it, position) } }
    }

internal fun localPath(url: String): String? =
    if (url.startsWith("file:", ignoreCase = true)) NSURL.URLWithString(url)?.path else url.takeIf { it.startsWith("/") }

private class FileContent(private val file: CPointer<FILE>, position: Long) : LosslessCastContent {
    override val size: Long

    init {
        fseeko(file, 0, SEEK_END)
        size = ftello(file)
        fseeko(file, position, SEEK_SET)
    }

    override fun read(buffer: ByteArray): Int {
        val count = buffer.usePinned { fread(it.addressOf(0), 1.convert(), buffer.size.convert(), file) }.toInt()
        return if (count > 0) count else -1
    }

    override fun close() {
        fclose(file)
    }
}

internal class BytesContent(private val bytes: ByteArray, position: Long) : LosslessCastContent {
    private var at = position.coerceIn(0L, bytes.size.toLong()).toInt()
    override val size: Long get() = bytes.size.toLong()

    override fun read(buffer: ByteArray): Int {
        if (at >= bytes.size) return -1
        val count = minOf(buffer.size, bytes.size - at)
        bytes.copyInto(buffer, 0, at, at + count)
        at += count
        return count
    }

    override fun close() = Unit
}

/** A plain ranged request to a server on this phone; no redirects or chunked replies. */
private fun openLoopback(url: String, headers: Map<String, String>, position: Long): LosslessCastContent? {
    val rest = url.substringAfter("://").substringBefore('#')
    val authority = rest.substringBefore('/').substringBefore('?')
    val target = rest.removePrefix(authority).ifEmpty { "/" }.let { if (it.startsWith("/")) it else "/$it" }
    val port = authority.substringAfterLast(':', "80").toIntOrNull() ?: return null
    val socket = PosixSockets.open("127.0.0.1", port)
    var keep = false
    try {
        val request = buildString {
            append("GET ").append(target).append(" HTTP/1.1\r\nHost: ").append(authority).append("\r\n")
            headers.forEach { (name, value) ->
                val ours = name.lowercase() in setOf("host", "range", "connection", "accept-encoding")
                if (!ours && '\n' !in value && '\r' !in value) append(name).append(": ").append(value).append("\r\n")
            }
            append("Range: bytes=").append(position).append("-\r\nAccept-Encoding: identity\r\nConnection: close\r\n\r\n")
        }
        socket.write(request.encodeToByteArray())
        val buffer = ByteArray(16 * 1024)
        var head = ByteArray(0)
        var quiet = 0
        while (true) {
            val count = socket.read(buffer)
            if (count < 0 || head.size > 64 * 1024 || count == 0 && ++quiet >= 60) return null
            head += buffer.copyOf(count)
            val end = head.endOfHeaders()
            if (end < 0) continue
            val lines = head.decodeToString(0, end).split("\r\n")
            val fields = lines.drop(1).associate { it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim() }
            val size = when (lines.first().split(' ').getOrNull(1)) {
                "206" -> fields["content-range"]?.substringAfterLast('/')?.toLongOrNull()
                "200" -> fields["content-length"]?.toLongOrNull()?.takeIf { position == 0L }
                else -> null
            } ?: return null
            keep = true
            return SocketContent(socket, size, head.copyOfRange(end + 4, head.size), size - position)
        }
    } finally {
        if (!keep) socket.close()
    }
}

private fun ByteArray.endOfHeaders(): Int {
    for (i in 0..size - 4) {
        if (this[i] == 13.toByte() && this[i + 1] == 10.toByte() && this[i + 2] == 13.toByte() && this[i + 3] == 10.toByte()) {
            return i
        }
    }
    return -1
}

private class SocketContent(
    private val socket: LosslessCastSocket,
    override val size: Long,
    private var first: ByteArray,
    private var left: Long,
) : LosslessCastContent {
    private var quiet = 0

    override fun read(buffer: ByteArray): Int {
        if (left <= 0) return -1
        if (first.isNotEmpty()) {
            val count = minOf(first.size, buffer.size)
            first.copyInto(buffer, 0, 0, count)
            first = first.copyOfRange(count, first.size)
            left -= count
            return count
        }
        val count = socket.read(buffer)
        if (count == 0) return if (++quiet >= 90) -1 else 0
        quiet = 0
        if (count > 0) left -= count
        return count
    }

    override fun close() = socket.close()
}
