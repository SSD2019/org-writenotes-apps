package com.orgwritenotes

import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/** What [FakeEmacs] does with a request. */
sealed interface Reply {
    data class Result(val json: JSONObject) : Reply

    data class Error(val code: Int, val message: String) : Reply

    /** Drops the connection without answering. */
    object Close : Reply

    /** Never answers, like an Emacs that is busy. */
    object Silence : Reply

    /** Sends a WebSocket close frame but leaves the TCP connection open. */
    object CloseFrame : Reply
}

/** A minimal WebSocket JSON-RPC server; [reply] gets the method, its params and the connection number. */
class FakeEmacs(
    /** The first this many connections are accepted but get no WebSocket handshake. */
    private val stalledConnections: Int = 0,
    private val reply: (String, JSONObject, Int) -> Reply
) : AutoCloseable {
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    val port: Int get() = server.localPort

    @Volatile var connections = 0
        private set
    val requests = CopyOnWriteArrayList<Pair<String, JSONObject>>()

    init {
        thread(isDaemon = true) {
            while (true) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                val number = ++connections
                thread(isDaemon = true) { socket.use { runCatching { serve(it, number) } } }
            }
        }
    }

    fun paramsOf(method: String): List<JSONObject> = requests.filter { it.first == method }.map { it.second }

    override fun close() = server.close()

    private fun serve(socket: Socket, connection: Int) {
        val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
        val output = socket.getOutputStream()
        if (connection <= stalledConnections) {
            while (input.read() >= 0) Unit
            return
        }
        handshake(input, output)
        while (true) {
            val text = readTextFrame(input) ?: continue
            val request = JSONObject(text)
            val method = request.getString("method")
            val params = request.getJSONObject("params")
            requests.add(method to params)
            val response = JSONObject().put("jsonrpc", "2.0").put("id", request.getInt("id"))
            when (val r = reply(method, params, connection)) {
                is Reply.Result -> response.put("result", r.json)
                is Reply.Error -> response.put("error", JSONObject().put("code", r.code).put("message", r.message))
                Reply.Close -> return
                Reply.Silence -> continue
                Reply.CloseFrame -> {
                    output.write(byteArrayOf(0x88.toByte(), 2, 3, 0xE8.toByte()))
                    output.flush()
                    continue
                }
            }
            writeTextFrame(output, response.toString())
        }
    }

    private fun handshake(input: DataInputStream, output: OutputStream) {
        val header = StringBuilder()
        while (!header.endsWith("\r\n\r\n")) header.append(input.readUnsignedByte().toChar())
        val key = header.lines().first { it.startsWith("Sec-WebSocket-Key:", ignoreCase = true) }.substringAfter(":").trim()
        val digest = MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray())
        val accept = Base64.getEncoder().encodeToString(digest)
        val response = "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
            "Sec-WebSocket-Accept: $accept\r\n\r\n"
        output.write(response.toByteArray())
        output.flush()
    }

    /** Returns null for control frames. */
    private fun readTextFrame(input: DataInputStream): String? {
        val opcode = input.readUnsignedByte() and 15
        val length = when (val short = input.readUnsignedByte() and 127) {
            126 -> input.readUnsignedShort()
            127 -> input.readLong().toInt()
            else -> short
        }
        val mask = ByteArray(4).also { input.readFully(it) }
        val payload = ByteArray(length).also { input.readFully(it) }
        for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
        return if (opcode == 1) String(payload) else null
    }

    private fun writeTextFrame(output: OutputStream, text: String) {
        val payload = text.toByteArray()
        val frame = ByteArrayOutputStream()
        frame.write(0x81)
        if (payload.size < 126) {
            frame.write(payload.size)
        } else {
            frame.write(126)
            frame.write(payload.size shr 8)
            frame.write(payload.size and 255)
        }
        frame.write(payload)
        output.write(frame.toByteArray())
        output.flush()
    }
}
