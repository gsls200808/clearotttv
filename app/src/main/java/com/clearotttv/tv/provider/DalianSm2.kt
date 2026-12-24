package com.clearotttv.tv.provider

import java.math.BigInteger
import java.security.SecureRandom

/**
 * 大连云 H5 匿名媒体握手所需的 SM2 C1C2C3 / SM3 最小实现，对应 NestJS src/dalian/dalian-sm2.ts。
 * Android 4.3~5.x 的系统 JCA 不提供 SM3/SM2，故使用纯 Kotlin BigInteger 实现。
 */
internal object DalianSm2 {
    private val P = BigInteger("FFFFFFFEFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFF00000000FFFFFFFFFFFFFFFF", 16)
    private val A = BigInteger("FFFFFFFEFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFF00000000FFFFFFFFFFFFFFFC", 16)
    private val B = BigInteger("28E9FA9E9D9F5E344D5A9E4BCF6509A7F39789F515AB8F92DDBCBD414D940E93", 16)
    private val N = BigInteger("FFFFFFFEFFFFFFFFFFFFFFFFFFFFFFFF7203DF6B21C6052B53BBF40939D54123", 16)
    private val GX = BigInteger("32c4ae2c1f1981195f9904466a39c9948fe30bbff2660be1715a4589334c74c7", 16)
    private val GY = BigInteger("bc3736a2f4f6779c59bdcee36b692153d0a9877cc62a474002df32e52139f0a0", 16)
    private val G = Affine(GX, GY)

    private val RANDOM = SecureRandom()
    private val ZERO = BigInteger.ZERO
    private val TWO = BigInteger.valueOf(2)
    private val THREE = BigInteger.valueOf(3)
    private val FOUR = BigInteger.valueOf(4)
    private val EIGHT = BigInteger.valueOf(8)

    private data class Affine(val x: BigInteger, val y: BigInteger)
    private data class Jacobian(val x: BigInteger, val y: BigInteger, val z: BigInteger)

    // ---- SM3 (GM/T 0004-2012) ----
    private val SM3_IV = intArrayOf(
        0x7380166f.toInt(), 0x4914b2b9.toInt(), 0x172442d7.toInt(), 0xda8a0600.toInt(),
        0xa96f30bc.toInt(), 0x163138aa.toInt(), 0xe38dee4d.toInt(), 0xb0fb0e4e.toInt(),
    )

    private fun rotl(x: Int, n: Int): Int = Integer.rotateLeft(x, n)

    private fun sm3T(j: Int): Int = if (j <= 15) 0x79cc4519 else 0x7a879d8a

    private fun sm3FF(j: Int, x: Int, y: Int, z: Int): Int =
        if (j <= 15) x xor y xor z else (x and y) or (x and z) or (y and z)

    private fun sm3GG(j: Int, x: Int, y: Int, z: Int): Int =
        if (j <= 15) x xor y xor z else (x and y) or (x.inv() and z)

    private fun sm3P0(x: Int): Int = x xor rotl(x, 9) xor rotl(x, 17)
    private fun sm3P1(x: Int): Int = x xor rotl(x, 15) xor rotl(x, 23)

