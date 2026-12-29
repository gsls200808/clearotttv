package com.clearotttv.tv.provider

import org.json.JSONObject
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

data class ChengduChannel(
    val id: String,
    val cat: Int,
    val code: Int,
    val name: String,
    val main: Boolean,
    val streamKeys: List<String>,
)

/** 看度官网「电视直播」(4845) 与「区县直播」(4844) 共 24 路，对应 NestJS src/chengdu/chengdu.service.ts */
class ChengduProvider : TvProvider {

    companion object {
        private val ROWS = listOf(
            Triple("cdtv1", 4845 to 563, "成都新闻综合"),
            Triple("cdtv2", 4845 to 562, "成都经济资讯"),
            Triple("cdtv3", 4845 to 561, "成都都市生活"),
            Triple("cdtv4", 4845 to 560, "成都影视文艺"),
            Triple("cdtv5", 4845 to 559, "成都公共"),
            Triple("cdtv6", 4845 to 558, "成都少儿"),
            Triple("cdrcxf", 4845 to 592, "成都蓉城先锋"),
            Triple("jy", 4844 to 578, "简阳新闻综合"),
            Triple("pz", 4844 to 576, "彭州电视台"),
            Triple("qbj", 4844 to 584, "青白江电视台"),
            Triple("pj", 4844 to 571, "蒲江电视台"),
            Triple("dy", 4844 to 572, "大邑综合"),
            Triple("jt", 4844 to 573, "金堂电视台"),
            Triple("ql", 4844 to 575, "邛崃综合"),
            Triple("pd", 4844 to 580, "郫都新闻综合"),
            Triple("sl", 4844 to 581, "双流综合"),
            Triple("wj", 4844 to 582, "温江电视台"),
            Triple("xd", 4844 to 583, "新都电视台"),
            Triple("ch", 4844 to 586, "成华有线电视"),
            Triple("wh", 4844 to 587, "武侯电视台"),
            Triple("jn", 4844 to 588, "金牛电视台"),
            Triple("qy", 4844 to 589, "青羊电视台"),
            Triple("jj", 4844 to 590, "锦江电视"),
            Triple("gx", 4844 to 591, "成都高新电视台"),
        )
        private val DISTRICT_STREAMS = mapOf(
            "jy" to "jianyang", "pz" to "pengzhou", "qbj" to "qingbaijiang", "pj" to "pujiang",
            "dy" to "dayi", "jt" to "jintang", "ql" to "qionglai", "pd" to "pidu", "sl" to "shuangliu",
            "wj" to "wenjiang", "xd" to "xindu", "ch" to "chenghua", "wh" to "wuhou",
            "jn" to "jntv", "qy" to "qingyang", "jj" to "jinjiang", "gx" to "gaoxin",
        )

        val CHANNELS: List<ChengduChannel> = ROWS.map { (id, catCode, name) ->
            val main = id !in DISTRICT_STREAMS
            val base = if (id == "cdrcxf") "dangjiao" else id
            val keys = if (main) listOf(base, "${base}high") else listOf(DISTRICT_STREAMS.getValue(id))
            ChengduChannel(id, catCode.first, catCode.second, name, main, keys)
        }

        val TV_CHANNELS = CHANNELS.map { TvChannel("chengdu", it.id, it.name, "成都广电") }

        private val CHANNEL_BY_ID = CHANNELS.associateBy { it.id }
        private const val API_BASE = "https://rmtapi.cditv.cn/show/"
        private const val MAX_TEXT_BYTES = 512 * 1024
        private const val MAX_SEGMENT_BYTES = 8 * 1024 * 1024
        private val OFFICIAL_HOST_RE = Regex("(^|\\.)cditv\\.cn$", RegexOption.IGNORE_CASE)
        private val CDN_HOST_RE = Regex("^[a-z0-9-]+\\.100ycdn\\.com$", RegexOption.IGNORE_CASE)
        private val SIGNED_TTL_MS = 20_000L
        private val STALE_GRACE_MS = 60_000L
        private val SEGMENT_CACHE_TTL_MS = 120_000L
        private val SEGMENT_CACHE_MAX = 40

        private fun pathKeys(pathname: String): List<String> {
            val parts = pathname.split('/')
            if (parts.size < 3) return emptyList()
            return parts.subList(1, parts.size - 1)
                .map { it.substringBefore('.').lowercase() }
                .filter { it.isNotEmpty() && it != "live" }
        }

        private fun officialPlayUrl(raw: String, channel: ChengduChannel): String {
            val u = try {
                URL(raw.trim())
            } catch (e: Exception) {
                throw RuntimeException("官方播放地址无效")
            }
            val keys = pathKeys(u.path)
            if (u.protocol != "https" && u.protocol != "http" ||
                !u.userInfo.isNullOrEmpty() ||
                u.port != -1 ||
                !u.ref.isNullOrEmpty() ||
                !OFFICIAL_HOST_RE.containsMatchIn(u.host) ||
                !u.path.lowercase().endsWith(".m3u8") ||
                keys.isEmpty() ||
                keys.any { it !in channel.streamKeys } ||
                !u.query.orEmpty().contains("wsSecret=") ||
                !u.query.orEmpty().contains("wsTime=")
            ) {
                throw RuntimeException("官方播放地址不符合频道配置")
            }
            val query = u.query.orEmpty().split('&').associate { pair ->
                val idx = pair.indexOf('=')
                if (idx < 0) pair to "" else pair.substring(0, idx) to pair.substring(idx + 1)
            }
            if (query["wsSecret"].isNullOrEmpty() || query["wsTime"].isNullOrEmpty()) {
                throw RuntimeException("官方播放地址不符合频道配置")
            }
            val fixed = if (channel.main && u.protocol == "http") {
                URL("https://${u.host}${u.path}?${u.query}")
            } else {
                u
            }
            return fixed.toString()
        }

        /** 全代理登记每条子清单、AES 密钥和分片前执行，避免清单注入任意回源 */
        private fun officialAssetUrl(raw: String, channel: ChengduChannel): String {
            val u = try {
                URL(raw.trim())
            } catch (e: Exception) {
                throw ApiError(403, "invalid url")
            }
            if (u.protocol != "https" && u.protocol != "http" ||
                !u.userInfo.isNullOrEmpty() ||
                u.port != -1 ||
                !u.ref.isNullOrEmpty()
            ) {
                throw ApiError(403, "成都广电返回了非官方媒体地址")
            }
            val official = OFFICIAL_HOST_RE.containsMatchIn(u.host)
            val dispatched = CDN_HOST_RE.matches(u.host)
            if ((official || dispatched) && pathKeys(u.path).any { it in channel.streamKeys }) {
                return u.toString()
            }
            throw ApiError(403, "成都广电返回了非官方媒体地址")
        }

        private fun playUrlFromPayload(payload: JSONObject, channel: ChengduChannel): String {
            if (!payload.optBoolean("state") || payload.optInt("result") != 1 ||
                payload.optInt("code") != 0 || payload.isNull("data")
            ) {
                throw RuntimeException("官方接口当前没有可用频道数据")
            }
            val data = payload.optJSONObject("data") ?: throw RuntimeException("官方接口当前没有可用频道数据")
            val candidates = LinkedHashSet<String>()
            if (channel.main) {
                data.optString("ios_HDlive_url").takeIf { it.isNotBlank() }?.let { candidates.add(it) }
                data.optString("android_HDlive_url").takeIf { it.isNotBlank() }?.let { candidates.add(it) }
            }
            data.optString("android_url").takeIf { it.isNotBlank() }?.let { candidates.add(it) }
            data.optString("ios_url").takeIf { it.isNotBlank() }?.let { candidates.add(it) }
            var lastError: Exception = RuntimeException("官方接口当前没有直播地址")
            for (raw in candidates) {
                try {
                    return officialPlayUrl(raw, channel)
                } catch (e: Exception) {
                    lastError = e
                }
            }
            throw lastError
        }

        private fun encodeB64Url(s: String): String =
            HttpUtil.b64UrlEncode(s.toByteArray(Charsets.UTF_8))

        private fun decodeB64Url(s: String): String =
            String(HttpUtil.b64UrlDecode(s), Charsets.UTF_8)

        private fun segUrl(base: String, absolute: String, vodId: String): String =
            "$base/api/chengdu/seg?u=${encodeB64Url(absolute)}&vodId=$vodId&b=${encodeB64Url(base)}"

        private fun upstreamGet(
            url: String,
            maxBytes: Int = MAX_TEXT_BYTES,
            validateRedirect: ((String) -> String)? = null,
            redirects: Int = 0,
        ): HttpUtil.Response {
            val res = HttpUtil.request(url, "GET", emptyMap(), null, 15000, false)
            if (res.status in listOf(301, 302, 303, 307, 308) && redirects < 3 && validateRedirect != null) {
                val location = res.header("Location") ?: throw RuntimeException("官方重定向缺少地址")
                return upstreamGet(
                    validateRedirect(HttpUtil.resolveUrl(url, location)),
                    maxBytes, validateRedirect, redirects + 1,
                )
            }
            if (res.status !in 200..299) throw RuntimeException("官方入口 HTTP ${res.status}")
            if (res.body.size > maxBytes) throw RuntimeException("官方响应过大")
            return res
        }
    }

