package com.clearotttv.tv.provider

import org.json.JSONArray
import org.json.JSONObject
import java.net.URL
import java.util.Calendar
import java.util.GregorianCalendar
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

data class ShanxiChannel(
    val ref: String,
    val name: String,
    val kind: String,
    val channelCode: String? = null,
    val itemId: Int? = null,
)

private data class ProvinceInfo(
    val channels: Map<String, Pair<Int, String>>,
    val dynamicPath: Boolean,
)

private data class ResolvedStream(
    val url: String,
    val manifestText: String? = null,
    val manifestUrl: String? = null,
)

/** 山西广电：六套省级频道（当日路径键 + info.json 码率档）+ 十套地市频道，对应 NestJS src/shanxi/shanxi.service.ts */
class ShanxiProvider : TvProvider {

    companion object {
        private const val SXRTV_PAGE = "https://www.sxrtv.com/tv/index.shtml"
        private const val SXRTV_ORIGIN = "https://www.sxrtv.com"
        private const val PROVINCE_INFO_ORIGIN = "https://livehhhttps.sxrtv.com"
        private const val PROVINCE_INFO_PATH = "/lsdream/336E7E6818120C00FA7E8129A9999A10/info.json"
        private const val CITY_SECRET_API = "https://dyhhplus.sxrtv.com/tapi/custom/huawei_live_secret.jsp"
        private const val PROVINCE_HOST = "livehhhttps.sxrtv.com"
        private const val CITY_HOST = "citymlive.sxrtv.com"
        private const val INFO_REFRESH_MS = 5 * 60 * 1000L
        private const val INFO_RETRY_MS = 10 * 1000L
        private const val INFO_HARD_TTL_MS = 24 * 60 * 60 * 1000L
        private const val CITY_REFRESH_MS = 30 * 1000L
        private const val CITY_RETRY_MS = 5 * 1000L
        private const val CITY_HARD_TTL_MS = 5 * 60 * 1000L
        private const val MIDNIGHT_SKEW_MS = 5 * 60 * 1000L
        private const val UA =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36"
        private val CHANNEL_CODE_RE = Regex("^[A-Za-z0-9]{7}$")
        private val ESCAPE_RE = Regex("%2f|%5c", RegexOption.IGNORE_CASE)
        private val PROVINCE_PATH_RE =
            Regex("^/lsdream/[A-Za-z0-9]{7}/\\d{1,5}/(?:(?:[A-Za-z0-9]{7}|live)\\.m3u8|\\d{13}/[A-Za-z0-9]{1,32}\\.ts)$")
        private val CITY_PATH_RE = Regex("^/live/[A-Za-z0-9_]{1,96}\\.(?:m3u8|ts)$")
        private val HW_SECRET_RE = Regex("^[a-f0-9]{64}$", RegexOption.IGNORE_CASE)
        private val HW_TIME_RE = Regex("^[a-f0-9]{1,16}$", RegexOption.IGNORE_CASE)
        private val JSON_HEADERS = mapOf(
            "Accept" to "application/json, text/plain, */*",
            "Referer" to SXRTV_PAGE,
            "Origin" to SXRTV_ORIGIN,
            "User-Agent" to UA,
        )
        private val MEDIA_HEADERS = mapOf("User-Agent" to UA)
        private const val MAX_RESPONSE_SIZE = 2 * 1024 * 1024
        private const val MAX_SEGMENT_BYTES = 8 * 1024 * 1024
        private const val SEGMENT_CACHE_TTL_MS = 120_000L
        private const val SEGMENT_CACHE_MAX = 40

        val CHANNELS = listOf(
            ShanxiChannel("satellite", "山西卫视", "province", channelCode = "q8RVWgs"),
            ShanxiChannel("huanghe", "黄河电视台", "province", channelCode = "lce1mC4"),
            ShanxiChannel("economy-tech", "山西经济与科技", "province", channelCode = "4j01KWX"),
            ShanxiChannel("film", "山西影视", "province", channelCode = "Md571Kv"),
            ShanxiChannel("society-law", "山西社会与法治", "province", channelCode = "p4y5do9"),
            ShanxiChannel("culture-sports-life", "山西文体生活", "province", channelCode = "agmpyEk"),
            ShanxiChannel("taiyuan-1", "太原-1", "city", itemId = 11),
            ShanxiChannel("shuozhou-1", "朔州-1", "city", itemId = 6),
            ShanxiChannel("xinzhou-general", "忻州综合", "city", itemId = 3),
            ShanxiChannel("yangquan-news", "阳泉新闻综合", "city", itemId = 9),
            ShanxiChannel("lvliang-1", "吕梁-1", "city", itemId = 1),
            ShanxiChannel("jinzhong-general", "晋中综合", "city", itemId = 5),
            ShanxiChannel("changzhi-1", "长治-1", "city", itemId = 8),
            ShanxiChannel("jincheng-news", "晋城新闻综合", "city", itemId = 7),
            ShanxiChannel("linfen-1", "临汾-1", "city", itemId = 2),
            ShanxiChannel("yuncheng-1", "运城-1", "city", itemId = 4),
        )
        val TV_CHANNELS = CHANNELS.map { TvChannel("shanxi", it.ref, it.name, "山西广电") }
        private val CHANNEL_BY_REF = CHANNELS.associateBy { it.ref }

        fun officialAssetUrl(raw: String): String {
            val u = try {
                URL(raw.trim())
            } catch (e: Exception) {
                throw ApiError(403, "山西广电返回了无效媒体地址")
            }
            val ok = u.protocol == "https" &&
                u.userInfo.isNullOrEmpty() &&
                (u.port == -1 || u.port == 443) &&
                u.ref.isNullOrEmpty() &&
                !ESCAPE_RE.containsMatchIn(u.path) &&
                (u.host == PROVINCE_HOST && PROVINCE_PATH_RE.matches(u.path) ||
                    u.host == CITY_HOST && CITY_PATH_RE.matches(u.path))
            if (!ok) throw ApiError(403, "山西广电返回了非官方媒体地址")
            return u.toString()
        }

        /** 官网 tidePlayer.js 的当日路径键，日期一律按上海时区算 */
        private fun provinceDailyKey(code: String, now: Long): String {
            if (!CHANNEL_CODE_RE.matches(code)) throw RuntimeException("山西省级频道代码格式无效")
            val cal = Calendar.getInstance(TimeZone.getTimeZone("Asia/Shanghai"))
            cal.timeInMillis = now
            val year = cal.get(Calendar.YEAR)
            val month = cal.get(Calendar.MONTH) + 1
            val day = cal.get(Calendar.DAY_OF_MONTH)
            val utcMidnight = GregorianCalendar(TimeZone.getTimeZone("UTC")).apply {
                clear()
                set(year, month - 1, day)
            }
            val midnight = utcMidnight.timeInMillis - 8 * 60 * 60 * 1000L
            val weekday = utcMidnight.get(Calendar.DAY_OF_WEEK) - 1
            var sum = 0
            var previous = -1
            var delta = 0
            for (ch in code) {
                val current = ch.code
                sum += current
                if (previous != -1) delta += previous - current
                previous = current
            }
            sum += delta
            var dateCode = midnight.toString(36)
            var dateCodeSum = 0
            for (ch in dateCode) dateCodeSum += ch.code
            dateCode = dateCode.substring(5) + dateCode.substring(0, 5)
            val checksum = abs(dateCodeSum - sum)
            val mixed = sum.toString(36).reversed() + dateCode
            val head = mixed.substring(0, 4)
            val tail = mixed.substring(4)
            val parity = weekday % 2
            val result = StringBuilder()
            for (index in code.indices) {
                if (index % 2 == parity) {
                    result.append(mixed[index % mixed.length])
                    continue
                }
                val prior = if (index > 0) code[index - 1].toString() else ""
                if (prior.isEmpty()) {
                    result.append(head.getOrNull(index)?.toString().orEmpty())
                } else {
                    val position = head.indexOf(prior[0])
                    result.append(if (position == -1) prior else tail.getOrNull(position)?.toString().orEmpty())
                }
            }
            return (checksum.toString(36).reversed() + result.toString()).take(code.length)
        }

        private fun provinceInfoUrl(now: Long): String {
            val token = HttpUtil.md5Hex("$now$PROVINCE_INFO_PATH" + "Dream")
            return "$PROVINCE_INFO_ORIGIN$PROVINCE_INFO_PATH?t=${now.toString(16)}&token=$token"
        }

        private fun parseProvinceInfo(text: String): ProvinceInfo {
            val payload = try {
                JSONObject(text.trim())
            } catch (e: Exception) {
                throw RuntimeException("山西广电省级频道配置没有返回有效 JSON")
            }
            val rows = payload.optJSONArray("channels")
                ?: throw RuntimeException("山西省级频道配置格式异常")
            val channels = LinkedHashMap<String, Pair<Int, String>>()
            for (i in 0 until rows.length()) {
                val item = rows.optJSONObject(i) ?: continue
                val id = item.optString("i")
                if (!CHANNEL_CODE_RE.matches(id)) continue
                val rates = ArrayList<Int>()
                val r = item.optJSONArray("r")
                if (r != null) {
                    for (j in 0 until r.length()) {
                        rates.add(r.optJSONObject(j)?.optInt("n") ?: continue)
                    }
                }
                if (rates.isEmpty()) continue
                val host = try {
                    URL(item.optString("l").ifBlank { PROVINCE_INFO_ORIGIN })
                } catch (e: Exception) {
                    continue
                }
                if (host.protocol != "https" || host.host != PROVINCE_HOST ||
                    host.port != -1 || !host.userInfo.isNullOrEmpty()
                ) {
                    continue
                }
                channels[id] = (rates.maxOrNull() ?: continue) to "${host.protocol}://${host.host}"
            }
            if (channels.isEmpty()) throw RuntimeException("山西省级频道配置中没有有效频道")
            // 上游 dl 是数字 1 而非布尔 true，Android org.json 的 optBoolean 对数字回退 false，
            // 必须兼容数字/字符串解析，否则会拼成不存在的 live.m3u8 静态路径导致 CDN 400
            val dl = payload.optJSONObject("play")?.opt("dl")
            val dynamicPath = when (dl) {
                is Boolean -> dl
                is Number -> dl.toInt() != 0
                is String -> dl.equals("true", ignoreCase = true) || dl == "1"
                else -> false
            }
            return ProvinceInfo(channels, dynamicPath)
        }

        private fun provinceStreamUrl(channel: ShanxiChannel, info: ProvinceInfo, now: Long): String {
            val current = info.channels[channel.channelCode]
                ?: throw RuntimeException("山西省级频道配置中没有${channel.name}")
            val key = if (info.dynamicPath) provinceDailyKey(channel.channelCode.orEmpty(), now) else "live"
            return officialAssetUrl("${current.second}/lsdream/${channel.channelCode}/${current.first}/$key.m3u8")
        }

        private fun parseCityResponse(text: String, channel: ShanxiChannel): String {
            val payload = try {
                JSONObject(text.trim())
            } catch (e: Exception) {
                throw RuntimeException("山西广电地市签名接口没有返回有效 JSON")
            }
            val address = payload.optJSONObject("data")?.optString("address").orEmpty()
            if (payload.optInt("code") != 200 || address.isEmpty()) {
                throw RuntimeException("${channel.name}签名接口没有返回播放地址")
            }
            val url = URL(officialAssetUrl(address))
            if (url.host != CITY_HOST || !url.path.lowercase().endsWith(".m3u8")) {
                throw RuntimeException("${channel.name}签名接口返回了异常媒体路径")
            }
            val query = url.query.orEmpty().split('&').associate { pair ->
                val idx = pair.indexOf('=')
                if (idx < 0) pair to "" else pair.substring(0, idx) to pair.substring(idx + 1)
            }
            if (!HW_SECRET_RE.matches(query["hwSecret"].orEmpty()) ||
                !HW_TIME_RE.matches(query["hwTime"].orEmpty())
            ) {
                throw RuntimeException("${channel.name}播放地址缺少有效签名")
            }
            return url.toString()
        }

        private fun buildCitySecretUrl(channel: ShanxiChannel): String =
            "$CITY_SECRET_API?itemId=${channel.itemId}"

        private fun requestText(url: String, headers: Map<String, String>, timeoutMs: Int = 15000): String {
            val res = HttpUtil.request(url, "GET", headers, null, timeoutMs, false)
            if (res.status in 300..399) {
                throw RuntimeException("山西广电上游重定向到 ${res.header("Location").orEmpty()}")
            }
            if (res.status !in 200..299) throw RuntimeException("山西广电上游 HTTP ${res.status}")
            if (res.body.size > MAX_RESPONSE_SIZE) throw RuntimeException("山西广电上游响应过大")
            return res.text()
        }

        private fun requestMedia(url: String, timeoutMs: Int = 15000, maxSize: Int = MAX_SEGMENT_BYTES): ByteArray {
            val res = HttpUtil.request(url, "GET", MEDIA_HEADERS, null, timeoutMs, false)
            if (res.status !in 200..299) throw RuntimeException("山西广电直播 HTTP ${res.status}")
            if (res.body.size > maxSize) throw RuntimeException("山西广电响应过大")
            return res.body
        }

        private fun encodeB64Url(s: String): String =
            HttpUtil.b64UrlEncode(s.toByteArray(Charsets.UTF_8))

        private fun decodeB64Url(s: String): String =
            String(HttpUtil.b64UrlDecode(s), Charsets.UTF_8)

        private fun segUrl(base: String, absolute: String): String =
            "$base/api/shanxi/seg?u=${encodeB64Url(absolute)}&b=${encodeB64Url(base)}"
    }

