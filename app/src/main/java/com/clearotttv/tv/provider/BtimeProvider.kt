package com.clearotttv.tv.provider

import org.json.JSONArray
import org.json.JSONObject
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/** 北京时间（北京时间 App），对应 NestJS src/btime/btime.service.ts */
class BtimeProvider : TvProvider {
    companion object {
        // [gid, 名称]，gid 同时用作 /video/play 的 id 与 gid
        // 来源：北京时间 App「看电视」与 BRTV 全部频道
        val CHANNEL_SOURCE = listOf(
            "573ib1kp5nk92irinpumbo9krlb" to "北京卫视",
            "54db6gi5vfj8r8q1e6r89imd64s" to "BRTV文艺",
            "53bn9rlalq08lmb8nf8iadoph0b" to "BRTV纪实科教",
            "50mqo8t4n4e8gtarqr3orj9l93v" to "BRTV影视",
            "50e335k9dq488lb7jo44olp71f5" to "BRTV财经",
            "54hv0f3pq079d4oiil2k12dkvsc" to "BRTV体育休闲",
            "50j015rjrei9vmp3h8upblr41jf" to "BRTV i生活",
            "53gpt1ephlp86eor6ahtkg5b2hf" to "BRTV新闻",
            "55skfjq618b9kcq9tfjr5qllb7r" to "卡酷少儿",
        )

        /** 未配置北京时间凭据时不提供任何频道，登录后解锁北京卫视与 BRTV 频道 */
        val CHANNELS: List<TvChannel>
            get() = if (CredentialStore.btimeCredentials().configured) {
                CHANNEL_SOURCE.map {
                    TvChannel("btime", it.first, it.second, "北京时间", region = "北京")
                }
            } else {
                emptyList()
            }

        private const val PLAY_API = "https://app.api.btime.com/video/play"
        private const val APP_UA = "bjtime 130100"
        private const val APP_REFERER = "https://android-app.btime.com"
        private const val SEGMENT_CACHE_TTL_MS = 120_000L
        private const val SEGMENT_CACHE_MAX = 40
        private val REDIRECT_STATUS = setOf(301, 302, 303, 307, 308)
        private val URI_ATTR_RE = Regex("URI=\"([^\"]+)\"")
        private val STREAM_URL_RE = Regex("^https?://", RegexOption.IGNORE_CASE)
        private val HLS_RE = Regex("\\.m3u8(\\?|$)", RegexOption.IGNORE_CASE)

        /** 分片允许的主机：以 btime.com 为根，并补充实际清单中出现的 CDN 主机 */
        private val allowedHosts = ConcurrentHashMap<String, Boolean>().apply { put("btime.com", true) }

        private fun appHeaders(): Map<String, String> = linkedMapOf(
            "User-Agent" to APP_UA,
            "Referer" to APP_REFERER,
            "Accept" to "*/*",
        )
    }

    override val module: String = "btime"

    private data class CacheEntry(val buf: ByteArray, val exp: Long)

    private val segmentCache = ConcurrentHashMap<String, CacheEntry>()

    private fun resolveGid(vodId: String?): String {
        val key = vodId?.trim().orEmpty()
        CHANNEL_SOURCE.firstOrNull { it.first == key }?.let { return it.first }
        throw ApiError(403, "channel not supported")
    }

    private fun parseJson(body: ByteArray, stage: String): JSONObject =
        try {
            JSONObject(String(body, Charsets.UTF_8))
        } catch (e: Exception) {
            throw RuntimeException("upstream $stage invalid json")
        }

    /**
     * 手动跟随重定向：与 NestJS 版一致最多跟随 4 次，
     * 避免 HttpURLConnection 不跟随跨协议跳转导致拿不到最终播放地址。
     */
    private fun httpRequest(url: String, timeoutMs: Int = 15000, redirects: Int = 4): HttpUtil.Response {
        var currentUrl = url
        var remaining = redirects
        while (true) {
            val res = HttpUtil.request(
                currentUrl, "GET", appHeaders(), null, timeoutMs,
                followRedirects = false,
            )
            if (res.status in REDIRECT_STATUS && remaining > 0) {
                val location = res.header("Location")
                if (!location.isNullOrBlank()) {
                    currentUrl = try {
                        URL(URL(currentUrl), location).toString()
                    } catch (e: Exception) {
                        throw RuntimeException("btime invalid redirect")
                    }
                    remaining--
                    continue
                }
            }
            return res.copy(finalUrl = currentUrl)
        }
    }

