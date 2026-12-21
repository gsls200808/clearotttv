package com.clearotttv.tv.provider

import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/** 江苏广电，对应 NestJS src/jstv/jstv.service.ts */
class JstvProvider : TvProvider {
    companion object {
        private data class Ch(val id: String, val en: String, val name: String)

        private val SOURCE = listOf(
            Ch("534", "jsws", "江苏卫视"),
            Ch("535", "jscs", "江苏城市"),
            Ch("536", "jsxw", "江苏公共新闻"),
            Ch("556", "jszy", "江苏综艺"),
            Ch("542", "jsys", "江苏影视"),
            Ch("537", "jsxx", "江苏体育休闲"),
            Ch("545", "jsjy", "江苏教育"),
            Ch("544", "jsgj", "江苏国际"),
            Ch("543", "ymkt", "优漫卡通"),
        )

        val CHANNELS = SOURCE.map { TvChannel("jstv", it.id, it.name, "江苏广电") }

        private const val CDN_HOST = "litchi-play-encrypted-site.jstv.com"
        private const val SIGN_KEY = "enxG6z6eEWFWKHeTFNQ8"
        private val ALLOWED_HOSTS = listOf("jstv.com")
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/158.0.0.0 Safari/537.36"
        private val CDN_HEADERS = mapOf(
            "User-Agent" to UA,
            "Referer" to "https://live.jstv.com/",
            "Origin" to "https://live.jstv.com",
            "Accept" to "*/*",
        )
    }

    override val module: String = "jstv"

    private data class CacheEntry(val buf: ByteArray, val exp: Long)
    private val segmentCache = ConcurrentHashMap<String, CacheEntry>()

    private fun resolveChannel(input: String?): Ch {
        if (input.isNullOrEmpty()) return SOURCE[0]
        return SOURCE.find { it.id == input }
            ?: SOURCE.find { it.en == input }
            ?: SOURCE.find { it.name == input }
            ?: SOURCE[0]
    }

    private fun buildSignedPlaylistUrl(channel: Ch): String {
        val streamName = "${channel.en}pro"
        val txTime = java.lang.Long.toHexString(System.currentTimeMillis() / 1000 + 180)
        val txSecret = HttpUtil.md5Hex("$SIGN_KEY$streamName$txTime")
        return "https://$CDN_HOST/applive/$streamName.m3u8?txSecret=$txSecret&txTime=$txTime"
    }

    override fun getPlaylist(baseUrl: String, params: Map<String, String>): PlaylistResult {
        val channel = resolveChannel(params["channelId"]?.takeIf { it.isNotEmpty() } ?: params["vodId"])
        val signedUrl = buildSignedPlaylistUrl(channel)
        val res = HttpUtil.get(signedUrl, CDN_HEADERS, 10000)
        if (res.status !in 200..299) throw RuntimeException("upstream playlist ${res.status}")
        val text = res.text()
        if (!text.startsWith("#EXTM3U")) throw RuntimeException("upstream playlist invalid")
        val playlistUrl = res.finalUrl.ifEmpty { signedUrl }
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
                        val abs = HttpUtil.resolveUrl(playlistUrl, uri)
                        "URI=\"$baseUrl/api/jstv/seg?u=${HttpUtil.b64UrlEncode(abs.toByteArray(Charsets.UTF_8))}\""
                    }
                }
            } else {
                val abs = HttpUtil.resolveUrl(playlistUrl, t)
                "$baseUrl/api/jstv/seg?u=${HttpUtil.b64UrlEncode(abs.toByteArray(Charsets.UTF_8))}"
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