    fun sm3(input: ByteArray): ByteArray {
        val bitLen = input.size.toLong() * 8L
        val padZeros = (56 - (input.size + 1) % 64 + 64) % 64
        val total = input.size + 1 + padZeros + 8
        val msg = ByteArray(total)
        System.arraycopy(input, 0, msg, 0, input.size)
        msg[input.size] = 0x80.toByte()
        for (i in 0..7) {
            msg[total - 1 - i] = (bitLen ushr (8 * i)).toByte()
        }
        val v = SM3_IV.copyOf()
        val w = IntArray(68)
        val w1 = IntArray(64)
        var offset = 0
        while (offset < total) {
            for (i in 0..15) {
                val p = offset + i * 4
                w[i] = ((msg[p].toInt() and 0xFF) shl 24) or
                    ((msg[p + 1].toInt() and 0xFF) shl 16) or
                    ((msg[p + 2].toInt() and 0xFF) shl 8) or
                    (msg[p + 3].toInt() and 0xFF)
            }
            for (j in 16..67) {
                w[j] = sm3P1(w[j - 16] xor w[j - 9] xor rotl(w[j - 3], 15)) xor
                    rotl(w[j - 13], 7) xor w[j - 6]
            }
            for (j in 0..63) w1[j] = w[j] xor w[j + 4]

            var a = v[0]
            var b = v[1]
            var c = v[2]
            var d = v[3]
            var e = v[4]
            var f = v[5]
            var g = v[6]
            var h = v[7]
            for (j in 0..63) {
                val ss1 = rotl(rotl(a, 12) + e + rotl(sm3T(j), j), 7)
                val ss2 = ss1 xor rotl(a, 12)
                val tt1 = sm3FF(j, a, b, c) + d + ss2 + w1[j]
                val tt2 = sm3GG(j, e, f, g) + h + ss1 + w[j]
                d = c
                c = rotl(b, 9)
                b = a
                a = tt1
                h = g
                g = rotl(f, 19)
                f = e
                e = sm3P0(tt2)
            }
            v[0] = v[0] xor a
            v[1] = v[1] xor b
            v[2] = v[2] xor c
            v[3] = v[3] xor d
            v[4] = v[4] xor e
            v[5] = v[5] xor f
            v[6] = v[6] xor g
            v[7] = v[7] xor h
            offset += 64
        }
        val out = ByteArray(32)
        for (i in 0..7) {
            out[i * 4] = (v[i] ushr 24).toByte()
            out[i * 4 + 1] = (v[i] ushr 16).toByte()
            out[i * 4 + 2] = (v[i] ushr 8).toByte()
            out[i * 4 + 3] = v[i].toByte()
        }
        return out
    }

    // ---- SM2 curve arithmetic ----
    private fun mod(value: BigInteger): BigInteger = value.mod(P)

    private fun doubleJacobian(point: Jacobian?): Jacobian? {
        if (point == null || point.y == ZERO) return null
        val yy = mod(point.y * point.y)
        val yyyy = mod(yy * yy)
        val zz = mod(point.z * point.z)
        val s = mod(FOUR * point.x * yy)
        val m = mod(THREE * point.x * point.x + A * zz * zz)
        val x = mod(m * m - TWO * s)
        val y = mod(m * (s - x) - EIGHT * yyyy)
        val z = mod(TWO * point.y * point.z)
        return Jacobian(x, y, z)
    }

    private fun addMixed(point: Jacobian?, affine: Affine): Jacobian? {
        if (point == null) return Jacobian(affine.x, affine.y, BigInteger.ONE)
        val zz = mod(point.z * point.z)
        val u2 = mod(affine.x * zz)
        val s2 = mod(affine.y * point.z * zz)
        val h = mod(u2 - point.x)
        val deltaY = mod(s2 - point.y)
        if (h == ZERO) {
            return if (deltaY != ZERO) null else doubleJacobian(point)
        }
        val hh = mod(h * h)
        val i = mod(FOUR * hh)
        val j = mod(h * i)
        val r = mod(TWO * deltaY)
        val v = mod(point.x * i)
        val x = mod(r * r - j - TWO * v)
        val y = mod(r * (v - x) - TWO * point.y * j)
        val z = mod((point.z + h) * (point.z + h) - zz - hh)
        return Jacobian(x, y, z)
    }

    private fun scalarMultiply(scalar: BigInteger, point: Affine): Affine {
        if (scalar <= ZERO || scalar >= N) throw RuntimeException("SM2 标量超出范围")
        var result: Jacobian? = null
        for (bit in scalar.toString(2)) {
            if (result != null) result = doubleJacobian(result)
            val next = addMixed(result, point)
            result = if (bit == '1') next else result
        }
        val r = result ?: throw RuntimeException("SM2 无穷远点")
        val zInv = r.z.modInverse(P)
        val z2 = mod(zInv * zInv)
        return Affine(mod(r.x * z2), mod(r.y * z2 * zInv))
    }

    private fun hex64(value: BigInteger): String = value.toString(16).padStart(64, '0')

