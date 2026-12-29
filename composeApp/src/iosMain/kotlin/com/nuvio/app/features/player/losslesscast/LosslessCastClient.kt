package com.nuvio.app.features.player.losslesscast

import kotlin.concurrent.Volatile
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore

/**
 * Talks to the Lossless Caster app on a TV. This file only knows the protocol; sockets come from
 * [LosslessCastSocketFactory].
 *
 * Every connection is opened from this device: one carries commands and status as lines of
 * URL-encoded pairs, and a few spare ones wait at the TV so that it can ask for local files.
 */
internal data class LosslessCastDevice(val id: String, val name: String, val host: String)

internal class LosslessCastIoException(message: String) : Exception(message)

internal class LosslessCastCodeException(val deviceId: String) : Exception("Pairing code needed")

internal class LosslessCastException(val reason: Reason) : Exception(reason.name) {
    enum class Reason { Unreachable, Locked, Outdated, Busy }
}

/** A blocking socket, used by one reader and one writer. */
internal interface LosslessCastSocket {
    /** Bytes read, 0 when nothing arrived for about a second, -1 when the other side closed. */
    fun read(buffer: ByteArray): Int
    fun write(bytes: ByteArray, count: Int = bytes.size)
    fun finishWriting()

    /** Makes a blocked read or write return. Safe to call from anywhere before [close]. */
    fun interrupt()
    fun close()
}

internal fun interface LosslessCastSocketFactory {
    fun open(host: String, port: Int): LosslessCastSocket
}

/** Where a local file comes from. [size] is its full size, whatever the position was. */
internal interface LosslessCastContent {
    val size: Long
    fun read(buffer: ByteArray): Int
    fun close()
}

internal data class LosslessCastStatus(
    val key: String = "",
    val state: String = "",
    val error: String = "",
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val bufferedMs: Long = 0L,
    val volume: Float = 1f,
    /** The last video that played to its end. */
    val finished: String = "",
)

internal data class LosslessCastTrack(
    val isSelected: Boolean,
    val language: String,
    val label: String,
    val isForced: Boolean,
    val format: String,
    val channels: Int,
)

/** What the video named [key] has to choose from, in the order in which the TV counts. */
internal data class LosslessCastTracks(
    val key: String,
    val audio: List<LosslessCastTrack>,
    val text: List<LosslessCastTrack>,
)

/** A line of the TV's watch log. */
internal data class LosslessCastWatched(
    val track: String,
    val positionMs: Long,
    val durationMs: Long,
    val ended: Boolean,
    val ageMs: Long,
)

internal object LosslessCastWire {
    private const val HEX = "0123456789ABCDEF"

    fun encode(vararg pairs: Pair<String, Any>): ByteArray = (text(pairs.toList()) + "\n").encodeToByteArray()

    fun text(pairs: List<Pair<String, Any>>): String =
        pairs.joinToString("&") { (key, value) -> escape(key) + "=" + escape(value.toString()) }

    fun decode(line: String): Map<String, String> = line.split('&').filter { '=' in it }.associate {
        unescape(it.substringBefore('=')) to unescape(it.substringAfter('='))
    }

    private fun escape(text: String): String = buildString {
        for (byte in text.encodeToByteArray()) {
            val c = byte.toInt() and 0xFF
            val char = c.toChar()
            if (c < 0x80 && (char.isLetterOrDigit() || char in "-_.*")) {
                append(char)
            } else {
                append('%').append(HEX[c shr 4]).append(HEX[c and 15])
            }
        }
    }

    private fun unescape(text: String): String {
        val out = ByteArray(text.length)
        var size = 0
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '%' && i + 2 < text.length) {
                val value = text.substring(i + 1, i + 3).toIntOrNull(16)
                if (value != null) {
                    out[size++] = value.toByte()
                    i += 3
                    continue
                }
            }
            out[size++] = (if (c == '+') ' ' else c).code.toByte()
            i++
        }
        return out.decodeToString(0, size)
    }
}

