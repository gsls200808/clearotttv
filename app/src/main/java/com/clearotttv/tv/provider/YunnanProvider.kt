package com.clearotttv.tv.provider

import org.json.JSONArray
import org.json.JSONObject
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

data class YunnanChannel(
    val ref: String,
    val name: String,
    val kind: String,
    val webName: String? = null,
    val qicaiRoom: String? = null,
    val room: String? = null,
)

/** 云南广电：云视网省级频道 + 七彩云端地方台，对应 NestJS src/yunnan/yunnan.service.ts */
class YunnanProvider : TvProvider {

    companion object {
        private const val YNTV_PAGE = "https://www.yntv.cn/live.html"
        private const val YNTV_ORIGIN = "https://www.yntv.cn"
        private const val YNTV_PROGRAMME_API = "https://yntv-api.yntv.cn/index/jmd/getRq"
        private const val QICAI_CATALOG_API = "https://cloudxyapi.yntv.cn/api/xy/toc/v1/queryLivePage"
        private const val YNTV_MEDIA_ORIGIN = "https://tvlive.yntv.cn"
        private const val PROVINCIAL_HOST = "tvlive.yntv.cn"
        private const val LOCAL_HOST = "hwapi.yntv.cn"
        private const val PROVINCIAL_BLACKHOLE = "192.0.0.1"
        private const val LOCAL_CATALOG_LABEL = "地方台"
        private const val TV_CATALOG_LABEL = "电视"
        private const val STREAM_REFRESH_MS = 30 * 1000L
        private const val STREAM_RETRY_MS = 5 * 1000L
        private const val STREAM_HARD_TTL_MS = 5 * 60 * 1000L
        private const val CATALOG_REFRESH_MS = 60 * 1000L
        private const val QICAI_STEP_TIMEOUT_MS = 5000
        private const val UA =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36"
        private val ESCAPE_RE = Regex("%2f|%5c", RegexOption.IGNORE_CASE)
        private val ASSET_RE = Regex("\\.(m3u8|ts)$", RegexOption.IGNORE_CASE)
        private val PROVINCIAL_PATH_RE = Regex("^/live/[a-z]{1,32}/[A-Za-z0-9_.-]{1,128}$")
        private val LOCAL_PATH_RE = Regex("^/[A-Za-z0-9]{1,32}/[A-Za-z0-9_.-]{1,128}$")
        private val WEB_NAME_RE = Regex("^[a-z]{1,32}$")
        private val SECRET_RE = Regex("^[a-f0-9]{32}$", RegexOption.IGNORE_CASE)
        private const val MAX_RESPONSE_SIZE = 2 * 1024 * 1024
        private const val MAX_SEGMENT_BYTES = 8 * 1024 * 1024
        private const val SEGMENT_CACHE_TTL_MS = 120_000L
        private const val SEGMENT_CACHE_MAX = 40

        val CHANNELS = listOf(
            YunnanChannel("satellite", "云南卫视", "yntv", webName = "yunnanweishi"),
            YunnanChannel("urban", "云南都市", "yntv", webName = "yunnandushi", qicaiRoom = "677b92b1e4b043c7c6a7171b"),
            YunnanChannel("travel", "云南康旅", "yntv", webName = "yunnangonggong", qicaiRoom = "677b91e5e4b095eadd68df91"),
            YunnanChannel("lancang", "澜湄国际", "yntv", webName = "yunnanguoji"),
            YunnanChannel("lincang", "临沧综合", "qicai", room = "临沧综合"),
            YunnanChannel("nujiang", "怒江综合", "qicai", room = "怒江综合"),
            YunnanChannel("zhaotong", "昭通综合", "qicai", room = "昭通综合"),
        )
        val TV_CHANNELS = CHANNELS.map { TvChannel("yunnan", it.ref, it.name, "云南广电") }
        private val CHANNEL_BY_REF = CHANNELS.associateBy { it.ref }

        /** 全代理登记清单与分片前统一校验：两家媒体主机各自的目录，其余一律拒绝 */
        fun officialAssetUrl(raw: String): String {
            val u = try {
                URL(raw.trim())
            } catch (e: Exception) {
                throw ApiError(403, "云南广电返回了无效媒体地址")
            }
            if (u.host == PROVINCIAL_BLACKHOLE) {
                throw RuntimeException("云南台官网线路拒绝了这台服务器所在的网络（被转去空地址 $PROVINCIAL_BLACKHOLE）")
            }
            val ok = u.protocol == "https" &&
                u.userInfo.isNullOrEmpty() &&
                (u.port == -1 || u.port == 443) &&
                u.ref.isNullOrEmpty() &&
                !ESCAPE_RE.containsMatchIn(u.path) &&
                ASSET_RE.containsMatchIn(u.path) &&
                (u.host == PROVINCIAL_HOST && PROVINCIAL_PATH_RE.matches(u.path) ||
                    u.host == LOCAL_HOST && LOCAL_PATH_RE.matches(u.path))
            if (!ok) throw ApiError(403, "云南广电返回了非官方媒体地址")
            return u.toString()
        }

        /** 省级 CDN 缺 Referer 会把连接晾着；地方那条不需要，也不该把云视网来源头发过去 */
        private fun upstreamHeadersFor(raw: String): Map<String, String> =
            if (URL(officialAssetUrl(raw)).host == PROVINCIAL_HOST) {
                mapOf(
                    "Referer" to YNTV_PAGE,
                    "Origin" to YNTV_ORIGIN,
                    "User-Agent" to UA,
                )
            } else {
                mapOf("User-Agent" to UA)
            }

        private fun parseProgrammeResponse(text: String, channel: YunnanChannel): String {
            val payload = try {
                JSONObject(text)
            } catch (e: Exception) {
                throw RuntimeException("云南广电节目接口没有返回有效 JSON")
            }
            val path = payload.optString("url")
            val web = channel.webName.orEmpty()
            val pathRe = Regex("^/live/$web/chunks_dvr_range-\\d{1,12}-\\d{1,6}\\.m3u8$")
            if (!pathRe.matches(path)) {
                throw RuntimeException("云视网${channel.name}没有返回当前节目直播路径")
            }
            if (!SECRET_RE.matches(payload.optString("string"))) {
                throw RuntimeException("云视网${channel.name}没有返回有效播放签名")
            }
            val time = payload.opt("time")?.toString()?.toDoubleOrNull() ?: 0.0
            if (time.isNaN() || time.isInfinite() || time <= 0) {
                throw RuntimeException("云视网${channel.name}没有返回有效签名时间")
            }
            return officialAssetUrl(
                "$YNTV_MEDIA_ORIGIN$path?wsSecret=${payload.optString("string")}&wsTime=${time.toLong()}",
            )
        }

        private fun catalogResults(text: String): JSONArray {
            val payload = try {
                JSONObject(text)
            } catch (e: Exception) {
                throw RuntimeException("云南广电目录没有返回有效 JSON")
            }
            val results = payload.optJSONObject("data")?.optJSONArray("results")
            if (payload.optInt("code") != 0 || results == null) {
                throw RuntimeException(payload.optString("message").ifBlank { "七彩云端目录格式异常" })
            }
            return results
        }

        private fun liveStreamOf(room: JSONObject?, channel: YunnanChannel): String {
            val lives = room?.optJSONArray("lives") ?: JSONArray()
            val visible = ArrayList<JSONObject>()
            for (i in 0 until lives.length()) {
                val item = lives.optJSONObject(i) ?: continue
                if (item.isNull("isShow") || item.optBoolean("isShow")) visible.add(item)
            }
            val live = visible.firstOrNull {
                it.optString("cameraPositionStatus") == "live" && it.optString("stream").isNotBlank()
            } ?: visible.firstOrNull { it.optString("stream").isNotBlank() }
            if (live == null) throw RuntimeException("${channel.name}当前没有在线机位")
            return officialAssetUrl(live.optString("stream"))
        }

        private fun parseCatalogResponse(text: String, channel: YunnanChannel): String {
            val results = catalogResults(text)
            for (i in 0 until results.length()) {
                val room = results.optJSONObject(i) ?: continue
                if (room.optString("roomName") == channel.room && room.optString("liveStatus") == "live") {
                    return liveStreamOf(room, channel)
                }
            }
            throw RuntimeException("七彩云端地方台目录没有${channel.name}")
        }

        private fun parseTvRoomResponse(text: String, channel: YunnanChannel): String {
            val results = catalogResults(text)
            for (i in 0 until results.length()) {
                val room = results.optJSONObject(i) ?: continue
                if (room.optString("liveRoomId") == channel.qicaiRoom && room.optString("liveStatus") == "live") {
                    return liveStreamOf(room, channel)
                }
            }
            throw RuntimeException("七彩云端电视目录没有${channel.name}")
        }

        private fun buildCatalogUrl(labelName: String): String {
            val params = linkedMapOf(
                "appCode" to "FABU_YUNSHI",
                "companyId" to "ysxw",
                "userId" to "anonymous",
                "productId" to "7F9A1B14E41B4259A34223A7D744C0DB",
                "serviceCode" to "NEWUGC_YUNSHI",
                "labelName" to labelName,
                "currentPage" to "1",
                "pageNum" to "100",
            )
            val query = params.entries.joinToString("&") { (k, v) ->
                "${HttpUtil.encodeURIComponent(k)}=${HttpUtil.encodeURIComponent(v)}"
            }
            return "$QICAI_CATALOG_API?$query"
        }

        private fun requestText(url: String, headers: Map<String, String>, timeoutMs: Int = 15000): String {
            val res = HttpUtil.request(url, "GET", headers, null, timeoutMs, false)
            if (res.status in 300..399) {
                throw RuntimeException("云南广电上游重定向到 ${res.header("Location").orEmpty()}")
            }
            if (res.status !in 200..299) throw RuntimeException("云南广电上游 HTTP ${res.status}")
            if (res.body.size > MAX_RESPONSE_SIZE) throw RuntimeException("云南广电上游响应过大")
            return res.text()
        }

        private fun requestMedia(url: String, timeoutMs: Int = 15000): ByteArray {
            val res = HttpUtil.request(url, "GET", upstreamHeadersFor(url), null, timeoutMs, false)
            if (res.status !in 200..299) throw RuntimeException("云南广电直播 HTTP ${res.status}")
            if (res.body.size > MAX_SEGMENT_BYTES) throw RuntimeException("云南广电响应过大")
            return res.body
        }

        private fun encodeB64Url(s: String): String =
            HttpUtil.b64UrlEncode(s.toByteArray(Charsets.UTF_8))

        private fun decodeB64Url(s: String): String =
            String(HttpUtil.b64UrlDecode(s), Charsets.UTF_8)

        private fun segUrl(base: String, absolute: String): String =
            "$base/api/yunnan/seg?u=${encodeB64Url(absolute)}&b=${encodeB64Url(base)}"
    }