    private fun parsePoint(raw: String): Affine {
        val hex = raw.lowercase().removePrefix("04")
        if (!Regex("^[0-9a-f]{128}$").matches(hex)) throw RuntimeException("SM2 公钥点格式错误")
        val point = Affine(BigInteger(hex.substring(0, 64), 16), BigInteger(hex.substring(64), 16))
        if (point.x >= P || point.y >= P ||
            mod(point.y * point.y) != mod(point.x * point.x * point.x + A * point.x + B)
        ) {
            throw RuntimeException("SM2 公钥点不在曲线上")
        }
        return point
    }

    private fun randomScalar(): BigInteger {
        while (true) {
            val bytes = ByteArray(32)
            RANDOM.nextBytes(bytes)
            val scalar = BigInteger(1, bytes)
            if (scalar > ZERO && scalar < N) return scalar
        }
    }

    private fun kdf(input: ByteArray, length: Int): ByteArray {
        val out = ByteArray(length)
        var offset = 0
        var counter = 1
        while (offset < length) {
            val suffix = byteArrayOf(
                (counter ushr 24).toByte(), (counter ushr 16).toByte(),
                (counter ushr 8).toByte(), counter.toByte(),
            )
            val digest = sm3(input + suffix)
            val n = minOf(digest.size, length - offset)
            System.arraycopy(digest, 0, out, offset, n)
            offset += n
            counter++
        }
        return out
    }

    private fun hasNonZero(bytes: ByteArray): Boolean = bytes.any { it != 0.toByte() }

    fun generateKeyPair(): Pair<String, String> {
        val privateScalar = randomScalar()
        val publicPoint = scalarMultiply(privateScalar, G)
        return hex64(privateScalar) to ("04" + hex64(publicPoint.x) + hex64(publicPoint.y))
    }

    /** 返回不含 04 前缀的小写 hex（C1.x || C1.y || C2 || C3），调用方按需加 04 */
    fun encrypt(publicKey: String, plaintext: String): String {
        val target = parsePoint(publicKey)
        val message = plaintext.toByteArray(Charsets.UTF_8)
        while (true) {
            val ephemeral = randomScalar()
            val c1 = scalarMultiply(ephemeral, G)
            val shared = scalarMultiply(ephemeral, target)
            val xHex = hex64(shared.x)
            val yHex = hex64(shared.y)
            val xy = HttpUtil.hexToBytes(xHex + yHex)
            val mask = kdf(xy, message.size)
            if (message.isNotEmpty() && !hasNonZero(mask)) continue
            val c2 = ByteArray(message.size) { i -> (message[i].toInt() xor mask[i].toInt()).toByte() }
            val c3 = sm3(HttpUtil.hexToBytes(xHex) + message + HttpUtil.hexToBytes(yHex))
            return hex64(c1.x) + hex64(c1.y) + HttpUtil.hex(c2) + HttpUtil.hex(c3)
        }
    }

    fun decrypt(privateKeyHex: String, ciphertext: String): ByteArray {
        val priv = privateKeyHex.lowercase()
        if (!Regex("^[0-9a-f]{64}$").matches(priv)) throw RuntimeException("SM2 私钥格式错误")
        val privateScalar = BigInteger(priv, 16)
        if (privateScalar <= ZERO || privateScalar >= N) throw RuntimeException("SM2 私钥格式错误")
        val hex = ciphertext.lowercase().removePrefix("04")
        if (!Regex("^[0-9a-f]+$").matches(hex) || hex.length < 192 || hex.length % 2 != 0) {
            throw RuntimeException("SM2 密文格式错误")
        }
        // C1.x 恰好以 04 开头时，parsePoint 会剥错首位，补回 04 再解析
        val c1 = parsePoint("04" + hex.substring(0, 128))
        val c2 = HttpUtil.hexToBytes(hex.substring(128, hex.length - 64))
        val c3 = hex.substring(hex.length - 64)
        val shared = scalarMultiply(privateScalar, c1)
        val xHex = hex64(shared.x)
        val yHex = hex64(shared.y)
        val mask = kdf(HttpUtil.hexToBytes(xHex + yHex), c2.size)
        val message = ByteArray(c2.size) { i -> (c2[i].toInt() xor mask[i].toInt()).toByte() }
        val digest = HttpUtil.hex(sm3(HttpUtil.hexToBytes(xHex) + message + HttpUtil.hexToBytes(yHex)))
        if (digest != c3) throw RuntimeException("SM2 密文完整性校验失败")
        return message
    }
}
