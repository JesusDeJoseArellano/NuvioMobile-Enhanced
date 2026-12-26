package com.nuvio.app.features.player.losslesscast

import java.io.ByteArrayInputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class LosslessCastClientTest {

    /** A minimal TV: checks the code, reports a status, and asks for one local file. */
    private class FakeTv(private val version: Int = 3) : AutoCloseable {
        private val server = openServer()
        private val sockets = CopyOnWriteArrayList<Socket>()
        val received = StringBuilder()
        val fetched = CountDownLatch(1)
        var body = ByteArray(0)

        init {
            thread(isDaemon = true) {
                while (!server.isClosed) {
                    val socket = runCatching { server.accept() }.getOrNull() ?: break
                    sockets += socket
                    thread(isDaemon = true) { runCatching { handle(socket) } }
                }
            }
        }

        private fun handle(socket: Socket) {
            val input = socket.getInputStream()
            val hello = LosslessCastWire.readLine(input)
            if (hello["type"] == "pipe") {
                if (fetched.count == 0L) return
                socket.getOutputStream().write(LosslessCastWire.encode("key" to "/file.mkv", "pos" to 3))
                val reply = LosslessCastWire.readLine(input)
                val left = reply.getValue("size").toInt() - 3
                body = ByteArray(left) { input.read().toByte() }
                fetched.countDown()
                socket.close()
                return
            }
            if (hello["code"] != "123456") {
                socket.getOutputStream().write(LosslessCastWire.encode("ok" to 0, "error" to "code", "id" to "tv"))
                socket.close()
                return
            }
            socket.getOutputStream().write(
                LosslessCastWire.encode("ok" to 1, "session" to "s", "id" to "tv", "name" to "Salon é&=", "version" to version),
            )
            socket.getOutputStream().write(LosslessCastWire.encode("event" to "caps", "pcm" to 2, "formats" to ""))
            socket.getOutputStream().write(
                LosslessCastWire.encode("key" to "/k", "state" to "playing", "error" to "", "pos" to 1500, "volume" to 0.5),
            )
            while (true) received.append(LosslessCastWire.readLine(input)["cmd"]).append(' ')
        }

        override fun close() {
            server.close()
            sockets.forEach { runCatching { it.close() } }
        }

        /** The port is fixed, so give the previous test a moment to let go of it. */
        private fun openServer(): ServerSocket {
            repeat(50) {
                val socket = ServerSocket().apply { reuseAddress = true }
                if (runCatching { socket.bind(InetSocketAddress(LosslessCastClient.PORT)) }.isSuccess) return socket
                socket.close()
                Thread.sleep(100)
            }
            error("Port ${LosslessCastClient.PORT} is busy")
        }
    }

    @Test
    fun messagesSurviveSpecialCharacters() {
        val headers = LosslessCastWire.text(listOf("Referer" to "https://a.b/?x=1&y=2", "User-Agent" to "Ä (é)\n"))
        val decoded = LosslessCastWire.readLine(
            ByteArrayInputStream(LosslessCastWire.encode("headers" to headers, "title" to "50% & más")),
        )
        assertEquals("50% & más", decoded["title"])
        assertEquals("https://a.b/?x=1&y=2", LosslessCastWire.decode(decoded.getValue("headers"))["Referer"])
        assertEquals("Ä (é)\n", LosslessCastWire.decode(decoded.getValue("headers"))["User-Agent"])
    }

    @Test
    fun wrongCodeNamesTheTv() {
        FakeTv().use {
            val problem = assertFailsWith<LosslessCastCodeException> {
                LosslessCastClient.connect("127.0.0.1", "000000") { _, _ -> null }
            }
            assertEquals("tv", problem.deviceId)
        }
    }

    @Test
    fun olderReceiverIsRefused() {
        FakeTv(version = 2).use {
            val problem = assertFailsWith<LosslessCastException> {
                LosslessCastClient.connect("127.0.0.1", "123456") { _, _ -> null }
            }
            assertEquals(LosslessCastException.Reason.Outdated, problem.reason)
        }
    }

    @Test
    fun servesLocalFilesAndReportsStatus() {
        val file = ByteArray(200_000) { (it * 7).toByte() }
        FakeTv().use { tv ->
            val client = LosslessCastClient.connect("127.0.0.1", "123456") { key, position ->
                if (key != "/file.mkv") return@connect null
                val from = position.toInt()
                LosslessCastContent(file.size.toLong(), ByteArrayInputStream(file, from, file.size - from))
            }
            try {
                assertEquals("Salon é&=", client.device.name)
                assertTrue(tv.fetched.await(5, TimeUnit.SECONDS))
                assertContentEquals(file.copyOfRange(3, file.size), tv.body)
                assertEquals("playing", client.status.state)
                assertEquals(1500L, client.status.positionMs)
                assertTrue(client.send("cmd" to "pause"))
            } finally {
                client.close()
            }
        }
    }
}
