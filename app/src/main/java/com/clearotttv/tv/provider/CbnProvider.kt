package com.clearotttv.tv.provider

import org.json.JSONObject
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/** 中国广电（com.ai.obc.cbn.app），对应 NestJS src/cbn/cbn.service.ts */
class CbnProvider : TvProvider {
    companion object {
        // 免登录即可鉴权的频道 [vodId, resourceStreamId, 名称]
        val ANON_CHANNELS = listOf(
            Triple("cwjd", "30167", "重温经典"),
        )

        // 需要登录态凭据（uId + token）才能鉴权的“看电视”频道
        val AUTH_CHANNELS = listOf(
            Triple("30013", "30013", "CCTV-13新闻"),
            Triple("30117", "30117", "CGTN"),
            Triple("30024", "30024", "北京卫视"),
            Triple("30027", "30027", "天津卫视"),
            Triple("30035", "30035", "河北卫视"),
            Triple("30044", "30044", "山西卫视"),
            Triple("30045", "30045", "内蒙古卫视"),
            Triple("30033", "30033", "辽宁卫视"),
            Triple("30037", "30037", "吉林卫视"),
            Triple("30032", "30032", "黑龙江卫视"),
            Triple("30023", "30023", "东方卫视"),
            Triple("30021", "30021", "江苏卫视"),
            Triple("30022", "30022", "浙江卫视"),
            Triple("30030", "30030", "安徽卫视"),
            Triple("30038", "30038", "东南卫视"),
            Triple("30036", "30036", "江西卫视"),
            Triple("30028", "30028", "山东卫视"),
            Triple("30041", "30041", "河南卫视"),
            Triple("30029", "30029", "湖北卫视"),
            Triple("30000", "30000", "湖南卫视"),
            Triple("30025", "30025", "广东卫视"),
            Triple("30040", "30040", "广西卫视"),
            Triple("30048", "30048", "海南卫视"),
            Triple("30031", "30031", "重庆卫视"),
            Triple("30034", "30034", "四川卫视"),
            Triple("30039", "30039", "贵州卫视"),
            Triple("30047", "30047", "云南卫视"),
            Triple("30049", "30049", "西藏卫视"),
            Triple("30050", "30050", "陕西卫视"),
            Triple("30042", "30042", "甘肃卫视"),
            Triple("30043", "30043", "青海卫视"),
            Triple("30046", "30046", "宁夏卫视"),
            Triple("30051", "30051", "新疆卫视"),
            Triple("30121", "30121", "兵团卫视"),
            Triple("30026", "30026", "深圳卫视"),
            Triple("30123", "30123", "厦门卫视"),
        )

        private val ALL_CHANNELS = ANON_CHANNELS + AUTH_CHANNELS

        /** 未配置中国广电凭据时仅提供免登录频道，配置后解锁全部 CCTV/卫视 */
        val CHANNELS: List<TvChannel>
            get() {
                val source = if (CredentialStore.cbnCredentials().configured) ALL_CHANNELS else ANON_CHANNELS
                return source.map { TvChannel("cbn", it.first, it.third, "中国广电") }
            }

        private val ALLOWED_SEGMENT_HOSTS = listOf("5gtv.com.cn")
        private const val APP_UA = CbnAuth.APP_UA
        private const val SEGMENT_CACHE_TTL_MS = 120 * 1000L
        private const val SEGMENT_CACHE_MAX = 40
        private const val MAX_PLAYLIST_BYTES = 512 * 1024
        private val URI_ATTR_RE = Regex("URI=\"([^\"]+)\"")
    }

    override val module: String = "cbn"

    private data class CacheEntry(val buf: ByteArray, val exp: Long)

    private val segmentCache = ConcurrentHashMap<String, CacheEntry>()

    private fun resolveResId(vodId: String?): String {
        val key = (if (vodId.isNullOrEmpty()) "cwjd" else vodId).trim()
        ALL_CHANNELS.firstOrNull { it.first == key || it.second == key }?.let { return it.second }
        if (Regex("^\\d+$").matches(key)) return key
        throw ApiError(403, "channel not supported")
    }

    private fun appHeaders(pathAndQuery: String): Map<String, String> {
        val credentials = CredentialStore.cbnCredentials()
        val configured = credentials.configured
        return CbnAuth.appHeaders(
            pathAndQuery,
            uid = if (configured) credentials.uid else "",
            token = if (configured) credentials.token else "",
            isGd = if (configured) "1" else ""
        )
    }

    private fun parseJson(body: ByteArray, stage: String): JSONObject =
        try {
            JSONObject(String(body, Charsets.UTF_8))
        } catch (e: Exception) {
            throw RuntimeException("upstream $stage invalid json")
        }

