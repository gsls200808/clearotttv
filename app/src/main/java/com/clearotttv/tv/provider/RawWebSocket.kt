package com.clearotttv.tv.provider

import java.io.BufferedInputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import javax.net.ssl.SSLSocket

/**
 * 极简 WebSocket 客户端（TLS），仅实现 ady 保活所需能力，兼容 lite 版最低 API。
 */
class RawWebSocket(
    private val host: String,
    private val port: Int,
    private val path: String,
    private val subprotocol: String?,
    private val onOpen: (RawWebSocket) -> Unit,
    private val onBinary: (RawWebSocket, ByteArray) -> Unit,
    private val onText: (RawWebSocket, String) -> Unit,
    private val onClose: (RawWebSocket) -> Unit,
    private val extraHeaders: Map<String, String> = emptyMap(),
) {
    @Volatile
    private var socket: SSLSocket? = null
    @Volatile
    private var output: OutputStream? = null
    @Volatile
    private var closed = false
    private val writeLock = Any()
    private val random = SecureRandom()

    fun connect() {
        val plain = Socket()
        val s: SSLSocket
        try {
            plain.connect(InetSocketAddress(host, port), 10000)
            plain.soTimeout = 10000
            // 带 host 的分层 createSocket 会写入 SNI；复用 HttpUtil 的 TLS 1.2+ 工厂
            s = HttpUtil.factoryFor(host).createSocket(plain, host, port, true) as SSLSocket
            val strong = s.supportedProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }
            if (strong.isNotEmpty()) s.enabledProtocols = strong.toTypedArray()
            s.startHandshake()
            s.soTimeout = 0
            socket = s
        } catch (e: Exception) {
            try { plain.close() } catch (ignore: Exception) {}
            throw e
        }
        val out = s.outputStream
        output = out
        val key = HttpUtil.b64Encode(ByteArray(16).also { random.nextBytes(it) })
        val sb = StringBuilder()
        sb.append("GET $path HTTP/1.1\r\n")
        sb.append("Host: $host")
        if (port != 443 && port != 80) sb.append(":$port")
        sb.append("\r\n")
        sb.append("Upgrade: websocket\r\n")
        sb.append("Connection: Upgrade\r\n")
        sb.append("Sec-WebSocket-Key: $key\r\n")
        sb.append("Sec-WebSocket-Version: 13\r\n")
        if (!subprotocol.isNullOrEmpty()) {
            sb.append("Sec-WebSocket-Protocol: $subprotocol\r\n")
        }
        for ((k, v) in extraHeaders) {
            sb.append("$k: $v\r\n")
        }
        sb.append("\r\n")
        synchronized(writeLock) {
            out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
            out.flush()
        }
        val input = BufferedInputStream(s.inputStream)
        val header = readHeaders(input)
        if (!header.contains(" 101 ")) {
            throw RuntimeException("websocket handshake failed")
        }
        if (closed) {
            closeQuietly()
            return
        }
        onOpen(this)
        readLoop(input)
    }

    private fun readHeaders(input: BufferedInputStream): String {
        val buf = StringBuilder()
        var last4 = 0
        while (true) {
            val b = input.read()
            if (b < 0) break
            buf.append(b.toChar())
            last4 = ((last4 shl 8) or b) and 0xFFFFFFFF.toInt()
            if (last4 == 0x0D0A0D0A) break
            if (buf.length > 16384) break
        }
        return buf.toString()
    }

    private fun readExact(input: BufferedInputStream, len: Int): ByteArray {
        val out = ByteArray(len)
        var off = 0
        while (off < len) {
            val n = input.read(out, off, len - off)
            if (n < 0) throw RuntimeException("eof")
            off += n
        }
        return out
    }

    private fun readLoop(input: BufferedInputStream) {
        try {
            while (!closed) {
                val b0 = input.read()
                if (b0 < 0) break
                val b1 = input.read()
                if (b1 < 0) break
                val opcode = b0 and 0x0F
                val masked = (b1 and 0x80) != 0
                var len = (b1 and 0x7F).toLong()
                if (len == 126L) {
                    val ext = readExact(input, 2)
                    len = (((ext[0].toInt() and 0xFF) shl 8) or (ext[1].toInt() and 0xFF)).toLong()
                } else if (len == 127L) {
                    val ext = readExact(input, 8)
                    var v = 0L
                    for (i in 0 until 8) v = (v shl 8) or (ext[i].toLong() and 0xFF)
                    len = v
                }
                if (len < 0 || len > 8 * 1024 * 1024) throw RuntimeException("frame too large")
                val mask = if (masked) readExact(input, 4) else null
                val payload = readExact(input, len.toInt())
                if (mask != null) {
                    for (i in payload.indices) {
                        payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
                    }
                }
                when (opcode) {
                    0x1 -> onText(this, String(payload, Charsets.UTF_8))
                    0x2 -> onBinary(this, payload)
                    0x8 -> {
                        sendFrame(0x8, ByteArray(0))
                        break
                    }
                    0x9 -> sendFrame(0xA, payload)
                    else -> {
                        // 忽略 ping/pong/continuation
                    }
                }
            }
        } catch (e: Exception) {
            // 连接关闭或读取失败
        } finally {
            closeQuietly()
            onClose(this)
        }
    }

    fun isOpen(): Boolean = !closed && socket != null

    fun sendText(text: String) {
        sendFrame(0x1, text.toByteArray(Charsets.UTF_8))
    }

    fun sendBinary(data: ByteArray) {
        sendFrame(0x2, data)
    }

    private fun sendFrame(opcode: Int, payload: ByteArray) {
        if (closed) return
        val out = output ?: return
        try {
            val b0 = 0x80 or (opcode and 0x0F)
            val header = ArrayList<Byte>(14)
            header.add(b0.toByte())
            val len = payload.size
            if (len < 126) {
                header.add((0x80 or len).toByte())
            } else if (len < 65536) {
                header.add((0x80 or 126).toByte())
                header.add((len shr 8).toByte())
                header.add((len and 0xFF).toByte())
            } else {
                header.add((0x80 or 127).toByte())
                for (i in 7 downTo 0) {
                    header.add(((len.toLong() shr (8 * i)) and 0xFF).toByte())
                }
            }
            val mask = ByteArray(4).also { random.nextBytes(it) }
            header.addAll(mask.toList())
            val masked = ByteArray(len)
            for (i in 0 until len) {
                masked[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
            }
            synchronized(writeLock) {
                out.write(header.toByteArray())
                out.write(masked)
                out.flush()
            }
        } catch (e: Exception) {
            closeQuietly()
        }
    }

    fun close() {
        try {
            sendFrame(0x8, ByteArray(0))
        } catch (e: Exception) {
            // ignore
        }
        closeQuietly()
    }

    private fun closeQuietly() {
        closed = true
        try {
            socket?.close()
        } catch (e: Exception) {
            // ignore
        }
        socket = null
    }
}