    override val module: String = "chengdu"

    private data class Signed(val url: String = "", val exp: Long = 0L)
    private val signedCache = ConcurrentHashMap<String, Signed>()
    private val signedLocks = ConcurrentHashMap<String, Any>()
    private val segmentCache = ConcurrentHashMap<String, Pair<ByteArray, Long>>()

    private fun resolveManifestUrl(channel: ChengduChannel): String {
        val now = System.currentTimeMillis()
        signedCache[channel.id]?.takeIf { it.exp > now }?.let { return it.url }
        return synchronized(signedLocks.computeIfAbsent(channel.id) { Any() }) {
            val current = signedCache[channel.id]
            if (current != null && current.exp > System.currentTimeMillis()) {
                current.url
            } else {
                val url = try {
                    val res = upstreamGet("${API_BASE}${channel.cat}-${channel.code}.html")
                    val payload = try {
                        JSONObject(res.text())
                    } catch (e: Exception) {
                        throw RuntimeException("官方接口没有返回有效 JSON")
                    }
                    playUrlFromPayload(payload, channel)
                } catch (e: Exception) {
                    if (current != null && current.url.isNotEmpty() &&
                        current.exp > System.currentTimeMillis() - STALE_GRACE_MS
                    ) {
                        return@synchronized current.url
                    }
                    throw e
                }
                signedCache[channel.id] = Signed(url, System.currentTimeMillis() + SIGNED_TTL_MS)
                url
            }
        }
    }

