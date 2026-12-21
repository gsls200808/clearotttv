package com.clearotttv.tv.provider

import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** 青岛广电，对应 NestJS src/qtv/qtv.service.ts */
class QtvProvider : TvProvider {
    companion object {
        val CHANNELS = listOf(
            TvChannel("qtv", "qtv1", "新闻综合", "青岛广电"),
            TvChannel("qtv", "qtv2", "经济生活", "青岛广电"),
            TvChannel("qtv", "qtv4", "银色年华", "青岛广电"),
            TvChannel("qtv", "qtv6", "教育", "青岛广电"),
        )

        private val VOD_MAP = mapOf(
            "qtv1" to "qtv1at",
            "qtv2" to "qtv2at",
            "qtv4" to "qtv4at",
            "qtv6" to "qtv6at",
        )

        private const val API_BASE = "https://video10.qtv.com.cn"
        private val OTT_KEY = HttpUtil.hexToBytes("7164786d746f74746172637669646574")
        private val UPSTREAM_HEADERS = mapOf(
            "Referer" to "https://www.qtv.com.cn/",
            "Origin" to "https://www.qtv.com.cn",
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/158.0.0.0 Safari/537.36",
            "Accept" to "*/*",
        )
        private val ALLOWED_HOSTS = listOf("qtv.com.cn")
    }

    override val module: String = "qtv"

    private data class CacheEntry(val buf: ByteArray, val exp: Long)
    private val segmentCache = ConcurrentHashMap<String, CacheEntry>()

    private fun resolveChannelName(vodId: String?): String {
        if (vodId.isNullOrEmpty()) return VOD_MAP.getValue("qtv1")
        VOD_MAP[vodId]?.let { return it }
        if (Regex("^qtv\\d+at$").matches(vodId)) return vodId
        return VOD_MAP.getValue("qtv1")
    }

    override fun getPlaylist(baseUrl: String, params: Map<String, String>): PlaylistResult {
        val channelName = resolveChannelName(params["vodId"] ?: params["channelId"])
        val manifestUrl = "$API_BASE/drm/$channelName/manifest.m3u8"
        val res = HttpUtil.get(manifestUrl, UPSTREAM_HEADERS, 10000)
        if (res.status !in 200..299) throw RuntimeException("upstream playlist ${res.status}")
        val text = res.text()
        if (!text.startsWith("#EXTM3U")) throw RuntimeException("upstream playlist invalid")
        val finalUrl = res.finalUrl.ifEmpty { manifestUrl }
        val out = text.split(Regex("\r?\n")).joinToString("\n") { line ->
            val t = line.trim()
            if (t.isEmpty()) {
                line
            } else if (t.startsWith("#")) {
                Regex("URI=\"([^\"]+)\"").replace(line) { m ->
                    val uri = m.groupValues[1]
                    if (Regex("^data:", RegexOption.IGNORE_CASE).containsMatchIn(uri)) {
                        m.value
                    } else {
                        val abs = HttpUtil.resolveUrl(finalUrl, uri)
                        "URI=\"$baseUrl/api/qtv/seg?u=${HttpUtil.b64UrlEncode(abs.toByteArray(Charsets.UTF_8))}\""
                    }
                }
            } else {
                val abs = HttpUtil.resolveUrl(finalUrl, t)
                "$baseUrl/api/qtv/seg?u=${HttpUtil.b64UrlEncode(abs.toByteArray(Charsets.UTF_8))}"
            }
        }
        return PlaylistResult.M3u8(out)
    }

    private fun validateSegmentUrl(url: String): String {
        val u = try {
            URL(url)
        } catch (e: Exception) {
            throw ApiError(403, "invalid url")
        }
        if (u.protocol != "https" && u.protocol != "http") throw ApiError(403, "invalid url")
        val host = u.host?.lowercase() ?: throw ApiError(403, "invalid url")
        if (!ALLOWED_HOSTS.any { host == it || host.endsWith(".$it") }) {
            throw ApiError(403, "host not allowed")
        }
        return u.toString()
    }

    private fun aesDecrypt(data: ByteArray, key: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(ByteArray(16)))
        return cipher.doFinal(data)
    }

    private fun safeSub(data: ByteArray, from: Int, to: Int): ByteArray {
        val s = from.coerceIn(0, data.size)
        val e = to.coerceIn(s, data.size)
        return data.copyOfRange(s, e)
    }

    /** 当虹云播放器 ARCVIDEO-PROTECTED 分片解密 */
    private fun decryptSegment(data: ByteArray): ByteArray {
        if (data.size <= 44) return data
        val magic = String(data, 0, 18, Charsets.ISO_8859_1)
        if (magic != "ARCVIDEO-PROTECTED") return data
        val i = data[19].toInt() and 0xFF
        val s = ((data[20].toInt() and 0xFF) shl 24) or
            ((data[21].toInt() and 0xFF) shl 16) or
            ((data[22].toInt() and 0xFF) shl 8) or
            (data[23].toInt() and 0xFF)
        val o = ((data[32].toInt() and 0xFF) + 1) * i
        val u = minOf(o, s)
        if (u + 44 > data.size) return data

        val keyBlock = data.copyOfRange(u + 28, u + 44)
        val derivedKey = aesDecrypt(keyBlock, OTT_KEY)
        val paddedLen = 16 * ((s + 15) / 16)

        val payload = if (o < paddedLen) {
            safeSub(data, 28, 28 + o) + safeSub(data, 44 + o, 44 + paddedLen)
        } else {
            safeSub(data, 28, s)
        }
        return aesDecrypt(payload, derivedKey)
    }

    override fun getSegment(params: Map<String, String>, range: String?): SegmentResult {
        val encoded = params["u"]
        if (encoded.isNullOrEmpty()) throw ApiError(403, "missing url")
        val url = validateSegmentUrl(String(HttpUtil.b64UrlDecode(encoded), Charsets.UTF_8))
        val now = System.currentTimeMillis()
        val cached = segmentCache[url]?.takeIf { it.exp > now }?.buf
        val out: ByteArray = if (cached != null) {
            cached
        } else {
            val res = HttpUtil.get(url, UPSTREAM_HEADERS, 15000)
            if (res.status !in 200..299) throw RuntimeException("upstream segment ${res.status}")
            val body = decryptSegment(res.body)
            segmentCache[url] = CacheEntry(body, now + 120000L)
            if (segmentCache.size > 40) {
                val it = segmentCache.entries.iterator()
                while (it.hasNext() && segmentCache.size > 40) {
                    val e = it.next()
                    if (e.value.exp <= now || segmentCache.size > 40) it.remove()
                }
            }
            body
        }
        return SegmentRange.slice(out, range)
    }
}
