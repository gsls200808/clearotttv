package com.clearotttv.tv.provider

import org.json.JSONObject
import java.net.URL
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

/** 江西广电，对应 NestJS src/jxntv/jxntv.service.ts */
class JxntvProvider : TvProvider {
    companion object {
        private data class Ch(
            val id: String,
            val key: String,
            val name: String,
            val streamName: String,
            val stream: String,
        )

        private val SOURCE = listOf(
            Ch("87", "jxtv1", "江西卫视", "tv_jxtv1.m3u8", "/live-jxtv/tv_jxtv1.m3u8"),
            Ch("86", "jxtv2", "都市频道", "tv_jxtv2.m3u8", "/live-jxtv/tv_jxtv2.m3u8"),
            Ch("85", "jxtv3", "经济生活频道", "tv_jxtv3_hd.m3u8", "/live-jxtv/tv_jxtv3_hd.m3u8"),
            Ch("83", "jxtv5", "公共·农业频道", "tv_jxtv5.m3u8", "/live-jxtv/tv_jxtv5.m3u8"),
            Ch("82", "jxtv6", "少儿频道", "tv_jxtv6.m3u8", "/live-jxtv/tv_jxtv6.m3u8"),
            Ch("81", "jxtv7", "新闻频道", "tv_jxtv7.m3u8", "/live-jxtv/tv_jxtv7.m3u8"),
            Ch("80", "jxtv8", "移动电视频道", "tv_jxtv8.m3u8", "/live-jxtv/tv_jxtv8.m3u8"),
            Ch("78", "tcpd", "陶瓷频道", "tv_taoci.m3u8", "/live-jxtv/tv_taoci.m3u8"),
        )

        val CHANNELS = SOURCE.map { TvChannel("jxntv", it.key, it.name, "江西广电") }

        private const val AUTH_API = "https://cdnauth.jxgdw.com/liveauth/pc"
        private const val CDN_BASE = "https://yun-live.jxtvcn.com.cn"
        private val ALLOWED_HOSTS = listOf("jxtvcn.com.cn")
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/158.0.0.0 Safari/537.36"
        private const val GPU =
            "Google Inc. (Intel), ANGLE (Intel, Intel(R) UHD Graphics 620 (0x00005917) " +
                "Direct3D11 vs_5_0 ps_5_0, D3D11)"
        private const val RANDOM_CHARS =
            "ABCDEFGHJKMNPQRSTWXYZabcdefhijkmnprstwxyz2345678oOLl9gqVvUuI1"
        private const val SIGN_SUFFIX = "gXmNaQROStYfd"
        private val CDN_HEADERS = mapOf(
            "User-Agent" to UA,
            "Referer" to "https://www.jxntv.cn/",
            "Accept" to "*/*",
        )
    }

    override val module: String = "jxntv"

    private data class CacheEntry(val buf: ByteArray, val exp: Long)
    private val segmentCache = ConcurrentHashMap<String, CacheEntry>()
    private val random = SecureRandom()

    private fun resolveChannel(input: String?): Ch {
        if (input.isNullOrEmpty()) return SOURCE[0]
        return SOURCE.find { it.id == input }
            ?: SOURCE.find { it.key == input }
            ?: SOURCE.find { it.streamName == input || it.stream == input }
            ?: SOURCE.find { it.name == input }
            ?: SOURCE[0]
    }

    private fun randomString(len: Int): String {
        val sb = StringBuilder(len)
        for (i in 0 until len) {
            sb.append(RANDOM_CHARS[random.nextInt(RANDOM_CHARS.length)])
        }
        return sb.toString()
    }

    private fun randomHex(bytes: Int): String {
        val b = ByteArray(bytes).also { random.nextBytes(it) }
        return HttpUtil.hex(b)
    }

    private fun getAuthToken(channel: Ch, uuid: String): Pair<String, String> {
        val t = System.currentTimeMillis() / 1000
        val etag = randomString(8)
        val authorization = HttpUtil.md5Hex("$t${channel.streamName}$etag$SIGN_SUFFIX")
        val headers = mapOf(
            "User-Agent" to UA,
            "Referer" to "https://www.jxntv.cn/",
            "Origin" to "https://www.jxntv.cn",
            "Accept" to "application/json, text/plain, */*",
            "Content-Type" to "application/json",
            "Authorization" to authorization,
            "ETag" to etag,
            "GPU" to GPU,
        )
        val body = JSONObject()
            .put("t", t)
            .put("stream", channel.streamName)
            .put("uuid", uuid)
            .toString()
        val res = HttpUtil.request(
            AUTH_API,
            method = "POST",
            headers = headers,
            body = body.toByteArray(Charsets.UTF_8),
            timeoutMs = 10000,
        )
        if (res.status !in 200..299) throw RuntimeException("upstream auth ${res.status}")
        val data = try {
            JSONObject(res.text())
        } catch (e: Exception) {
            throw RuntimeException("upstream auth invalid")
        }
        val rt = data.opt("t")?.toString() ?: ""
        val token = data.optString("token")
        if (rt.isEmpty() || token.isEmpty()) throw RuntimeException("upstream auth token missing")
        return Pair(rt, token)
    }

    override fun getPlaylist(baseUrl: String, params: Map<String, String>): PlaylistResult {
        val channel = resolveChannel(params["channelId"]?.takeIf { it.isNotEmpty() } ?: params["vodId"])
        val uuid = randomHex(6)
        val (t, token) = getAuthToken(channel, uuid)
        val playlistUrl = "$CDN_BASE${channel.stream}?source=pc&t=${HttpUtil.urlEncode(t)}" +
            "&token=${HttpUtil.urlEncode(token)}&uuid=$uuid"
        val res = HttpUtil.get(playlistUrl, CDN_HEADERS, 10000)
        if (res.status !in 200..299) throw RuntimeException("upstream playlist ${res.status}")
        val text = res.text()
        if (!text.startsWith("#EXTM3U")) throw RuntimeException("upstream playlist invalid")
        val finalUrl = res.finalUrl.ifEmpty { playlistUrl }
        val out = text.split(Regex("\r?\n")).joinToString("\n") { line ->
            val lineTrim = line.trim()
            if (lineTrim.isEmpty()) {
                line
            } else if (lineTrim.startsWith("#")) {
                Regex("URI=\"([^\"]+)\"").replace(line) { m ->
                    val uri = m.groupValues[1]
                    if (Regex("^data:", RegexOption.IGNORE_CASE).containsMatchIn(uri)) {
                        m.value
                    } else {
                        val abs = HttpUtil.resolveUrl(finalUrl, uri)
                        "URI=\"$baseUrl/api/jxntv/seg?u=${HttpUtil.b64UrlEncode(abs.toByteArray(Charsets.UTF_8))}\""
                    }
                }
            } else {
                val abs = HttpUtil.resolveUrl(finalUrl, lineTrim)
                "$baseUrl/api/jxntv/seg?u=${HttpUtil.b64UrlEncode(abs.toByteArray(Charsets.UTF_8))}"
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
            val res = HttpUtil.get(url, CDN_HEADERS, 15000)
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