    private fun getBaseUrl(baseUrl: String): String = baseUrl.trimEnd('/')

    private fun rewritePlaylist(text: String, baseUrl: String, base: String, channel: ChengduChannel): String {
        return text.split(Regex("\r?\n")).joinToString("\n") { line ->
            val t = line.trim()
            if (t.isEmpty()) return@joinToString line
            if (t.startsWith("#")) {
                line.replace(Regex("URI=\"([^\"]+)\"")) { m ->
                    val uri = m.groupValues[1]
                    if (uri.startsWith("data:", ignoreCase = true)) return@replace m.value
                    try {
                        val abs = officialAssetUrl(HttpUtil.resolveUrl(baseUrl, uri), channel)
                        "URI=\"${segUrl(base, abs, channel.id)}\""
                    } catch (e: Exception) {
                        m.value
                    }
                }
            } else {
                try {
                    val abs = officialAssetUrl(HttpUtil.resolveUrl(baseUrl, t), channel)
                    segUrl(base, abs, channel.id)
                } catch (e: Exception) {
                    line
                }
            }
        }
    }

    override fun getPlaylist(baseUrl: String, params: Map<String, String>): PlaylistResult {
        val channel = CHANNEL_BY_ID[params["vodId"].orEmpty()] ?: throw ApiError(403, "成都频道不存在")
        val url = resolveManifestUrl(channel)
        val text = upstreamGet(url, validateRedirect = { officialAssetUrl(it, channel) }).text()
        if (!text.trimStart().startsWith("#EXTM3U") ||
            (!text.contains("#EXTINF:") && !text.contains("#EXT-X-STREAM-INF:"))
        ) {
            throw RuntimeException("官方没有返回直播媒体清单")
        }
        return PlaylistResult.M3u8(rewritePlaylist(text, url, getBaseUrl(baseUrl), channel))
    }

    override fun getSegment(params: Map<String, String>, range: String?): SegmentResult {
        val encoded = params["u"] ?: throw ApiError(403, "missing url")
        val channel = CHANNEL_BY_ID[params["vodId"].orEmpty()] ?: throw ApiError(403, "成都频道不存在")
        val url = officialAssetUrl(decodeB64Url(encoded), channel)
        val isManifest = URL(url).path.lowercase().endsWith(".m3u8")
        if (!isManifest) {
            val now = System.currentTimeMillis()
            segmentCache[url]?.let { if (it.second > now) return SegmentResult(200, it.first) }
        }
        val body = upstreamGet(url, MAX_SEGMENT_BYTES, validateRedirect = { officialAssetUrl(it, channel) }).body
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
            val rewritten = if (base.isNotEmpty()) rewritePlaylist(text, url, base, channel) else text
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
