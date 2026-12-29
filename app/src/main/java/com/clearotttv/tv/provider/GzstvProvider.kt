package com.clearotttv.tv.provider

import org.json.JSONObject
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

data class GzstvChannel(
    val ref: String,
    val slug: String,
    val streamName: String,
    val rawName: String,
    val name: String,
)

/** 贵州广电官网 8 路频道，对应 NestJS src/gzstv/gzstv.service.ts */
class GzstvProvider : TvProvider {

    companion object {
        private const val API_ORIGIN = "https://api.gzstv.com"
        private const val PAGE_ORIGIN = "https://www.gzstv.com"
        private const val MEDIA_HOST = "9bwaz8y2.gzstv.com"
        private const val MEDIA_PATH_PREFIX = "/live/"
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
        private val MEDIA_HEADERS = mapOf(
            "User-Agent" to UA,
            "Origin" to PAGE_ORIGIN,
            "Referer" to "$PAGE_ORIGIN/",
        )
        private val TX_SECRET_RE = Regex("^[a-f0-9]{32}$", RegexOption.IGNORE_CASE)
        private val TX_TIME_RE = Regex("^[a-f0-9]{8,16}$", RegexOption.IGNORE_CASE)
        private const val TOKEN_REFRESH_MS = 30 * 1000L
        private const val TOKEN_HARD_TTL_MS = 2 * 60 * 1000L
        private const val TOKEN_RETRY_MS = 5 * 1000L
        private const val MAX_RESPONSE_SIZE = 512 * 1024
        private const val MAX_SEGMENT_BYTES = 8 * 1024 * 1024
        private const val SEGMENT_CACHE_TTL_MS = 120_000L
        private const val SEGMENT_CACHE_MAX = 40

        val CHANNELS = listOf(
            GzstvChannel("satellite", "ch01", "CH01_lo.m3u8", "贵州卫视", "贵州卫视"),
            GzstvChannel("public", "ch02", "CH02_lo.m3u8", "公共频道", "贵州公共"),
            GzstvChannel("film-arts", "ch03", "CH03_lo.m3u8", "影视文艺频道", "贵州影视文艺"),
            GzstvChannel("life", "ch04", "CH04_lo.m3u8", "大众生活频道", "贵州大众生活"),
            GzstvChannel("eco-rural", "ch05", "CH05_lo.m3u8", "生态·乡村频道", "贵州生态乡村"),
            GzstvChannel("science-health", "ch06", "CH06_lo.m3u8", "科教健康频道", "贵州科教健康"),
            GzstvChannel("economy", "ch09", "CH09_lo.m3u8", "贵州经济频道", "贵州经济"),
            GzstvChannel("mobile", "ch13", "CH13_lo.m3u8", "贵州移动电视", "贵州移动电视"),
        )
        val TV_CHANNELS = CHANNELS.map { TvChannel("gzstv", it.ref, it.name, "贵州广电") }
        private val CHANNEL_BY_REF = CHANNELS.associateBy { it.ref }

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
                !u.path.startsWith(MEDIA_PATH_PREFIX) ||
                !u.ref.isNullOrEmpty()
            ) {
                throw ApiError(403, "贵州广电返回了非官方媒体地址")
            }
            return u.toString()
        }

        private fun officialHlsUrl(raw: String, expectedStreamName: String = ""): String {
            val url = officialAssetUrl(raw)
            val u = URL(url)
            if (!u.path.lowercase().endsWith(".m3u8")) {
                throw RuntimeException("贵州广电返回的不是 HLS 地址")
            }
            if (expectedStreamName.isNotEmpty() && u.path != "$MEDIA_PATH_PREFIX$expectedStreamName") {
                throw RuntimeException("贵州广电返回的频道与请求不一致")
            }
            val query = u.query.orEmpty().split('&').associate { pair ->
                val idx = pair.indexOf('=')
                if (idx < 0) pair to "" else pair.substring(0, idx) to pair.substring(idx + 1)
            }
            if (!TX_SECRET_RE.matches(query["txSecret"].orEmpty()) ||
                !TX_TIME_RE.matches(query["txTime"].orEmpty())
            ) {
                throw RuntimeException("贵州广电当前没有返回有效直播签名")
            }
            return url
        }

        private fun parseStreamResponse(text: String, channel: GzstvChannel): String {
            val data = try {
                JSONObject(text)
            } catch (e: Exception) {
                throw RuntimeException("贵州广电接口没有返回有效 JSON")
            }
            if (data.optString("title").trim() != channel.rawName ||
                data.optString("stream_url").isEmpty() ||
                data.isNull("stream_url")
            ) {
                throw RuntimeException("贵州广电当前没有返回有效直播地址")
            }
            return officialHlsUrl(data.optString("stream_url"), channel.streamName)
        }

        private fun encodeB64Url(s: String): String =
            HttpUtil.b64UrlEncode(s.toByteArray(Charsets.UTF_8))

        private fun decodeB64Url(s: String): String =
            String(HttpUtil.b64UrlDecode(s), Charsets.UTF_8)

        private fun segUrl(base: String, absolute: String): String =
            "$base/api/gzstv/seg?u=${encodeB64Url(absolute)}&b=${encodeB64Url(base)}"

        private fun requestText(url: String, headers: Map<String, String>): HttpUtil.Response {
            val res = HttpUtil.request(url, "GET", headers, null, 15000, false)
            if (res.status !in 200..299) throw RuntimeException("频道接口 HTTP ${res.status}")
            if (res.body.size > MAX_RESPONSE_SIZE) throw RuntimeException("贵州广电上游响应过大")
            return res
        }

        private fun requestMedia(url: String, maxBytes: Int = MAX_RESPONSE_SIZE): ByteArray {
            val res = HttpUtil.request(url, "GET", MEDIA_HEADERS, null, 15000, false)
            if (res.status !in 200..299) throw RuntimeException("贵州广电直播 HTTP ${res.status}")
            if (res.body.size > maxBytes) throw RuntimeException("贵州广电响应过大")
            return res.body
        }
    }

    override val module: String = "gzstv"

    private data class Signed(
        val url: String = "",
        val refreshAt: Long = 0L,
        val hardExpiresAt: Long = 0L,
        val retryAt: Long = 0L,
    )
    private val tokenCache = ConcurrentHashMap<String, Signed>()
    private val tokenLocks = ConcurrentHashMap<String, Any>()
    private val mediaCache = ConcurrentHashMap<String, Pair<ByteArray, Long>>()

    private fun signedUrl(channel: GzstvChannel): String {
        val now = System.currentTimeMillis()
        val cached = tokenCache[channel.ref]
        if (cached != null &&
            (cached.refreshAt > now || (cached.retryAt > now && cached.hardExpiresAt > now))
        ) {
            return cached.url
        }
        return synchronized(tokenLocks.computeIfAbsent(channel.ref) { Any() }) {
            val current = tokenCache[channel.ref]
            val t = System.currentTimeMillis()
            if (current != null &&
                (current.refreshAt > t || (current.retryAt > t && current.hardExpiresAt > t))
            ) {
                current.url
            } else {
                val endpoint = "$API_ORIGIN/v1/tv/${channel.slug}/?fields=title,stream_url"
                val headers = mapOf(
                    "Accept" to "application/json, text/plain, */*",
                    "Origin" to PAGE_ORIGIN,
                    "Referer" to "$PAGE_ORIGIN/tv/${channel.slug}",
                    "User-Agent" to UA,
                )
                try {
                    val url = parseStreamResponse(requestText(endpoint, headers).text(), channel)
                    tokenCache[channel.ref] = Signed(
                        url,
                        refreshAt = t + TOKEN_REFRESH_MS,
                        hardExpiresAt = t + TOKEN_HARD_TTL_MS,
                        retryAt = 0L,
                    )
                    url
                } catch (e: Exception) {
                    if (current == null || current.hardExpiresAt <= t) throw e
                    tokenCache[channel.ref] = current.copy(retryAt = t + TOKEN_RETRY_MS)
                    current.url
                }
            }
        }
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
        val channel = CHANNEL_BY_REF[params["vodId"].orEmpty()] ?: throw ApiError(403, "贵州频道不存在")
        val url = signedUrl(channel)
        val text = String(requestMedia(url), Charsets.UTF_8)
        if (!text.trimStart().startsWith("#EXTM3U") ||
            (!text.contains("#EXTINF:") && !text.contains("#EXT-X-STREAM-INF:"))
        ) {
            throw RuntimeException("官方没有返回直播媒体清单")
        }
        return PlaylistResult.M3u8(rewritePlaylist(text, url, getBaseUrl(baseUrl)))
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
                throw RuntimeException("官方没有返回直播媒体清单")
            }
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