/** Splits a socket's bytes into lines without losing anything that follows them. */
private class LineReader(private val socket: LosslessCastSocket) {
    private val buffer = ByteArray(8_192)
    private var start = 0
    private var end = 0
    private var line = ByteArray(0)

    /** The next message, or null when the TV stayed silent for [silence] seconds or closed. */
    suspend fun next(silence: Int): Map<String, String>? {
        var quiet = 0
        while (true) {
            for (i in start until end) {
                if (buffer[i] == '\n'.code.toByte()) {
                    val text = (line + buffer.copyOfRange(start, i)).decodeToString()
                    line = ByteArray(0)
                    start = i + 1
                    return LosslessCastWire.decode(text)
                }
            }
            if (end > start) line += buffer.copyOfRange(start, end)
            if (line.size > MAX_LINE) return null
            start = 0
            end = 0
            currentCoroutineContext().ensureActive()
            val count = socket.read(buffer)
            if (count < 0) return null
            if (count == 0 && ++quiet >= silence) return null
            if (count > 0) quiet = 0
            end = count
        }
    }

    private companion object {
        const val MAX_LINE = 1 shl 20 // a watch log can be long
    }
}

internal class LosslessCastClient(
    private val sockets: LosslessCastSocketFactory,
    context: CoroutineContext,
    private val content: (key: String, position: Long) -> LosslessCastContent?,
    private val onStatus: (LosslessCastStatus) -> Unit,
    private val onReconnected: (LosslessCastStatus?) -> Unit,
    private val onClosed: () -> Unit,
    private val onTracks: (LosslessCastTracks) -> Unit = {},
    private val onReport: (String) -> Unit = {},
    /** True while someone looks at this app. Otherwise a lost TV is given more time. */
    private val isWatched: () -> Boolean = { true },
) {
    private class Link(val socket: LosslessCastSocket, val reader: LineReader, val session: String) {
        val outgoing = Channel<ByteArray>(Channel.UNLIMITED)
    }

    private val scope = CoroutineScope(context + SupervisorJob())

    @Volatile private var link: Link? = null
    @Volatile private var closed = false
    private var code = ""
    lateinit var device: LosslessCastDevice
        private set

    /** The version of the TV app, which decides what it understands. */
    @Volatile var version = 0
        private set

    /** Blocks its thread for a while. Throws [LosslessCastCodeException] when a code is needed. */
    suspend fun connect(host: String, code: String, auto: Boolean = false) {
        val (found, first) = open(host, code, auto)
        this.code = code
        device = found
        link = first
        scope.launch { stay(first) }
    }

    fun send(vararg pairs: Pair<String, Any>) {
        link?.outgoing?.trySend(LosslessCastWire.encode(*pairs))
    }

    /** Lets commands that were just sent go out before the connection ends. */
    fun close() {
        if (closed) return
        closed = true
        val last = link
        last?.outgoing?.close()
        scope.launch {
            delay(1.seconds)
            last?.socket?.interrupt()
            delay(3.seconds)
            scope.cancel()
        }
    }

    private suspend fun stay(first: Link) {
        var current = first
        while (true) {
            val saidBye = use(current)
            link = null
            if (closed) return
            if (saidBye) break
            current = reconnect() ?: break
            if (closed) {
                current.socket.close()
                return
            }
            val status = nextStatus(current)
            link = current
            onReconnected(status)
        }
        closed = true
        onClosed()
        scope.cancel()
    }

    /** Runs one connection until it ends. True when the TV said goodbye by itself. */
    private suspend fun use(current: Link): Boolean {
        var saidBye = false
        try {
            coroutineScope {
                val writer = launch {
                    try {
                        for (bytes in current.outgoing) current.socket.write(bytes)
                    } catch (_: LosslessCastIoException) {
                        current.socket.interrupt()
                    }
                }
                val helpers = launch {
                    launch {
                        while (isActive) {
                            delay(4.seconds)
                            current.outgoing.trySend(LosslessCastWire.encode("cmd" to "ping"))
                        }
                    }
                    val spare = Semaphore(SPARE_CONNECTIONS)
                    while (isActive) {
                        spare.acquire()
                        launch { waitForRequest(current, spare) }
                    }
                }
                try {
                    while (true) {
                        val message = current.reader.next(SILENCE_SECONDS) ?: break
                        if (message["event"] == "bye") {
                            saidBye = true
                            break
                        }
                        if (message["event"] == "tracks" && !closed) onTracks(message.toTracks())
                        if (message["event"] == "report" && !closed) onReport(message["text"].orEmpty())
                        if ("event" !in message && !closed) onStatus(message.toStatus())
                    }
                } finally {
                    helpers.cancel()
                    current.outgoing.close()
                    if (!closed) current.socket.interrupt()
                    writer.join()
                }
            }
        } finally {
            current.socket.close()
        }
        return saidBye
    }

    private suspend fun nextStatus(current: Link): LosslessCastStatus? {
        repeat(10) {
            val message = current.reader.next(4) ?: return null
            if ("event" !in message) return message.toStatus()
        }
        return null
    }

    private suspend fun reconnect(): Link? {
        // iOS stops this app now and then while the phone is locked, so the clock says little here.
        // Only tries count, and hardly those that nobody waits for.
        var left = 40f
        while (!closed && left > 0f) {
            try {
                return open(device.host, code).second
            } catch (_: LosslessCastException) {
                val watched = isWatched()
                left -= if (watched) 1f else 0.2f
                delay(if (watched) 1.5.seconds else 8.seconds)
            } catch (_: LosslessCastCodeException) {
                return null
            }
        }
        return null
    }

    private suspend fun waitForRequest(current: Link, spare: Semaphore) {
        var waiting = true
        try {
            val socket = sockets.open(device.host, PORT)
            try {
                socket.write(LosslessCastWire.encode("type" to "pipe", "session" to current.session))
                val request = LineReader(socket).next(silence = Int.MAX_VALUE)
                if (request == null) {
                    delay(0.5.seconds)
                } else {
                    waiting = false
                    spare.release()
                    serve(socket, request)
                }
            } finally {
                socket.close()
            }
        } catch (_: LosslessCastIoException) {
            if (waiting) delay(1.seconds)
        } finally {
            if (waiting) spare.release()
        }
    }

    private suspend fun serve(socket: LosslessCastSocket, request: Map<String, String>) {
        val position = request["pos"]?.toLongOrNull() ?: 0L
        val item = try {
            content(request["key"].orEmpty(), position)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (item == null) {
            socket.write(LosslessCastWire.encode("ok" to 0))
            return
        }
        val buffer = ByteArray(128 * 1024)
        try {
            socket.write(LosslessCastWire.encode("ok" to 1, "size" to item.size))
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = item.read(buffer)
                if (count < 0) break
                if (count > 0) socket.write(buffer, count)
            }
        } finally {
            item.close()
        }
        // Let the TV read what is still on its way before the connection closes.
        socket.finishWriting()
        var quiet = 0
        while (quiet < 120) {
            currentCoroutineContext().ensureActive()
            if (socket.read(buffer) < 0) return
            quiet++
        }
    }

    private suspend fun open(host: String, code: String, auto: Boolean = false): Pair<LosslessCastDevice, Link> {
        val socket = try {
            sockets.open(host, PORT)
        } catch (_: LosslessCastIoException) {
            throw LosslessCastException(LosslessCastException.Reason.Unreachable)
        }
        var keep = false
        try {
            socket.write(LosslessCastWire.encode("type" to "control", "code" to code, "app" to "phone", "auto" to if (auto) 1 else 0))
            val reader = LineReader(socket)
            val hello = reader.next(SILENCE_SECONDS)
                ?: throw LosslessCastException(LosslessCastException.Reason.Unreachable)
            val found = LosslessCastDevice(hello["id"].orEmpty(), hello["name"].orEmpty(), host)
            if (hello["ok"] != "1") {
                if (hello["error"] == "locked") throw LosslessCastException(LosslessCastException.Reason.Locked)
                if (hello["error"] == "busy") throw LosslessCastException(LosslessCastException.Reason.Busy)
                throw LosslessCastCodeException(found.id)
            }
            version = hello["version"]?.toIntOrNull() ?: 1
            if (version < MIN_VERSION) {
                throw LosslessCastException(LosslessCastException.Reason.Outdated)
            }
            keep = true
            return found to Link(socket, reader, hello["session"].orEmpty())
        } catch (_: LosslessCastIoException) {
            throw LosslessCastException(LosslessCastException.Reason.Unreachable)
        } finally {
            if (!keep) socket.close()
        }
    }

    companion object {
        const val PORT = 8766

        /** Since this version the TV can go on to queued videos by itself. */
        const val QUEUE_VERSION = 5

        /** Since this version the TV turns away an automatic connection while another device has it. */
        const val AUTO_VERSION = 6
        /** Since this version the TV has a watch log, a Skip button and problem reports. */
        const val JOURNAL_VERSION = 8

        /** Since this version the TV skips parts and moves subtitles by itself. */
        const val SKIPS_VERSION = 7
        private const val MIN_VERSION = 3
        private const val SPARE_CONNECTIONS = 3
        private const val SILENCE_SECONDS = 10

        /** Asks a TV what was watched there, without taking it over. Null when it can't tell. */
        suspend fun readJournal(sockets: LosslessCastSocketFactory, host: String, code: String): List<LosslessCastWatched>? {
            val socket = try {
                sockets.open(host, PORT)
            } catch (_: LosslessCastIoException) {
                return null
            }
            try {
                socket.write(LosslessCastWire.encode("type" to "journal", "code" to code))
                val answer = LineReader(socket).next(SILENCE_SECONDS) ?: return null
                if (answer["ok"] != "1") return null
                return (0 until (answer["rows"]?.toIntOrNull() ?: 0)).mapNotNull { i ->
                    LosslessCastWatched(
                        track = answer["track$i"].orEmpty().ifEmpty { return@mapNotNull null },
                        positionMs = answer["at$i"]?.toLongOrNull() ?: 0L,
                        durationMs = answer["of$i"]?.toLongOrNull() ?: 0L,
                        ended = answer["end$i"] == "1",
                        ageMs = answer["age$i"]?.toLongOrNull() ?: 0L,
                    )
                }
            } catch (_: LosslessCastIoException) {
                return null
            } finally {
                socket.close()
            }
        }

        private fun Map<String, String>.toTracks() = LosslessCastTracks(
            key = this["key"].orEmpty(),
            audio = this["audio"].toTrackList(),
            text = this["text"].toTrackList(),
        )

        private fun String?.toTrackList(): List<LosslessCastTrack> =
            orEmpty().split('\n').filter { it.isNotEmpty() }.map { row ->
                val parts = row.split('\t')
                LosslessCastTrack(
                    isSelected = parts[0] == "1",
                    language = parts.getOrElse(1) { "" },
                    label = parts.getOrElse(2) { "" },
                    isForced = parts.getOrNull(3) == "1",
                    format = parts.getOrElse(4) { "" },
                    channels = parts.getOrNull(5)?.toIntOrNull() ?: 0,
                )
            }

        private fun Map<String, String>.toStatus() = LosslessCastStatus(
            key = this["key"].orEmpty(),
            state = this["state"].orEmpty(),
            error = this["error"].orEmpty(),
            positionMs = this["pos"]?.toLongOrNull() ?: 0L,
            durationMs = this["dur"]?.toLongOrNull() ?: 0L,
            bufferedMs = this["buffered"]?.toLongOrNull() ?: 0L,
            volume = this["volume"]?.toFloatOrNull() ?: 1f,
            finished = this["finished"].orEmpty(),
        )
    }
}
