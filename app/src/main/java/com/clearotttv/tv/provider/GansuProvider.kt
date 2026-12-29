package com.clearotttv.tv.provider

import org.json.JSONObject
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

data class GansuChannel(
    val channelId: String,
    val rawName: String,
    val name: String,
)

/** 甘肃广电官网 6 路频道，对应 NestJS src/gansu/gansu.service.ts */
class GansuProvider : TvProvider {

    companion object {
        private const val CHANNEL_API =
            "https://app-api.gstv.com.cn/gs/liveRoomConfig/getTvBroadcastLiveList"
        private const val MEDIA_HOST = "live.gstv.com.cn"
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
        private val MEDIA_HEADERS = mapOf(
            "User-Agent" to UA,
            "Origin" to "https://www.gstv.com.cn",
            "Referer" to "https://www.gstv.com.cn/",
        )
        private val HLS_PATH_RE = Regex("^/live/[a-z0-9_-]+\\.m3u8$", RegexOption.IGNORE_CASE)
        private val ESCAPE_RE = Regex("%2f|%5c", RegexOption.IGNORE_CASE)
        private val REDIRECT_STATUSES = setOf(301, 302, 303, 307, 308)
        private const val CHANNEL_LIST_TTL_MS = 60 * 1000L
        private const val CHANNEL_LIST_RETRY_MS = 10 * 1000L
        private const val MAX_RESPONSE_SIZE = 2 * 1024 * 1024
        private const val MAX_SEGMENT_BYTES = 8 * 1024 * 1024
        private const val SEGMENT_CACHE_TTL_MS = 120_000L
        private const val SEGMENT_CACHE_MAX = 40

        val CHANNELS = listOf(
            GansuChannel("1", "甘肃卫视", "甘肃卫视"),
            GansuChannel("2", "文化影视", "甘肃文化影视"),
            GansuChannel("3", "移动电视", "甘肃移动电视"),
            GansuChannel("4", "少儿频道", "甘肃少儿"),
            GansuChannel("5", "科教频道", "甘肃科教"),
            GansuChannel("6", "公共应急", "甘肃公共应急"),
        )
        val TV_CHANNELS = CHANNELS.map { TvChannel("gansu", it.channelId, it.name, "甘肃广电") }
        private val CHANNEL_BY_ID = CHANNELS.associateBy { it.channelId }

        /** 全代理登记清单、密钥和分片前统一校验，避免官方清单注入任意回源 */
        fun officialAssetUrl(raw: String): String {
            val u = try {
                URL(raw.trim())
            } catch (e: Exception) {
                throw ApiError(403, "invalid url")
            }
            if (u.protocol != "https" ||
                !u.userInfo.isNullOrEmpty() ||
                (u.port != -1 && u.port != 443) ||
                u.host != MEDIA_HOST ||
                !u.path.startsWith("/live/") ||
                ESCAPE_RE.containsMatchIn(u.path) ||
                !u.ref.isNullOrEmpty()
            ) {
                throw ApiError(403, "甘肃广电返回了非官方媒体地址")
            }
            return u.toString()
        }

        private fun officialHlsUrl(raw: String): String {
            val url = officialAssetUrl(raw)
            if (!HLS_PATH_RE.matches(URL(url).path)) {
                throw ApiError(403, "甘肃广电返回的不是有效 HLS 入口")
            }
            return url
        }

        private fun parseChannelList(payload: JSONObject): Map<String, String> {
            if (payload.optString("code") != "200" ||
                !payload.isNull("success") && !payload.optBoolean("success") ||
                payload.isNull("data")
            ) {
                throw RuntimeException("甘肃频道接口返回异常")
            }
            val rows = payload.optJSONArray("data") ?: throw RuntimeException("甘肃频道接口返回异常")
            val result = LinkedHashMap<String, String>()
            for (channel in CHANNELS) {
                val matches = ArrayList<JSONObject>()
                for (i in 0 until rows.length()) {
                    val item = rows.optJSONObject(i) ?: continue
                    if (item.optString("id") == channel.channelId) matches.add(item)
                }
                if (matches.size != 1) continue
                val item = matches[0]
                if (item.optInt("type") != 1 ||
                    item.optInt("shelfStatus") != 1 ||
                    item.optString("liveTitle").trim() != channel.rawName ||
                    item.isNull("liveUrl")
                ) {
                    continue
                }
                try {
                    result[channel.channelId] = officialHlsUrl(item.optString("liveUrl"))
                } catch (e: Exception) {
                    // 单路异常隔离，不影响其余健康频道
                }
            }
            return result
        }

        private fun encodeB64Url(s: String): String =
            HttpUtil.b64UrlEncode(s.toByteArray(Charsets.UTF_8))

        private fun decodeB64Url(s: String): String =
            String(HttpUtil.b64UrlDecode(s), Charsets.UTF_8)

        private fun segUrl(base: String, absolute: String): String =
            "$base/api/gansu/seg?u=${encodeB64Url(absolute)}&b=${encodeB64Url(base)}"

        private fun requestText(
            url: String,
            headers: Map<String, String>,
            method: String = "GET",
            body: String? = null,
        ): HttpUtil.Response {
            val res = HttpUtil.request(
                url, method, headers, body?.toByteArray(Charsets.UTF_8), 15000, false,
            )
            if (res.body.size > MAX_RESPONSE_SIZE) throw RuntimeException("甘肃广电上游响应过大")
            return res
        }

        private fun requestMedia(url: String, maxBytes: Int = MAX_RESPONSE_SIZE): ByteArray {
            val res = HttpUtil.request(url, "GET", MEDIA_HEADERS, null, 15000, false)
            if (res.status !in 200..299) throw RuntimeException("甘肃广电直播 HTTP ${res.status}")
            if (res.body.size > maxBytes) throw RuntimeException("甘肃广电响应过大")
            return res.body
        }

        private fun hlsRefs(text: String, baseUrl: String): List<String> {
            val refs = ArrayList<String>()
            for (rawLine in text.removePrefix(0xFEFF.toChar().toString()).split(Regex("\r?\n"))) {
                val value = rawLine.trim()
                if (value.isEmpty()) continue
                if (value.startsWith("#")) {
                    for (m in Regex("URI=\"([^\"]+)\"").findAll(value)) {
                        refs.add(HttpUtil.resolveUrl(baseUrl, m.groupValues[1]))
                    }
                } else {
                    refs.add(HttpUtil.resolveUrl(baseUrl, value))
                }
            }
            return refs
        }
    }