    private fun getStreamUrl(gid: String): String {
        val credentials = CredentialStore.btimeCredentials()
        if (!credentials.configured) {
            throw ApiError(403, "请先在凭据菜单登录北京时间账号（短信验证码）")
        }
        val params = BtimeAuth.createApiParams(
            linkedMapOf(
                "id" to gid,
                "gid" to gid,
                "type_id" to "",
                "manuscript" to "0",
            ),
            BtimeAuth.Credentials(sid = credentials.sid, token = credentials.token),
        )
        val res = httpRequest("$PLAY_API?${BtimeAuth.encodeQuery(params)}")
        if (res.status !in 200..299) throw RuntimeException("upstream play ${res.status}")
        val json = parseJson(res.body, "play")
        if (json.opt("errno")?.toString() != "0") {
            val reason = textField(json, "errmsg").ifEmpty { textField(json, "errno") }.ifEmpty { "unknown" }
            throw RuntimeException("upstream play failed: $reason")
        }
        val urls = extractStreamUrls(json.opt("data"))
        if (urls.isEmpty()) throw RuntimeException("upstream play empty stream url")
        return urls[0]
    }

    /** 收集 video_stream / video_streams 中的 stream_url，优先 HLS 再按码率从高到低 */
    private fun extractStreamUrls(data: Any?): List<String> {
        val streams = ArrayList<JSONObject>()
        fun visit(node: Any?) {
            when (node) {
                is JSONArray -> for (i in 0 until node.length()) visit(node.opt(i))
                is JSONObject -> {
                    val url = node.opt("stream_url")
                    if (url is String) streams.add(node)
                }
            }
        }
        val root = data as? JSONObject ?: return emptyList()
        visit(root.opt("video_stream"))
        visit(root.opt("video_streams"))
        return streams
            .filter { STREAM_URL_RE.containsMatchIn(it.optString("stream_url").trim()) }
            .sortedWith(
                compareByDescending<JSONObject> {
                    if (HLS_RE.containsMatchIn(it.optString("stream_url"))) 1 else 0
                }.thenByDescending { it.optDouble("stream_rate", 0.0) },
            )
            .map { it.optString("stream_url").trim() }
            .distinct()
    }

    override fun getPlaylist(baseUrl: String, params: Map<String, String>): PlaylistResult {
        val gid = resolveGid(params["vodId"])
        val streamUrl = getStreamUrl(gid)
        val res = httpRequest(streamUrl)
        if (res.status !in 200..299) throw RuntimeException("upstream playlist ${res.status}")
        val text = res.text()
        if (!text.trimStart().startsWith("#EXTM3U")) return PlaylistResult.Redirect(res.finalUrl)

        val origin = res.finalUrl.ifEmpty { streamUrl }
        val out = text.split(Regex("\\r?\\n")).joinToString("\n") { line ->
            val t = line.trim()
            when {
                t.isEmpty() -> line
                t.startsWith("#") -> line.replace(URI_ATTR_RE) { m ->
                    val uri = m.groupValues[1]
                    if (uri.startsWith("data:", ignoreCase = true)) {
                        m.value
                    } else {
                        "URI=\"${segUrl(baseUrl, resolveSegment(origin, uri))}\""
                    }
                }
                else -> segUrl(baseUrl, resolveSegment(origin, t))
            }
        }
        return PlaylistResult.M3u8(out)
    }

    private fun resolveSegment(origin: String, uri: String): String {
        val absolute = HttpUtil.resolveUrl(origin, uri)
        rememberHost(absolute)
        return absolute
    }

    private fun segUrl(baseUrl: String, absolute: String): String {
        val encoded = HttpUtil.b64UrlEncode(absolute.toByteArray(Charsets.UTF_8))
        return "$baseUrl/api/btime/seg?u=$encoded"
    }

    private fun rememberHost(rawUrl: String) {
        try {
            val host = URL(rawUrl).host?.lowercase().orEmpty()
            if (host.isNotEmpty()) allowedHosts.putIfAbsent(host, true)
        } catch (e: Exception) {
            // 清单中的非法地址忽略，后续请求时会被 host 校验拦截
        }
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
        val allowed = allowedHosts.keys.any { host == it || host.endsWith(".$it") }
        if (!allowed) throw ApiError(403, "host not allowed")
        return u
    }

    private fun fetchSegment(url: String): ByteArray {
        val now = System.currentTimeMillis()
        segmentCache[url]?.let { if (it.exp > now) return it.buf }

        val res = httpRequest(url, timeoutMs = 20000)
        if (res.status !in 200..299) throw RuntimeException("upstream segment ${res.status}")
        segmentCache[url] = CacheEntry(res.body, System.currentTimeMillis() + SEGMENT_CACHE_TTL_MS)
        if (segmentCache.size > SEGMENT_CACHE_MAX) {
            val expNow = System.currentTimeMillis()
            for ((k, v) in segmentCache) if (v.exp <= expNow) segmentCache.remove(k, v)
            while (segmentCache.size > SEGMENT_CACHE_MAX) {
                val it = segmentCache.keys.iterator()
                if (!it.hasNext()) break
                segmentCache.remove(it.next())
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

    private fun textField(json: JSONObject, key: String): String {
        if (!json.has(key) || json.isNull(key)) return ""
        return when (val value = json.opt(key)) {
            is String -> value.trim()
            is Number -> value.toString()
            else -> ""
        }
    }
}
