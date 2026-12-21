package com.clearotttv.tv.provider

import org.json.JSONTokener
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/** 深圳广电，对应 NestJS src/sztv/sztv.service.ts */
class SztvProvider : TvProvider {
    companion object {
        private data class Ch(
            val key: String,
            val liveId: String,
            val name: String,
            val rate: Int,
        )

        private val SOURCE = listOf(
            Ch("szws", "AxeFRth", "深圳卫视", 500),
            Ch("szdsj", "4azbkoY", "深圳电视剧频道", 500),
            Ch("szse", "1SIQj6s", "深圳少儿频道", 500),
            Ch("yhgw", "BJ5u5k2", "宜和购物频道", 500),
            Ch("szws4k", "R77mK1v", "深圳卫视-4k", 500),
            Ch("szds", "ZwxzUXr", "深圳都市频道", 500),
            Ch("gjpd", "sztvgjpd", "国际频道", 500),
            Ch("ydpd", "wDF6KJ3", "移动频道", 500),
        )

        val CHANNELS = SOURCE.map { TvChannel("sztv", it.key, it.name, "深圳广电") }

        private const val KEY_API = "https://hls-api.sztv.com.cn/getCutvHlsLiveKey"
        private const val CDN_BASE = "https://sztv-live.sztv.com.cn"
        private val ALLOWED_HOSTS = listOf("sztv.com.cn")
        private const val KEY_SALT = "cutvLiveStream|Dream2017"
        private const val SIGN_SALT = "ejow6p6p6hmrm9g96beh2knecdq5kyw9bp0zxyg7"
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/158.0.0.0 Safari/537.36"
        private val HEADERS = mapOf(
            "User-Agent" to UA,
            "Referer" to "https://www.sztv.com.cn/",
            "Accept" to "*/*",
        )
    }

    override val module: String = "sztv"

    private data class CacheEntry(val buf: ByteArray, val exp: Long)
    private val segmentCache = ConcurrentHashMap<String, CacheEntry>()

    private fun resolveChannel(input: String?): Ch {
        if (input.isNullOrEmpty()) return SOURCE[0]
        return SOURCE.find { it.key == input }
            ?: SOURCE.find { it.liveId == input }
            ?: SOURCE.find { it.name == input }
            ?: SOURCE[0]
    }

    /** 先换位（后半段拼前半段），再反转后 Base64 解码 */
    private fun decodeKey(a: String): String {
        val b = a.length - a.length / 2
        val shifted = a.substring(b) + a.substring(0, b)
        val reversed = shifted.reversed()
        return String(HttpUtil.b64Decode(reversed), Charsets.UTF_8)
    }

    private fun getPlayPath(channel: Ch): String {
        val sec = System.currentTimeMillis() / 1000
        val token = HttpUtil.md5Hex("$sec${channel.liveId}$KEY_SALT")
        val keyUrl = "$KEY_API?t=$sec&id=${channel.liveId}&token=$token&at=1"
        val res = HttpUtil.get(keyUrl, HEADERS, 10000)
        if (res.status !in 200..299) throw RuntimeException("upstream key ${res.status}")
        val keyResp = try {
            JSONTokener(res.text()).nextValue() as? String
        } catch (e: Exception) {
            throw RuntimeException("upstream key invalid")
        }
        if (keyResp.isNullOrEmpty()) throw RuntimeException("upstream key missing")
        val aid = decodeKey(keyResp)
        if (aid.isEmpty()) throw RuntimeException("upstream key decode failed")
        return "/${channel.liveId}/${channel.rate}/$aid.m3u8"
    }

    override fun getPlaylist(baseUrl: String, params: Map<String, String>): PlaylistResult {
        val channel = resolveChannel(params["channelId"]?.takeIf { it.isNotEmpty() } ?: params["vodId"])
        val path = getPlayPath(channel)
        val tHex = java.lang.Long.toHexString((System.currentTimeMillis() + 7200000L) / 1000)
        val sign = HttpUtil.md5Hex("$SIGN_SALT$path$tHex")
        val playlistUrl = "$CDN_BASE$path?sign=$sign&t=$tHex"
        val res = HttpUtil.get(playlistUrl, HEADERS, 10000)
        if (res.status !in 200..299) throw RuntimeException("upstream playlist ${res.status}")
        val text = res.text()
        if (!text.startsWith("#EXTM3U")) throw RuntimeException("upstream playlist invalid")
        val finalUrl = res.finalUrl.ifEmpty { playlistUrl }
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
                        "URI=\"$baseUrl/api/sztv/seg?u=${HttpUtil.b64UrlEncode(abs.toByteArray(Charsets.UTF_8))}\""
                    }
                }
            } else {
                val abs = HttpUtil.resolveUrl(finalUrl, t)
                "$baseUrl/api/sztv/seg?u=${HttpUtil.b64UrlEncode(abs.toByteArray(Charsets.UTF_8))}"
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

    override fun getSegment(params: Map<String, String>, range: String?): SegmentResult {
        val encoded = params["u"]
        if (encoded.isNullOrEmpty()) throw ApiError(403, "missing url")
        val url = validateSegmentUrl(String(HttpUtil.b64UrlDecode(encoded), Charsets.UTF_8))
        val now = System.currentTimeMillis()
        val cached = segmentCache[url]?.takeIf { it.exp > now }?.buf
        val out: ByteArray = if (cached != null) {
            cached
        } else {
            val res = HttpUtil.get(url, HEADERS, 15000)
            if (res.status !in 200..299) throw RuntimeException("upstream segment ${res.status}")
            val body = res.body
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