    override val module: String = "shanxi"

    private data class Cached<T>(
        val value: T,
        val refreshAt: Long = 0L,
        val hardExpiresAt: Long = 0L,
        val retryAt: Long = 0L,
    )
    @Volatile
    private var provinceInfoCache: Cached<ProvinceInfo>? = null
    private val provinceInfoLock = Any()
    private val cityCache = ConcurrentHashMap<String, Cached<String>>()
    private val cityLocks = ConcurrentHashMap<String, Any>()
    private val mediaCache = ConcurrentHashMap<String, Pair<ByteArray, Long>>()

    private fun provinceInfo(now: Long): ProvinceInfo {
        val hit = provinceInfoCache
        if (hit != null &&
            (hit.refreshAt > now || (hit.retryAt > now && hit.hardExpiresAt > now))
        ) {
            return hit.value
        }
        return synchronized(provinceInfoLock) {
            val current = provinceInfoCache
            val t = System.currentTimeMillis()
            if (current != null &&
                (current.refreshAt > t || (current.retryAt > t && current.hardExpiresAt > t))
            ) {
                current.value
            } else {
                try {
                    val info = parseProvinceInfo(requestText(provinceInfoUrl(t), JSON_HEADERS))
                    provinceInfoCache = Cached(
                        info,
                        refreshAt = t + INFO_REFRESH_MS,
                        hardExpiresAt = t + INFO_HARD_TTL_MS,
                        retryAt = 0L,
                    )
                    info
                } catch (e: Exception) {
                    if (current == null || current.hardExpiresAt <= t) throw e
                    provinceInfoCache = current.copy(retryAt = t + INFO_RETRY_MS)
                    current.value
                }
            }
        }
    }

