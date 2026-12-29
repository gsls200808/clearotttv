package com.clearotttv.tv.provider

import org.json.JSONObject
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

data class QinghaiChannel(
    val ref: String,
    val name: String,
    val tenant: String,
    val topicId: String,
    val stream: String,
)

private data class PlayerParams(val topicId: String, val appSecret: String)

private data class Stream(
    val url: String,
    val refreshAt: Long = 0L,
    val usableUntil: Long = 0L,
    val retryAt: Long = 0L,
)

/** 青海广电「云直播」四路：藏语台官网 + 长云网，按租户调 topic/detail 取短效签名清单，全代理，对应 NestJS src/qinghai/qinghai.service.ts */
class QinghaiProvider : TvProvider {

    companion object {
        private const val QHTB_ORIGIN = "https://www.qhtb.cn"
        private const val QHBTV_H5_ORIGIN = "https://h5.qhbtv.com.cn"
        private const val QHTB_TV_PAGE = "https://www.qhtb.cn/zy/onlin/onlin_tv/"
        private const val QHBTV_H5_PAGE = "https://h5.qhbtv.com.cn/front-cloudlive-manage-h5/index.html"
        private const val TOPIC_DETAIL_API = "https://mapi.qhbtv.com.cn/cloudlive-manage-mapi/api/topic/detail"
        private const val MEDIA_HOST = "live.qhbtv.com.cn"
        private const val SITE_APP_SECRET = "069486993db4acc22c846557c8880d9a"
        private const val QHBTV_COMPANY_ID = "1075"
        private const val PAGE_REFRESH_MS = 24 * 60 * 60 * 1000L
        private const val PAGE_RETRY_MS = 10 * 60 * 1000L
        private const val STREAM_REFRESH_MS = 30 * 60 * 1000L
        private const val STREAM_RENEW_BEFORE_MS = 10 * 60 * 1000L
        private const val STREAM_MIN_REFRESH_MS = 60 * 1000L
        private const val STREAM_RETRY_MS = 30 * 1000L
        private const val SIGNATURE_MARGIN_MS = 2 * 60 * 1000L
        private const val MAX_SIGNATURE_MS = 24 * 60 * 60 * 1000L
        private const val FALLBACK_REFRESH_MS = 5 * 60 * 1000L
        private const val FALLBACK_USABLE_MS = 10 * 60 * 1000L
        private const val UA =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36"
        private val QHTB_HEADERS = mapOf("Referer" to QHTB_TV_PAGE, "Origin" to QHTB_ORIGIN)
        private val QHBTV_HEADERS = mapOf("Referer" to QHBTV_H5_PAGE, "Origin" to QHBTV_H5_ORIGIN)
        private val M3U8_PATH_RE = Regex("^/([a-z0-9]{1,32})/[a-z0-9]{1,16}/live\\.m3u8$")
        private val TS_PATH_RE = Regex("^/([a-z0-9]{1,32})_[a-z0-9]{1,16}/\\d{1,16}/\\d{1,16}\\.ts$")
        private val TOPIC_ID_RE = Regex("\\bcurrent_channel\\s*=\\s*['\"](\\d{10,24})['\"]")
        private val APP_SECRET_RE = Regex("\\bapp_secret\\s*:\\s*['\"]([0-9a-f]{32})['\"]")
        private val ENCRYPT_RE = Regex("^[0-9a-f]{32}$", RegexOption.IGNORE_CASE)
        private val TIMESTAMP_RE = Regex("^\\d{9,11}$")
        private const val MAX_RESPONSE_SIZE = 1024 * 1024
        private const val MAX_SEGMENT_BYTES = 8 * 1024 * 1024
        private const val SEGMENT_CACHE_TTL_MS = 120_000L
        private const val SEGMENT_CACHE_MAX = 40

        val CHANNELS = listOf(
            QinghaiChannel("satellite", "青海卫视", "qhbtv", "786181204964564992", "qhws"),
            QinghaiChannel("amdo", "安多卫视", "qhtb", "824587377543962624", "qhzyds"),
            QinghaiChannel("economy-life", "青海经济生活", "qhbtv", "786227316454875136", "qhsh"),
            QinghaiChannel("urban", "青海都市", "qhbtv", "786227009616371712", "qhds"),
        )
        val TV_CHANNELS = CHANNELS.map { TvChannel("qinghai", it.ref, it.name, "青海广电") }
        private val CHANNEL_BY_REF = CHANNELS.associateBy { it.ref }
        private val STREAM_NAMES = CHANNELS.map { it.stream }.toSet()

        /** 媒体主机上的直播清单 /<流名>/<档位>/live.m3u8 或分片 /<流名>_<档位>/<数字>/<数字>.ts → 流名 */
        private fun mediaStreamName(url: URL): String {
            val ok = url.protocol == "https" &&
                url.host == MEDIA_HOST &&
                url.userInfo.isNullOrEmpty() &&
                (url.port == -1 || url.port == 443) &&
                url.ref.isNullOrEmpty()
            val match = if (ok) {
                M3U8_PATH_RE.find(url.path) ?: TS_PATH_RE.find(url.path)
            } else {
                null
            }
            return match?.groupValues?.get(1)
                ?: throw ApiError(403, "青海广电返回了非官方媒体地址")
        }

        private fun officialAssetUrl(raw: String): String {
            val url = try {
                URL(raw.trim())
            } catch (e: Exception) {
                throw ApiError(403, "青海广电返回了无效媒体地址")
            }
            if (!STREAM_NAMES.contains(mediaStreamName(url))) {
                throw ApiError(403, "青海广电返回了频道表以外的媒体地址")
            }
            return url.toString()
        }

        private fun parsePlayerPage(html: String): PlayerParams {
            val topicId = TOPIC_ID_RE.find(html)?.groupValues?.get(1)
            val appSecret = APP_SECRET_RE.find(html)?.groupValues?.get(1)
            if (topicId.isNullOrEmpty() || appSecret.isNullOrEmpty()) {
                throw RuntimeException("青海藏语台官网直播页里没有找到播放器参数")
            }
            return PlayerParams(topicId, appSecret)
        }

        /** 长云网 H5 的 getSigntrue：md5(company_id + unix 秒)，再把 10 位时间戳两位一组盖到第 0/7/14/21/30 位 */
        private fun companySignature(companyId: String, now: Long): String {
            val seconds = Math.round(now / 1000.0).toString()
            val chars = HttpUtil.md5Hex("$companyId$seconds").toCharArray()
            val positions = intArrayOf(0, 7, 14, 21, 30)
            for (i in positions.indices) {
                val at = positions[i]
                val from = i * 2
                chars[at] = seconds[from]
                chars[at + 1] = seconds[from + 1]
            }
            return String(chars)
        }

        private fun buildDetailUrl(params: PlayerParams, tenant: String, now: Long): String {
            val query = if (tenant == "qhbtv") {
                "id=${params.topicId}&company_id=$QHBTV_COMPANY_ID&signature=${companySignature(QHBTV_COMPANY_ID, now)}"
            } else {
                "id=${params.topicId}&tenant_id=0&app_secret=${params.appSecret}"
            }
            return "$TOPIC_DETAIL_API?$query"
        }

        private fun parseDetail(payload: String, channel: QinghaiChannel): String {
            val label = if (channel.tenant == "qhtb") "青海藏语台" else "长云网"
            val data = try {
                JSONObject(payload.trim())
            } catch (e: Exception) {
                throw RuntimeException("${label}频道接口没有返回有效 JSON")
            }
            if (!data.isNull("error_code") && data.optInt("error_code") != 200) {
                throw RuntimeException("${label}频道接口拒绝：${data.optString("error_message").ifBlank { data.optString("error_code") }}")
            }
            val hls = ArrayList<String>()
            val cameras = data.optJSONArray("topic_camera")
            if (cameras != null) {
                for (i in 0 until cameras.length()) {
                    val streams = cameras.optJSONObject(i)?.optJSONArray("streams") ?: continue
                    for (j in 0 until streams.length()) {
                        val value = streams.optJSONObject(j)?.optString("hls").orEmpty()
                        if (value.isNotEmpty()) hls.add(value)
                    }
                }
            }
            if (hls.isEmpty()) throw RuntimeException("${label}没有返回${channel.name}的直播地址")
            var own: URL? = null
            for (value in hls) {
                try {
                    val url = URL(value.trim())
                    if (mediaStreamName(url) == channel.stream && url.path.endsWith(".m3u8", ignoreCase = true)) {
                        own = url
                        break
                    }
                } catch (e: Exception) {
                    // 单路异常跳过
                }
            }
            val ownUrl = own ?: throw RuntimeException("${label}没有返回${channel.name}的官方直播流")
            val query = ownUrl.query.orEmpty().split('&').associate { pair ->
                val idx = pair.indexOf('=')
                if (idx < 0) pair to "" else pair.substring(0, idx) to pair.substring(idx + 1)
            }
            if (!ENCRYPT_RE.matches(query["encrypt"].orEmpty()) ||
                !TIMESTAMP_RE.matches(query["timestamp"].orEmpty())
            ) {
                throw RuntimeException("${channel.name}播放地址缺少有效签名")
            }
            return ownUrl.toString()
        }

        private fun signatureWindow(url: String, now: Long): Pair<Long, Long> {
            val expiresAt = try {
                URL(url).query.orEmpty().split('&')
                    .firstOrNull { it.startsWith("timestamp=") }
                    ?.substringAfter('=')
                    ?.toLongOrNull()?.times(1000L) ?: 0L
            } catch (e: Exception) {
                0L
            }
            val left = expiresAt - now
            if (left <= SIGNATURE_MARGIN_MS || left > MAX_SIGNATURE_MS) {
                return (now + FALLBACK_REFRESH_MS) to (now + FALLBACK_USABLE_MS)
            }
            val refreshAt = now + maxOf(STREAM_MIN_REFRESH_MS, minOf(STREAM_REFRESH_MS, left - STREAM_RENEW_BEFORE_MS))
            return refreshAt to (expiresAt - SIGNATURE_MARGIN_MS)
        }

        private fun requestText(url: String, headers: Map<String, String>, timeoutMs: Int = 15000): String {
            val res = HttpUtil.request(url, "GET", mapOf("User-Agent" to UA) + headers, null, timeoutMs, false)
            if (res.status in 300..399) {
                throw RuntimeException("青海广电上游重定向到 ${res.header("Location").orEmpty()}")
            }
            if (res.status !in 200..299) throw RuntimeException("青海广电上游 HTTP ${res.status}")
            if (res.body.size > MAX_RESPONSE_SIZE) throw RuntimeException("青海广电上游响应过大")
            return res.text()
        }

        private fun requestMedia(url: String, timeoutMs: Int = 15000): ByteArray {
            val res = HttpUtil.request(url, "GET", mapOf("User-Agent" to UA), null, timeoutMs, false)
            if (res.status !in 200..299) throw RuntimeException("青海广电直播 HTTP ${res.status}")
            if (res.body.size > MAX_SEGMENT_BYTES) throw RuntimeException("青海广电响应过大")
            return res.body
        }

        private fun encodeB64Url(s: String): String =
            HttpUtil.b64UrlEncode(s.toByteArray(Charsets.UTF_8))

        private fun decodeB64Url(s: String): String =
            String(HttpUtil.b64UrlDecode(s), Charsets.UTF_8)

        private fun segUrl(base: String, absolute: String): String =
            "$base/api/qinghai/seg?u=${encodeB64Url(absolute)}&b=${encodeB64Url(base)}"
    }