    override val module: String = "yunnan"

    private data class Stream(
        val url: String = "",
        val refreshAt: Long = 0L,
        val hardExpiresAt: Long = 0L,
        val retryAt: Long = 0L,
    )
    private data class Catalog(val text: String = "", val refreshAt: Long = 0L)
    private val streamCache = ConcurrentHashMap<String, Stream>()
    private val streamLocks = ConcurrentHashMap<String, Any>()
    private val catalogCache = ConcurrentHashMap<String, Catalog>()
    private val catalogLocks = ConcurrentHashMap<String, Any>()
    private val mediaCache = ConcurrentHashMap<String, Pair<ByteArray, Long>>()

    private fun catalogText(label: String, timeoutMs: Int): String {
        val now = System.currentTimeMillis()
        catalogCache[label]?.takeIf { it.text.isNotEmpty() && it.refreshAt > now }?.let { return it.text }
        return synchronized(catalogLocks.computeIfAbsent(label) { Any() }) {
            val current = catalogCache[label]
            if (current != null && current.text.isNotEmpty() && current.refreshAt > System.currentTimeMillis()) {
                current.text
            } else {
                val text = requestText(
                    buildCatalogUrl(label),
                    mapOf("Accept" to "application/json", "User-Agent" to UA),
                    timeoutMs,
                )
                catalogCache[label] = Catalog(text, System.currentTimeMillis() + CATALOG_REFRESH_MS)
                text
            }
        }
    }