    private fun cityUrl(channel: ShanxiChannel, now: Long): String {
        val hit = cityCache[channel.ref]
        if (hit != null &&
            (hit.refreshAt > now || (hit.retryAt > now && hit.hardExpiresAt > now))
        ) {
            return hit.value
        }
        return synchronized(HttpUtil.lockFor(cityLocks, channel.ref)) {
            val current = cityCache[channel.ref]
            val t = System.currentTimeMillis()
            if (current != null &&
                (current.refreshAt > t || (current.retryAt > t && current.hardExpiresAt > t))
            ) {
                current.value
            } else {
                try {
                    val url = parseCityResponse(requestText(buildCitySecretUrl(channel), JSON_HEADERS), channel)
                    cityCache[channel.ref] = Cached(
                        url,
                        refreshAt = t + CITY_REFRESH_MS,
                        hardExpiresAt = t + CITY_HARD_TTL_MS,
                        retryAt = 0L,
                    )
                    url
                } catch (e: Exception) {
                    if (current == null || current.hardExpiresAt <= t) throw e
                    cityCache[channel.ref] = current.copy(retryAt = t + CITY_RETRY_MS)
                    current.value
                }
            }
        }
    }

    private fun provinceStream(channel: ShanxiChannel, now: Long): ResolvedStream {
        val info = provinceInfo(now)
        val candidates = LinkedHashSet(
            listOf(now, now - MIDNIGHT_SKEW_MS, now + MIDNIGHT_SKEW_MS)
                .map { provinceStreamUrl(channel, info, it) },
        ).toList()
        if (candidates.size == 1) return ResolvedStream(candidates[0])
        for (url in candidates) {
            try {
                val text = String(requestMedia(url), Charsets.UTF_8)
                if (text.trimStart().startsWith("#EXTM3U")) {
                    return ResolvedStream(url, text, url)
                }
            } catch (e: Exception) {
                // 零点前后官网 CDN 换键有几秒延迟，继续试相邻日期的键
            }
        }
        return ResolvedStream(candidates[0])
    }

