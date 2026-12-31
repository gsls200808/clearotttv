package com.clearotttv.tv.provider

import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * 当虹（Arcvideo）PES 载荷解密，对应 NestJS src/guangxi/arcvideo-decrypt.ts。
 * 密钥为 MD5("01234568" + customId)，分块数为 (customId + contentId 字符码之和 % 32, 最小 4)。
 * 未加密或无法识别的分片原样返回。
 */
internal object ArcvideoDecrypt {
    private const val TS_PACKET_SIZE = 188
    private const val KEY_SALT = "01234568"

    private class PesMeta(
        val encrypted: Boolean,
        val algorithm: Int,
        val headerLength: Int,
    )

    private class PesPiece(val offset: Int, val length: Int)

    private class PesState(
        val headerOffset: Int,
        val pieces: ArrayList<PesPiece> = ArrayList(),
        var remaining: Int = Int.MAX_VALUE,
    )

    private fun b(ts: ByteArray, index: Int): Int = ts[index].toInt() and 0xff

    private fun parsePesMeta(ts: ByteArray, start: Int): PesMeta? {
        if (start + 9 > ts.length ||
            b(ts, start) != 0 || b(ts, start + 1) != 0 ||
            b(ts, start + 2) != 1 || b(ts, start + 3) < 0xbc
        ) return null
        val flags = b(ts, start + 7)
        val headerLength = b(ts, start + 8) + 9
        if (start + headerLength > ts.length) return null
        val marker = flags ushr 6
        val e = when {
            marker == 2 -> 5
            marker == 3 -> 10
            flags and 32 != 0 -> 6
            flags and 16 != 0 -> 3
            flags and 8 != 0 -> 1
            flags and 4 != 0 -> 1
            flags and 2 != 0 -> 2
            else -> 0
        }
        val algOffset = start + 19 + e
        if (algOffset >= ts.length) return null
        val algByte = b(ts, algOffset)
        return PesMeta(
            encrypted = flags and 1 != 0 && algByte and 0xc0 != 0,
            algorithm = algByte and 0x3f,
            headerLength = headerLength,
        )
    }

    private fun decryptV2(payload: ByteArray, key: ByteArray, blocks: Int): ByteArray {
        val out = payload.copyOf()
        val blockSize = out.size / blocks
        if (blockSize < 2) return out
        val start = blockSize / 2
        val len = ((out.size - start - 1) / 16) * 16
        if (len > 0) {
            val cipher = Cipher.getInstance("AES/ECB/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"))
            val plain = cipher.doFinal(out, start, len)
            plain.copyInto(out, start)
        }
        val lastStart = (blocks - 1) * blockSize
        val last = out.copyOfRange(lastStart, blocks * blockSize)
        System.arraycopy(out, blockSize, out, 2 * blockSize, lastStart - blockSize)
        last.copyInto(out, blockSize)
        return out
    }

    fun decryptArcvideoTs(ts: ByteArray, customId: String, contentId: String): ByteArray {
        if (customId.isEmpty() || contentId.isEmpty() || ts.size < TS_PACKET_SIZE) return ts
        var sum = 0
        for (ch in customId + contentId) sum += ch.code
        val blocks = maxOf(sum % 32, 4)
        val key = MessageDigest.getInstance("MD5")
            .digest((KEY_SALT + customId).toByteArray(Charsets.UTF_8))
        val result = ts.copyOf()
        val states = HashMap<Int, PesState?>()

        fun finish(state: PesState?) {
            if (state == null || state.pieces.isEmpty()) return
            val meta = parsePesMeta(ts, state.headerOffset) ?: return
            if (!meta.encrypted || meta.algorithm != 2) return
            val payload = ByteArray(state.pieces.sumOf { it.length })
            var pos = 0
            for (piece in state.pieces) {
                System.arraycopy(ts, piece.offset, payload, pos, piece.length)
                pos += piece.length
            }
            if (payload.size < blocks * 2) return
            val plain = decryptV2(payload, key, blocks)
            pos = 0
            for (piece in state.pieces) {
                plain.copyInto(result, piece.offset, pos, pos + piece.length)
                pos += piece.length
            }
        }

        val packetCount = ts.size / TS_PACKET_SIZE
        for (n in 0 until packetCount) {
            val packet = n * TS_PACKET_SIZE
            if (b(ts, packet) != 0x47) continue
            val pid = ((b(ts, packet + 1) and 0x1f) shl 8) or b(ts, packet + 2)
            val pusi = (b(ts, packet + 1) shr 6) and 1
            val afc = (b(ts, packet + 3) shr 4) and 3
            var pos = packet + 4
            if (afc and 2 != 0) pos += 1 + b(ts, pos)
            if (afc and 1 == 0) continue
            val end = packet + TS_PACKET_SIZE
            if (pusi != 0) {
                finish(states[pid])
                val meta = parsePesMeta(ts, pos)
                if (meta == null) {
                    states[pid] = null
                    continue
                }
                val pesLength = (b(ts, pos + 4) shl 8) or b(ts, pos + 5)
                val remaining = if (pesLength != 0) pesLength - 3 - b(ts, pos + 8) else Int.MAX_VALUE
                states[pid] = PesState(pos, remaining = remaining)
                pos += meta.headerLength
            }
            val state = states[pid] ?: continue
            if (pos >= end) continue
            val length = minOf(end - pos, state.remaining)
            if (length <= 0) continue
            state.pieces.add(PesPiece(pos, length))
            if (state.remaining != Int.MAX_VALUE) state.remaining -= length
        }
        for (state in states.values) finish(state)
        return result
    }
}
