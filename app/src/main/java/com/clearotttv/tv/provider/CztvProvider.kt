package com.clearotttv.tv.provider

import org.json.JSONArray
import org.json.JSONObject
import java.net.URL
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

/** 浙江广电，对应 NestJS src/cztv/cztv.service.ts */
class CztvProvider : TvProvider {
    companion object {
        val CHANNELS = listOf(
            TvChannel("cztv", "101", "浙江卫视", "浙江广电"),
            TvChannel("cztv", "102", "钱江都市", "浙江广电"),
            TvChannel("cztv", "103", "经济生活", "浙江广电"),
            TvChannel("cztv", "104", "教科影视", "浙江广电"),
            TvChannel("cztv", "106", "民生休闲", "浙江广电"),
            TvChannel("cztv", "107", "新闻", "浙江广电"),
            TvChannel("cztv", "108", "少儿频道", "浙江广电"),
            TvChannel("cztv", "110", "浙江国际", "浙江广电"),
            TvChannel("cztv", "111", "好易购", "浙江广电"),
            TvChannel("cztv", "112", "之江纪录", "浙江广电"),
        )

        private const val PLAY_INFO_API = "https://zlive-das.cztv.com/zapp/live/tv/channel/playInfo"
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/158.0.0.0 Safari/537.36"
        private val API_HEADERS = mapOf(
            "User-Agent" to UA,
            "Referer" to "https://www.cztv.com/liveTV",
            "Accept" to "application/json, text/plain, */*",
        )
        private val CDN_HEADERS = mapOf(
            "User-Agent" to UA,
            "Referer" to "https://www.cztv.com/liveTV",
            "Origin" to "https://www.cztv.com",
            "Accept" to "*/*",
        )
        private val CDN_KEYS: Map<String, String> = buildMap {
            for (i in 1..7) {
                put("zwebl0$i.cztv.com", "CHWr9VybUeBZE1VB")
                put("zhfivel0$i.cztv.com", "9T08yiAoqM4eeCwV")
            }
            put("zappl01.cztv.com", "F7nW84dyAfswpyB0")
            put("zappl02.cztv.com", "F7nW84dyAfswpyB0")
        }
    }

    override val module: String = "cztv"

    private data class CacheEntry(val url: String, val exp: Long)
    private val liveCache = ConcurrentHashMap<String, CacheEntry>()
    private val random = SecureRandom()

    private fun resolveChannelId(vodId: String?): String {
        if (vodId.isNullOrEmpty()) return CHANNELS[0].vodId
        if (CHANNELS.any { it.vodId == vodId }) return vodId
        CHANNELS.firstOrNull { it.name == vodId }?.let { return it.vodId }
        if (Regex("^\\d+$").matches(vodId)) return vodId
        return CHANNELS[0].vodId
    }

    /** auth_key = 秒级时间戳-32位随机串-0-md5(pathname-时间戳-随机串-0-key) */
    private fun signCdnUrl(raw: String): String? {
        val u = try {
            URL(raw)
        } catch (e: Exception) {
            return null
        }
        val key = CDN_KEYS[u.host?.lowercase()] ?: return null
        val ts = System.currentTimeMillis() / 1000
        val randBytes = ByteArray(16).also { random.nextBytes(it) }
        val rand = HttpUtil.hex(randBytes)
        val uid = "0"
        val hash = HttpUtil.md5Hex("${u.path}-$ts-$rand-$uid-$key")
        val query = (u.query ?: "")
            .split("&")
            .filter { it.isNotEmpty() && !it.startsWith("auth_key=") }
            .toMutableList()
        query.add("auth_key=$ts-$rand-$uid-$hash")
        val port = if (u.port > 0) ":${u.port}" else ""
        return "${u.protocol}://${u.host}$port${u.path}?${query.joinToString("&")}"
    }

    private fun fetchPlayUrl(channelId: String): String {
        val url = "$PLAY_INFO_API?channelId=${HttpUtil.urlEncode(channelId)}&platform=WEB"
        val res = HttpUtil.get(url, API_HEADERS, 10000)
        if (res.status !in 200..299) throw RuntimeException("upstream api ${res.status}")
        val json = try {
            JSONObject(res.text())
        } catch (e: Exception) {
            throw RuntimeException("upstream api invalid json")
        }
        val success = json.optBoolean("success", false)
        if (!success && json.optString("code") != "200") {
            throw RuntimeException("upstream api code ${json.optString("code")}")
        }
        val streams = json.optJSONObject("data")?.optJSONArray("multiBitrateStreamList")
            ?: JSONArray()
        var stream: JSONObject? = null
        for (code in listOf("1080P", "720P", "AUDIO")) {
            for (i in 0 until streams.length()) {
                val s = streams.optJSONObject(i) ?: continue
                val urls = s.optJSONArray("urlList")
                if (s.optString("bitrateCode") == code && urls != null && urls.length() > 0) {
                    stream = s
                    break
                }
            }
            if (stream != null) break
        }
        if (stream == null) {
            for (i in 0 until streams.length()) {
                val s = streams.optJSONObject(i) ?: continue
                val urls = s.optJSONArray("urlList")
                if (urls != null && urls.length() > 0) {
                    stream = s
                    break
                }
            }
        }
        if (stream == null) throw RuntimeException("live stream not found")
        val urlList = stream.optJSONArray("urlList") ?: JSONArray()
        for (i in 0 until urlList.length()) {
            val item = urlList.optString(i)
            try {
                val host = URL(item).host.lowercase()
                if (CDN_KEYS.containsKey(host)) return item
            } catch (e: Exception) {
                // 跳过非法地址
            }
        }
        throw RuntimeException("live stream host not supported")
    }

    private fun getLiveUrl(channelId: String, force: Boolean): String {
        val now = System.currentTimeMillis()
        if (force) {
            liveCache.remove(channelId)
        } else {
            liveCache[channelId]?.let { if (it.exp > now) return it.url }
        }
        val url = fetchPlayUrl(channelId)
        liveCache[channelId] = CacheEntry(url, now + 60 * 1000L)
        return url
    }

    override fun getPlaylist(baseUrl: String, params: Map<String, String>): PlaylistResult {
        val channelId = resolveChannelId(params["vodId"] ?: params["channelId"])
        var lastErr: Throwable? = null
        for (attempt in 0..1) {
            try {
                val liveUrl = getLiveUrl(channelId, attempt > 0)
                val signedPlaylist = signCdnUrl(liveUrl) ?: throw RuntimeException("unsupported stream host")
                val res = HttpUtil.get(signedPlaylist, CDN_HEADERS, 10000)
                if (res.status !in 200..299) {
                    liveCache.remove(channelId)
                    throw RuntimeException("upstream playlist ${res.status}")
                }
                val text = res.text()
                if (!text.startsWith("#EXTM3U")) {
                    liveCache.remove(channelId)
                    throw RuntimeException("upstream playlist invalid")
                }
                val playlistUrl = res.finalUrl.ifEmpty { signedPlaylist }
                val signedUrl = { raw: String ->
                    try {
                        val abs = HttpUtil.resolveUrl(playlistUrl, raw)
                        signCdnUrl(abs) ?: abs
                    } catch (e: Exception) {
                        raw
                    }
                }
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
                                "URI=\"${signedUrl(uri)}\""
                            }
                        }
                    } else {
                        signedUrl(t)
                    }
                }
                return PlaylistResult.M3u8(out)
            } catch (e: Exception) {
                lastErr = e
                liveCache.remove(channelId)
            }
        }
        throw RuntimeException(lastErr?.message ?: "playlist failed")
    }
}