    private fun streamFor(channel: ShanxiChannel, now: Long): ResolvedStream =
        if (channel.kind == "province") {
            provinceStream(channel, now)
        } else {
            ResolvedStream(cityUrl(channel, now))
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
        val channel = CHANNEL_BY_REF[params["vodId"].orEmpty()] ?: throw ApiError(403, "山西频道不存在")
        val stream = streamFor(channel, System.currentTimeMillis())
        val text = stream.manifestText ?: String(requestMedia(stream.url), Charsets.UTF_8)
        if (!text.trimStart().startsWith("#EXTM3U") ||
            (!text.contains("#EXTINF:") && !text.contains("#EXT-X-STREAM-INF:"))
        ) {
            throw RuntimeException("官方没有返回直播媒体清单")
        }
        return PlaylistResult.M3u8(rewritePlaylist(text, stream.manifestUrl ?: stream.url, getBaseUrl(baseUrl)))
    }

    override fun getSegment(params: Map<String, String>, range: String?): SegmentResult {
        val encoded = params["u"] ?: throw ApiError(403, "missing url")
        val url = officialAssetUrl(decodeB64Url(encoded))
        val isManifest = URL(url).path.lowercase().endsWith(".m3u8")
        if (!isManifest) {
            val now = System.currentTimeMillis()
            mediaCache[url]?.let { if (it.second > now) return SegmentResult(200, it.first) }
        }
        val body = requestMedia(
            url,
            timeoutMs = 15000,
            maxSize = if (isManifest) MAX_RESPONSE_SIZE else MAX_SEGMENT_BYTES,
        )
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
