package com.clearotttv.tv.provider

import org.json.JSONObject
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

data class ChongqingRow(val id: String, val name: String, val rawUrl: String)

/** 重庆广电「重庆手机台」，对应 NestJS src/chongqing/chongqing.service.ts */
class ChongqingProvider : TvProvider {

    companion object {
        val CHANNELS = listOf(TvChannel("chongqing", "6", "CQTV新闻", "重庆广电"))

        private const val CHONGQING_PAGE = "https://sj.cbg.cn/wap/list/4918/1.html"
        private const val CHONGQING_LIST_API = "https://rmtapi.cbg.cn/list/4918/1.html?pagesize=100"
        private const val CHONGQING_RESOLVE_API = "https://web.cbg.cn/live/getLiveUrl"
        private const val UA =
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
        private val DEFAULT_HEADERS = mapOf(
            "User-Agent" to UA,
            "Accept" to "application/json, text/plain, */*",
            "Referer" to CHONGQING_PAGE,
        )
        private val MEDIA_HOST_RE = Regex("^sjlivecdn[a-z0-9]*\\.cbg\\.cn$", RegexOption.IGNORE_CASE)
        private val ID_RE = Regex("^\\d{1,10}$")
        private const val CATALOG_TTL_MS = 5 * 60 * 1000L
        private const val SIGNED_REFRESH_MS = 45 * 1000L
        private const val SIGNED_HARD_TTL_MS = 5 * 60 * 1000L
        private const val RETRY_MS = 10 * 1000L
        private const val MAX_RESPONSE_SIZE = 2 * 1024 * 1024
        private const val SEGMENT_CACHE_TTL_MS = 120_000L
        private const val SEGMENT_CACHE_MAX = 40

        fun officialAssetUrl(raw: String): String {
            val u = try {
                URL(raw.trim())
            } catch (e: Exception) {
                throw ApiError(403, "invalid url")
            }
            if (u.protocol != "https" ||
                !u.userInfo.isNullOrEmpty() ||
                (u.port != -1 && u.port != 443) ||
                !MEDIA_HOST_RE.matches(u.host)
            ) {
                throw ApiError(403, "重庆广电接口返回了非官方媒体地址")
            }
            return u.toString()
        }

        fun officialHlsUrl(raw: String): String {
            val url = officialAssetUrl(raw)
            if (!URL(url).path.lowercase().endsWith(".m3u8")) {
                throw ApiError(403, "重庆广电接口返回的不是 HLS 地址")
            }
            return url
        }

        private fun parseChannelList(payload: JSONObject): List<ChongqingRow> {
            if (payload.optInt("code") != 0) throw RuntimeException("重庆频道列表接口返回异常")
            val lists = payload.optJSONObject("data")?.optJSONArray("lists")
                ?: throw RuntimeException("重庆频道列表接口返回异常")
            val found = LinkedHashMap<String, ChongqingRow>()
            for (i in 0 until lists.length()) {
                val item = lists.optJSONObject(i) ?: continue
                if (item.optString("tvorfm") != "tv") continue
                val id = item.optString("id").trim()
                val name = item.optString("title").replace(Regex("\\s+"), " ").trim()
                if (!ID_RE.matches(id) || name.isEmpty() || found.containsKey(id)) continue
                val raw = listOf(
                    item.optString("ios_HDlive_url"),
                    item.optString("android_HDlive_url"),
                    item.optString("ios_url"),
                    item.optString("android_url"),
                ).firstOrNull { it.isNotBlank() } ?: continue
                found[id] = ChongqingRow(id, name, officialHlsUrl(raw))
            }
            return found.values.toList()
        }

        private fun encodeB64Url(s: String): String =
            HttpUtil.b64UrlEncode(s.toByteArray(Charsets.UTF_8))

        private fun decodeB64Url(s: String): String =
            String(HttpUtil.b64UrlDecode(s), Charsets.UTF_8)

        private fun segUrl(base: String, absolute: String): String =
            "$base/api/chongqing/seg?u=${encodeB64Url(absolute)}&b=${encodeB64Url(base)}"

        /** 手动跟随最多 3 次重定向，保留防盗链请求头 */
        private fun requestJson(url: String, redirects: Int = 0): JSONObject {
            val res = HttpUtil.request(
                url,
                "GET",
                DEFAULT_HEADERS,
                null,
                15000,
                false,
            )
            if (res.status in listOf(301, 302, 303, 307, 308) && redirects < 3) {
                val location = res.header("Location") ?: throw RuntimeException("重庆广电接口重定向缺少地址")
                return requestJson(HttpUtil.resolveUrl(url, location), redirects + 1)
            }
            if (res.status !in 200..299) throw RuntimeException("重庆广电接口 HTTP ${res.status}")
            if (res.body.size > MAX_RESPONSE_SIZE) throw RuntimeException("重庆广电接口响应过大")
            return try {
                JSONObject(res.text())
            } catch (e: Exception) {
                throw RuntimeException("重庆广电接口没有返回有效 JSON")
            }
        }

        private fun upstreamGet(url: String, redirects: Int = 0): HttpUtil.Response {
            val res = HttpUtil.request(url, "GET", DEFAULT_HEADERS, null, 15000, false)
            if (res.status in listOf(301, 302, 303, 307, 308) && redirects < 3) {
                val location = res.header("Location") ?: throw RuntimeException("重庆广电直播重定向缺少地址")
                return upstreamGet(officialAssetUrl(HttpUtil.resolveUrl(url, location)), redirects + 1)
            }
            if (res.status !in 200..299) throw RuntimeException("重庆广电直播 HTTP ${res.status}")
            if (res.body.size > MAX_RESPONSE_SIZE) throw RuntimeException("重庆广电响应过大")
            return res
        }
    }