    override val module: String = "qinghai"

    private data class Page(val value: PlayerParams? = null, val refreshAt: Long = 0L)
    @Volatile
    private var page: Page = Page()
    private val pageLock = Any()
    private val streamCache = ConcurrentHashMap<String, Stream>()
    private val streamLocks = ConcurrentHashMap<String, Any>()
    private val mediaCache = ConcurrentHashMap<String, Pair<ByteArray, Long>>()

    private fun playerParams(now: Long): PlayerParams? {
        if (page.refreshAt > now) return page.value
        return synchronized(pageLock) {
            val t = System.currentTimeMillis()
            if (page.refreshAt > t) {
                page.value
            } else {
                try {
                    val value = parsePlayerPage(requestText(QHTB_TV_PAGE, QHTB_HEADERS, 8000))
                    page = Page(value, t + PAGE_REFRESH_MS)
                    value
                } catch (e: Exception) {
                    val previous = page.value
                    page = Page(previous, t + PAGE_RETRY_MS)
                    previous
                }
            }
        }
    }

    private fun loadStream(channel: QinghaiChannel, now: Long): String {
        return if (channel.tenant == "qhbtv") {
            val url = buildDetailUrl(
                PlayerParams(channel.topicId, ""), "qhbtv", now,
            )
            parseDetail(requestText(url, QHBTV_HEADERS), channel)
        } else {
            val builtin = PlayerParams(channel.topicId, SITE_APP_SECRET)
            val fromPage = playerParams(now)
            val candidates = ArrayList<PlayerParams>()
            if (fromPage != null) candidates.add(fromPage)
            if (builtin !in candidates) candidates.add(builtin)
            var lastError: Exception? = null
            for (params in candidates) {
                try {
                    val url = buildDetailUrl(params, "qhtb", now)
                    return parseDetail(requestText(url, QHTB_HEADERS), channel)
                } catch (e: Exception) {
                    lastError = e
                }
            }
            throw lastError ?: RuntimeException("青海藏语台频道参数不可用")
        }
    }

    private fun currentStream(channel: QinghaiChannel, now: Long): String {
        val hit = streamCache[channel.ref]
        if (hit != null && hit.usableUntil > now && (hit.refreshAt > now || hit.retryAt > now)) {
            return hit.url
        }
        return synchronized(streamLocks.computeIfAbsent(channel.ref) { Any() }) {
            val t = System.currentTimeMillis()
            val current = streamCache[channel.ref]
            if (current != null && current.usableUntil > t && (current.refreshAt > t || current.retryAt > t)) {
                current.url
            } else {
                try {
                    val url = loadStream(channel, t)
                    val window = signatureWindow(url, t)
                    streamCache[channel.ref] = Stream(
                        url,
                        refreshAt = window.first,
                        usableUntil = window.second,
                        retryAt = 0L,
                    )
                    url
                } catch (e: Exception) {
                    if (current == null || current.usableUntil <= t) throw e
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
        val channel = CHANNEL_BY_REF[params["vodId"].orEmpty()] ?: throw ApiError(403, "青海频道不存在")
        val url = currentStream(channel, System.currentTimeMillis())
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