    private fun requestProgramme(channel: YunnanChannel, timeoutMs: Int): String {
        val web = channel.webName.orEmpty()
        if (!WEB_NAME_RE.matches(web)) throw RuntimeException("云视网频道标识非法")
        val text = requestText(
            "$YNTV_PROGRAMME_API?name=$web",
            mapOf(
                "Accept" to "application/json, text/javascript, */*; q=0.01",
                "Referer" to YNTV_PAGE,
                "Origin" to YNTV_ORIGIN,
                "User-Agent" to UA,
            ),
            timeoutMs,
        )
        return parseProgrammeResponse(text, channel)
    }

    private fun requestStream(channel: YunnanChannel, timeoutMs: Int): String {
        if (channel.kind != "yntv") {
            return parseCatalogResponse(catalogText(LOCAL_CATALOG_LABEL, timeoutMs), channel)
        }
        val room = channel.qicaiRoom
        if (room.isNullOrEmpty()) return requestProgramme(channel, timeoutMs)
        val qicaiTimeout = minOf(timeoutMs, QICAI_STEP_TIMEOUT_MS)
        var qicaiError: Exception? = null
        try {
            val url = parseTvRoomResponse(catalogText(TV_CATALOG_LABEL, qicaiTimeout), channel)
            requestMedia(url, qicaiTimeout)
            return url
        } catch (e: Exception) {
            qicaiError = e
        }
        var provincialError: Exception? = null
        try {
            return requestProgramme(channel, timeoutMs)
        } catch (e: Exception) {
            provincialError = e
        }
        throw RuntimeException("七彩云端线路：${qicaiError?.message.orEmpty()}；云视网线路：${provincialError?.message.orEmpty()}")
    }

    private fun signedUrl(channel: YunnanChannel): String {
        val now = System.currentTimeMillis()
        val cached = streamCache[channel.ref]
        if (cached != null &&
            (cached.refreshAt > now || (cached.retryAt > now && cached.hardExpiresAt > now))
        ) {
            return cached.url
        }
        return synchronized(streamLocks.computeIfAbsent(channel.ref) { Any() }) {
            val current = streamCache[channel.ref]
            val t = System.currentTimeMillis()
            if (current != null &&
                (current.refreshAt > t || (current.retryAt > t && current.hardExpiresAt > t))
            ) {
                current.url
            } else {
                try {
                    val url = requestStream(channel, 15000)
                    streamCache[channel.ref] = Stream(
                        url,
                        refreshAt = t + STREAM_REFRESH_MS,
                        hardExpiresAt = t + STREAM_HARD_TTL_MS,
                        retryAt = 0L,
                    )
                    url
                } catch (e: Exception) {
                    if (current == null || current.hardExpiresAt <= t) throw e
                    streamCache[channel.ref] = current.copy(retryAt = t + STREAM_RETRY_MS)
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
        val channel = CHANNEL_BY_REF[params["vodId"].orEmpty()] ?: throw ApiError(403, "云南频道不存在")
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