    override val module: String = "gansu"

    @Volatile
    private var urls: Map<String, String> = emptyMap()
    @Volatile
    private var refreshAt = 0L
    @Volatile
    private var retryAt = 0L
    private val channelLock = Any()
    private val mediaCache = ConcurrentHashMap<String, Pair<ByteArray, Long>>()

    private fun channelUrls(): Map<String, String> {
        val now = System.currentTimeMillis()
        if (urls.isNotEmpty() && (refreshAt > now || retryAt > now)) return urls
        return synchronized(channelLock) {
            val t = System.currentTimeMillis()
            if (urls.isNotEmpty() && (refreshAt > t || retryAt > t)) {
                urls
            } else {
                val headers = mapOf(
                    "User-Agent" to UA,
                    "Accept" to "application/json, text/plain, */*",
                    "Content-Type" to "application/json",
                    "Origin" to "https://www.gstv.com.cn",
                    "Referer" to "https://www.gstv.com.cn/",
                )
                try {
                    val res = requestText(CHANNEL_API, headers, "POST", """{"type":1}""")
                    if (res.status in REDIRECT_STATUSES) {
                        throw RuntimeException("甘肃频道接口返回了不安全的重定向")
                    }
                    if (res.status !in 200..299) throw RuntimeException("甘肃频道接口 HTTP ${res.status}")
                    val fresh = parseChannelList(JSONObject(res.text()))
                    if (fresh.isEmpty()) throw RuntimeException("甘肃广电当前没有返回任何有效直播地址")
                    val merged = LinkedHashMap(fresh)
                    for ((ref, url) in urls) if (!merged.containsKey(ref)) merged[ref] = url
                    urls = merged
                    refreshAt = t + CHANNEL_LIST_TTL_MS
                    retryAt = 0L
                    urls
                } catch (e: Exception) {
                    if (urls.isEmpty()) throw e
                    retryAt = t + CHANNEL_LIST_RETRY_MS
                    urls
                }
            }
        }
    }

    private fun requestManifest(raw: String): Pair<String, String> {
        var url = officialHlsUrl(raw)
        for (redirects in 0..3) {
            val res = requestText(url, MEDIA_HEADERS)
            if (res.status in REDIRECT_STATUSES) {
                val location = res.header("Location") ?: throw RuntimeException("甘肃直播清单重定向缺少地址")
                url = officialHlsUrl(HttpUtil.resolveUrl(url, location))
                continue
            }
            if (res.status !in 200..299) throw RuntimeException("甘肃直播清单 HTTP ${res.status}")
            val text = res.text()
            if (!text.trimStart().startsWith("#EXTM3U")) throw RuntimeException("甘肃广电上游不是 HLS 清单")
            for (ref in hlsRefs(text, url)) officialAssetUrl(ref)
            return text to url
        }
        throw RuntimeException("甘肃直播清单重定向次数过多")
    }