    override val module: String = "chongqing"

    @Volatile
    private var catalogCache: Pair<List<ChongqingRow>, Long>? = null
    private val catalogLock = Any()
    private data class Signed(
        val url: String = "",
        val refreshAt: Long = 0L,
        val hardExpiresAt: Long = 0L,
        val retryAt: Long = 0L,
    )
    private val signedCache = ConcurrentHashMap<String, Signed>()
    private val signedLocks = ConcurrentHashMap<String, Any>()
    private val segmentCache = ConcurrentHashMap<String, Pair<ByteArray, Long>>()

    private fun channelList(): List<ChongqingRow> {
        catalogCache?.let { if (it.second > System.currentTimeMillis()) return it.first }
        return synchronized(catalogLock) {
            catalogCache?.let { if (it.second > System.currentTimeMillis()) return@synchronized it.first }
            val rows = parseChannelList(requestJson(CHONGQING_LIST_API))
            if (rows.isEmpty()) throw RuntimeException("官网当前没有公开电视直播")
            catalogCache = rows to (System.currentTimeMillis() + CATALOG_TTL_MS)
            rows
        }
    }

    private fun signedUrl(row: ChongqingRow): String {
        val now = System.currentTimeMillis()
        val cached = signedCache[row.id]
        if (cached != null &&
            (cached.refreshAt > now || (cached.retryAt > now && cached.hardExpiresAt > now))
        ) {
            return cached.url
        }
        return synchronized(signedLocks.computeIfAbsent(row.id) { Any() }) {
            val current = signedCache[row.id]
            val t = System.currentTimeMillis()
            if (current != null &&
                (current.refreshAt > t || (current.retryAt > t && current.hardExpiresAt > t))
            ) {
                current.url
            } else {
                val endpoint = "$CHONGQING_RESOLVE_API?url=${HttpUtil.encodeURIComponent(row.rawUrl)}"
                try {
                    val payload = requestJson(endpoint)
                    if (payload.optInt("code") != 0 || payload.optJSONObject("data") == null ||
                        payload.optJSONObject("data")?.optString("url").isNullOrEmpty()
                    ) {
                        throw RuntimeException(payload.optString("message").ifBlank { "重庆播放地址解析接口返回异常" })
                    }
                    val url = officialHlsUrl(payload.optJSONObject("data")!!.optString("url"))
                    signedCache[row.id] = Signed(
                        url,
                        refreshAt = t + SIGNED_REFRESH_MS,
                        hardExpiresAt = t + SIGNED_HARD_TTL_MS,
                        retryAt = 0L,
                    )
                    url
                } catch (e: Exception) {
                    if (current == null || current.hardExpiresAt <= t) throw e
                    signedCache[row.id] = current.copy(retryAt = t + RETRY_MS)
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

    private fun resolveManifestUrl(vodId: String): String {
        if (!ID_RE.matches(vodId)) throw ApiError(403, "重庆频道不存在")
        val row = channelList().firstOrNull { it.id == vodId }
            ?: throw ApiError(403, "重庆频道 $vodId 当前不在官网公开列表中")
        return signedUrl(row)
    }

    override fun getPlaylist(baseUrl: String, params: Map<String, String>): PlaylistResult {
        val url = resolveManifestUrl(params["vodId"].orEmpty())
        val text = upstreamGet(url).text()
        if (!text.trimStart().startsWith("#EXTM3U") || !text.contains("#EXTINF:")) {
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
            segmentCache[url]?.let { if (it.second > now) return SegmentResult(200, it.first) }
        }
        val body = upstreamGet(url).body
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
        segmentCache[url] = body to (System.currentTimeMillis() + SEGMENT_CACHE_TTL_MS)
        if (segmentCache.size > SEGMENT_CACHE_MAX) {
            val now = System.currentTimeMillis()
            val it = segmentCache.entries.iterator()
            while (it.hasNext()) {
                if (it.next().value.second <= now) it.remove()
            }
            while (segmentCache.size > SEGMENT_CACHE_MAX) {
                val oldest = segmentCache.entries.iterator()
                if (!oldest.hasNext()) break
                oldest.next()
                oldest.remove()
            }
        }
        return SegmentResult(200, body)
    }
}
