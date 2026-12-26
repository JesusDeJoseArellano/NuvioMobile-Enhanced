package com.nuvio.app.features.player.losslesscast

import java.io.BufferedInputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Talks to the Lossless Caster app on a TV. This file has no Android dependencies.
 *
 * Every connection is opened from this device: one carries commands and status as lines of
 * URL-encoded pairs, and a few spare ones wait at the TV so that it can ask for local files.
 */
internal data class LosslessCastDevice(val id: String, val name: String, val host: String)

internal class LosslessCastCodeException(val deviceId: String) : IOException("Pairing code needed")

internal class LosslessCastException(val reason: Reason) : IOException(reason.name) {
    enum class Reason { Unreachable, Locked, Outdated }
}

internal data class LosslessCastStatus(
    val key: String = "",
    val state: String = "",
    val error: String = "",
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val bufferedMs: Long = 0L,
    val volume: Float = 1f,
)

internal class LosslessCastContent(val size: Long, val stream: InputStream) : Closeable {
    override fun close() = stream.close()
}

internal interface LosslessCastListener {
    fun onStatus(status: LosslessCastStatus)
    fun onReconnected(status: LosslessCastStatus?)
    fun onClosed()
}

internal object LosslessCastWire {
    fun encode(vararg pairs: Pair<String, Any>): ByteArray = (text(pairs.toList()) + "\n").toByteArray()

    fun text(pairs: List<Pair<String, Any>>): String = pairs.joinToString("&") { (key, value) ->
        URLEncoder.encode(key, "UTF-8") + "=" + URLEncoder.encode(value.toString(), "UTF-8")
    }

    fun decode(line: String): Map<String, String> = line.split('&').filter { '=' in it }.associate {
        URLDecoder.decode(it.substringBefore('='), "UTF-8") to
            URLDecoder.decode(it.substringAfter('='), "UTF-8")
    }

    fun readLine(input: InputStream): Map<String, String> {
        val line = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) throw IOException("Connection closed")
            if (c == '\n'.code) return decode(line.toString())
            if (line.length >= 65_536) throw IOException("Message too long")
            line.append(c.toChar())
        }
    }
}