    private fun getBaseUrl(baseUrl: String): String = baseUrl.trimEnd('/')

    private fun rewritePlaylist(text: String, baseUrl: String, base: String): String {
        return text.split(Regex("\r?\n")).joinToString("\n") { line ->
            val t = line.trim()
            if (t.isEmpty()) return@joinToString line
            if (t.startsWith("#")) {
                line.replace(Regex("URI=\"([^\"]+)\"")) { m ->
                    val uri = m.groupValues[1]
                    if (uri.startsWith("data:", ignoreCase = true)) return@replace m.value
                    try {
                        val abs = officialAssetUrl(HttpUtil.resolveUrl(baseUrl, uri))
                        "URI=\"${segUrl(base, abs)}\""
                    } catch (e: Exception) {
                        m.value
                    }
                }
            } else {
                try {
                    val abs = officialAssetUrl(HttpUtil.resolveUrl(baseUrl, t))
                    segUrl(base, abs)
                } catch (e: Exception) {
                    line
                }
            }
        }
    }

    override fun getPlaylist(baseUrl: String, params: Map<String, String>): PlaylistResult {
        val channel = CHANNEL_BY_ID[params["vodId"].orEmpty()] ?: throw ApiError(403, "甘肃频道不存在")
        var streamUrl = channelUrls()[channel.channelId]
            ?: throw RuntimeException("${channel.name} 当前不在官网有效直播列表中")
        val manifest = try {
            requestManifest(streamUrl)
        } catch (e: Exception) {
            // 官网若轮换不透明入口文件名，立即重读频道表
            refreshAt = 0L
            synchronized(channelLock) {
                val updated = LinkedHashMap(urls)
                updated.remove(channel.channelId)
                urls = updated
            }
            streamUrl = channelUrls()[channel.channelId]
                ?: throw RuntimeException("${channel.name} 当前不在官网有效直播列表中")
            requestManifest(streamUrl)
        }
        val text = manifest.first
        if (!text.contains("#EXTINF:") && !text.contains("#EXT-X-STREAM-INF:")) {
            throw RuntimeException("甘肃广电上游不是 HLS 清单")
        }
        return PlaylistResult.M3u8(rewritePlaylist(text, manifest.second, getBaseUrl(baseUrl)))
    }

    override fun getSegment(params: Map<String, String>, range: String?): SegmentResult {
        val encoded = params["u"] ?: throw ApiError(403, "missing url")
        val url = officialAssetUrl(decodeB64Url(encoded))
        val isManifest = URL(url).path.lowercase().endsWith(".m3u8")
        if (!isManifest) {
            val now = System.currentTimeMillis()
            mediaCache[url]?.let { if (it.second > now) return SegmentResult(200, it.first) }
        }
        val body = requestMedia(url, if (isManifest) MAX_RESPONSE_SIZE else MAX_SEGMENT_BYTES)
        if (isManifest) {
            val text = String(body, Charsets.UTF_8)
            if (!text.trimStart().startsWith("#EXTM3U")) {
                throw RuntimeException("甘肃广电上游不是 HLS 清单")
            }
            for (ref in hlsRefs(text, url)) officialAssetUrl(ref)
            val base = params["b"]?.let {
                try {
                    decodeB64Url(it)
                } catch (e: Exception) {
                    ""
                }
            }.orEmpty()
            val rewritten = if (base.isNotEmpty()) rewritePlaylist(text, url, base) else text
            return SegmentResult(
                200,
                rewritten.toByteArray(Charsets.UTF_8),
                contentType = "application/vnd.apple.mpegurl; charset=utf-8",
            )
        }
        mediaCache[url] = body to (System.currentTimeMillis() + SEGMENT_CACHE_TTL_MS)
        if (mediaCache.size > SEGMENT_CACHE_MAX) {
            val now = System.currentTimeMillis()
            val it = mediaCache.entries.iterator()
            while (it.hasNext()) {
                if (it.next().value.second <= now) it.remove()
            }
            while (mediaCache.size > SEGMENT_CACHE_MAX) {
                val oldest = mediaCache.entries.iterator()
                if (!oldest.hasNext()) break
                oldest.next()
                oldest.remove()
            }
        }
        return SegmentResult(200, body)
    }
}