    private fun getFinalPlayUrl(resId: String): String {
        val body = JSONObject().apply {
            put("resId", resId)
            put("resourceStreamId", resId)
        }.toString().toByteArray(Charsets.UTF_8)
        val authRes = HttpUtil.request(CbnAuth.AUTH_API, "POST", appHeaders(CbnAuth.AUTH_PATH), body, 15000)
        if (authRes.status !in 200..299) throw RuntimeException("upstream auth ${authRes.status}")
        val auth = parseJson(authRes.body, "auth")
        val authUrl = auth.optJSONObject("data")?.optString("url").orEmpty()
        if (auth.opt("code")?.toString() != "0" || authUrl.isEmpty()) {
            val reason = auth.optString("tip").ifEmpty { auth.optString("msg") }
                .ifEmpty { auth.opt("code")?.toString() ?: "empty url" }
            throw RuntimeException("upstream auth failed: $reason")
        }

        val dispatchedUrl = "$authUrl${if (authUrl.contains('?')) "&" else "?"}t=1&v=234"
        val dispatched = URL(dispatchedUrl)
        val signPath = dispatched.path + if (dispatched.query != null) "?${dispatched.query}" else ""
        val dispatchRes = HttpUtil.get(dispatchedUrl, appHeaders(signPath), 15000)
        if (dispatchRes.status !in 200..299) {
            throw RuntimeException("upstream dispatch ${dispatchRes.status}")
        }
        val dispatch = parseJson(dispatchRes.body, "dispatch")
        val finalUrl = dispatch.optJSONObject("data")?.optString("url").orEmpty()
        if (dispatch.opt("code")?.toString() != "0" || finalUrl.isEmpty()) {
            val reason = dispatch.optString("message")
                .ifEmpty { dispatch.opt("code")?.toString() ?: "empty url" }
            throw RuntimeException("upstream dispatch failed: $reason")
        }
        return finalUrl
    }

    override fun getPlaylist(baseUrl: String, params: Map<String, String>): PlaylistResult {
        val resId = resolveResId(params["vodId"])
        val finalUrl = getFinalPlayUrl(resId)
        val res = HttpUtil.get(
            finalUrl,
            mapOf("User-Agent" to APP_UA, "Accept" to "*/*"),
            15000,
        )
        if (res.status !in 200..299) throw RuntimeException("upstream playlist ${res.status}")
        if (res.body.size > MAX_PLAYLIST_BYTES) throw RuntimeException("upstream playlist too large")
        val text = res.text()
        if (!text.trimStart().startsWith("#EXTM3U")) throw RuntimeException("upstream playlist invalid")

        val origin = res.finalUrl.ifEmpty { finalUrl }
        val out = text.split(Regex("\\r?\\n")).joinToString("\n") { line ->
            val t = line.trim()
            when {
                t.isEmpty() -> line
                t.startsWith("#") -> line.replace(URI_ATTR_RE) { m ->
                    val uri = m.groupValues[1]
                    if (uri.startsWith("data:", ignoreCase = true)) {
                        m.value
                    } else {
                        "URI=\"$baseUrl/api/cbn/seg?u=${HttpUtil.b64UrlEncode(HttpUtil.resolveUrl(origin, uri).toByteArray(Charsets.UTF_8))}\""
                    }
                }
                else -> {
                    val abs = HttpUtil.resolveUrl(origin, t)
                    "$baseUrl/api/cbn/seg?u=${HttpUtil.b64UrlEncode(abs.toByteArray(Charsets.UTF_8))}"
                }
            }
        }
        return PlaylistResult.M3u8(out)
    }

    private fun validateSegmentUrl(url: String): URL {
        val u = try {
            URL(url)
        } catch (e: Exception) {
            throw ApiError(403, "invalid url")
        }
        val protocol = u.protocol?.lowercase()
        if (protocol != "https" && protocol != "http") throw ApiError(403, "invalid url")
        val host = u.host?.lowercase() ?: throw ApiError(403, "invalid url")
        if (!ALLOWED_SEGMENT_HOSTS.any { host == it || host.endsWith(".$it") }) {
            throw ApiError(403, "host not allowed")
        }
        return u
    }

    private fun fetchSegment(url: String): ByteArray {
        val now = System.currentTimeMillis()
        segmentCache[url]?.let { if (it.exp > now) return it.buf }

        val res = HttpUtil.get(
            url,
            mapOf("User-Agent" to APP_UA, "Accept" to "*/*"),
            20000,
        )
        if (res.status !in 200..299) throw RuntimeException("upstream segment ${res.status}")
        segmentCache[url] = CacheEntry(res.body, System.currentTimeMillis() + SEGMENT_CACHE_TTL_MS)
        if (segmentCache.size > SEGMENT_CACHE_MAX) {
            val expNow = System.currentTimeMillis()
            for ((k, v) in segmentCache) if (v.exp <= expNow) segmentCache.remove(k, v)
            while (segmentCache.size > SEGMENT_CACHE_MAX) {
                val it = segmentCache.keys.iterator()
                if (!it.hasNext()) break
                val k = it.next()
                segmentCache.remove(k)
            }
        }
        return res.body
    }

    override fun getSegment(params: Map<String, String>, range: String?): SegmentResult {
        val encoded = params["u"]
        if (encoded.isNullOrEmpty()) throw ApiError(403, "missing url")
        val url = try {
            String(HttpUtil.b64UrlDecode(encoded), Charsets.UTF_8)
        } catch (e: Exception) {
            throw ApiError(403, "invalid url")
        }
        validateSegmentUrl(url)
        return SegmentRange.slice(fetchSegment(url), range)
    }
}