internal class LosslessCastClient private constructor(
    val device: LosslessCastDevice,
    private val code: String,
    private var link: Link,
    private val content: (key: String, position: Long) -> LosslessCastContent?,
) {
    private class Link(val socket: Socket, val input: InputStream, val session: String) {
        @Volatile var alive = true
        val spare = Semaphore(SPARE_CONNECTIONS)

        fun close() {
            alive = false
            runCatching { socket.close() }
        }
    }

    @Volatile var listener: LosslessCastListener? = null
    @Volatile var status = LosslessCastStatus()
        private set
    @Volatile private var closed = false
    private val sendLock = Any()

    val isClosed: Boolean get() = closed

    /** Sends a command; false when the TV can't be reached at the moment. Not for the main thread. */
    fun send(vararg pairs: Pair<String, Any>): Boolean {
        val current = link
        return try {
            synchronized(sendLock) { current.socket.getOutputStream().write(LosslessCastWire.encode(*pairs)) }
            true
        } catch (_: IOException) {
            current.close()
            false
        }
    }

    fun close() {
        closed = true
        link.close()
    }

    private fun run(current: Link) {
        thread(name = "lossless-cast-status", isDaemon = true) { listen(current) }
        thread(name = "lossless-cast-ping", isDaemon = true) {
            while (current.alive) {
                Thread.sleep(PING_MS)
                if (current.alive) send("cmd" to "ping")
            }
        }
        thread(name = "lossless-cast-spares", isDaemon = true) {
            while (current.alive) {
                if (current.spare.tryAcquire(1, TimeUnit.SECONDS)) {
                    thread(name = "lossless-cast-content", isDaemon = true) { waitForRequest(current) }
                }
            }
        }
    }

    private fun listen(current: Link) {
        var saidBye = false
        try {
            while (true) {
                val message = LosslessCastWire.readLine(current.input)
                if (message["event"] == "bye") {
                    saidBye = true
                    break
                }
                if ("event" in message) continue
                status = message.toStatus()
                if (!closed) listener?.onStatus(status)
            }
        } catch (_: IOException) {
            // handled below
        } catch (_: IllegalArgumentException) {
            // handled below
        }
        current.close()
        if (closed) return
        if (saidBye || !reconnect()) {
            closed = true
            listener?.onClosed()
        }
    }

    private fun reconnect(): Boolean {
        val end = System.nanoTime() + RECONNECT_MS * 1_000_000
        while (!closed && System.nanoTime() < end) {
            val next = try {
                open(device.host, code).second
            } catch (_: IOException) {
                Thread.sleep(1_500)
                continue
            }
            if (closed) {
                next.close()
                return true
            }
            val first = runCatching {
                var message = LosslessCastWire.readLine(next.input)
                while ("event" in message) message = LosslessCastWire.readLine(next.input)
                message.toStatus()
            }.getOrNull()
            link = next
            if (first != null) status = first
            run(next)
            listener?.onReconnected(first)
            return true
        }
        return closed
    }

    private fun waitForRequest(current: Link) {
        var waiting = true
        try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(device.host, PORT), CONNECT_MS)
                socket.tcpNoDelay = true
                socket.keepAlive = true
                socket.soTimeout = 1_000
                socket.getOutputStream().write(
                    LosslessCastWire.encode("type" to "pipe", "session" to current.session),
                )
                val line = StringBuilder()
                while (true) {
                    if (!current.alive) return
                    val c = try {
                        socket.getInputStream().read()
                    } catch (_: SocketTimeoutException) {
                        continue
                    }
                    if (c < 0) {
                        Thread.sleep(500)
                        return
                    }
                    if (c == '\n'.code) break
                    line.append(c.toChar())
                }
                waiting = false
                current.spare.release()
                socket.soTimeout = 0
                serve(socket, LosslessCastWire.decode(line.toString()))
            }
        } catch (_: IOException) {
            if (waiting) Thread.sleep(1_000)
        } catch (_: IllegalArgumentException) {
            // a malformed request: drop it
        } finally {
            if (waiting) current.spare.release()
        }
    }

    private fun serve(socket: Socket, request: Map<String, String>) {
        val output = socket.getOutputStream()
        val position = request["pos"]?.toLongOrNull() ?: 0L
        val item = runCatching { content(request["key"].orEmpty(), position) }.getOrNull()
        if (item == null) {
            output.write(LosslessCastWire.encode("ok" to 0))
            return
        }
        item.use {
            output.write(LosslessCastWire.encode("ok" to 1, "size" to it.size))
            it.stream.copyTo(output, 256 * 1024)
        }
        // Let the TV read what is still on its way before the connection closes.
        socket.shutdownOutput()
        socket.soTimeout = 120_000
        while (socket.getInputStream().read() >= 0) { /* wait */ }
    }

    companion object {
        const val PORT = 8766
        const val DISCOVERY_PORT = 8767
        private const val MIN_VERSION = 3
        private const val SPARE_CONNECTIONS = 3
        private const val CONNECT_MS = 6_000
        private const val SILENCE_MS = 10_000
        private const val PING_MS = 4_000L
        private const val RECONNECT_MS = 60_000L

        /** Blocks. Throws [LosslessCastCodeException] when the TV wants a (different) pairing code. */
        fun connect(
            host: String,
            code: String,
            content: (key: String, position: Long) -> LosslessCastContent?,
        ): LosslessCastClient {
            val (device, link) = open(host, code)
            return LosslessCastClient(device, code, link, content).also { it.run(link) }
        }

        private fun open(host: String, code: String): Pair<LosslessCastDevice, Link> {
            val socket = Socket()
            try {
                socket.connect(InetSocketAddress(host, PORT), CONNECT_MS)
                socket.tcpNoDelay = true
                socket.soTimeout = SILENCE_MS
                socket.getOutputStream().write(
                    LosslessCastWire.encode("type" to "control", "code" to code, "app" to "phone"),
                )
                val input = BufferedInputStream(socket.getInputStream())
                val hello = LosslessCastWire.readLine(input)
                val device = LosslessCastDevice(hello["id"].orEmpty(), hello["name"].orEmpty(), host)
                if (hello["ok"] != "1") {
                    throw if (hello["error"] == "locked") {
                        LosslessCastException(LosslessCastException.Reason.Locked)
                    } else {
                        LosslessCastCodeException(device.id)
                    }
                }
                if ((hello["version"]?.toIntOrNull() ?: 1) < MIN_VERSION) {
                    throw LosslessCastException(LosslessCastException.Reason.Outdated)
                }
                return device to Link(socket, input, hello.getValue("session"))
            } catch (e: Exception) {
                runCatching { socket.close() }
                throw when (e) {
                    is LosslessCastCodeException, is LosslessCastException -> e
                    else -> LosslessCastException(LosslessCastException.Reason.Unreachable)
                }
            }
        }

        /** Asks the local network which TVs have the receiver open. Blocks for [timeoutMs]. */
        fun discover(broadcast: List<InetAddress>, timeoutMs: Long = 1_800L): List<LosslessCastDevice> {
            val found = LinkedHashMap<String, LosslessCastDevice>()
            val question = "LOSSLESS-CASTER?".toByteArray()
            DatagramSocket().use { socket ->
                socket.broadcast = true
                socket.soTimeout = 300
                val end = System.nanoTime() + timeoutMs * 1_000_000
                var nextAsk = 0L
                while (System.nanoTime() < end) {
                    if (System.nanoTime() >= nextAsk) {
                        nextAsk = System.nanoTime() + 600_000_000L
                        broadcast.forEach {
                            runCatching { socket.send(DatagramPacket(question, question.size, it, DISCOVERY_PORT)) }
                        }
                    }
                    val packet = DatagramPacket(ByteArray(2_048), 2_048)
                    try {
                        socket.receive(packet)
                    } catch (_: SocketTimeoutException) {
                        continue
                    }
                    val reply = runCatching {
                        LosslessCastWire.decode(String(packet.data, 0, packet.length).trim())
                    }.getOrNull() ?: continue
                    val id = reply["id"]
                    if (reply["app"] == "lossless-caster" && !id.isNullOrEmpty()) {
                        found[id] = LosslessCastDevice(id, reply["name"].orEmpty(), packet.address.hostAddress.orEmpty())
                    }
                }
            }
            return found.values.toList()
        }

        private fun Map<String, String>.toStatus() = LosslessCastStatus(
            key = this["key"].orEmpty(),
            state = this["state"].orEmpty(),
            error = this["error"].orEmpty(),
            positionMs = this["pos"]?.toLongOrNull() ?: 0L,
            durationMs = this["dur"]?.toLongOrNull() ?: 0L,
            bufferedMs = this["buffered"]?.toLongOrNull() ?: 0L,
            volume = this["volume"]?.toFloatOrNull() ?: 1f,
        )
    }
}
