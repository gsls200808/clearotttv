package com.clearotttv.tv.provider

import org.json.JSONArray
import java.net.URL
import java.util.Date
import java.util.concurrent.ConcurrentHashMap

/** 天翼超高清（h5.nty.tv189.com），对应 NestJS src/tianyi/tianyi.service.ts */
class TianyiProvider : TvProvider {
    companion object {
        // [liveId, 名称]，liveId 即播放接口 contentId
        // 来源：/bff/wh/tactic/tvlives 的直播频道
        val CHANNEL_SOURCE = listOf(
            "C8000000000000000001790212088901" to "江苏卫视",
            "C8000000000000000001790212485739" to "黑龙江卫视",
            "C8000000000000000001754380362525" to "东方卫视",
            "C8000000000000000001754382496477" to "广东卫视",
            "C8000000000000000001754380868025" to "河南卫视",
            "C8000000000000000001754380989934" to "湖北卫视",
            "C8000000000000000001754383257913" to "江西卫视",
            "C8000000000000000001754382639960" to "陕西卫视",
            "C8000000000000000001754383091606" to "吉林卫视",
            "C8000000000000000001754381308207" to "青海卫视",
            "C8000000000000000001754380537190" to "海南卫视",
            "C8000000000000000001754380727137" to "兵团卫视",
            "C8000000000000000001754382053831" to "西藏卫视",
            "C8000000000000000001754381800614" to "新疆卫视",
            "C8000000000000000001754380013696" to "东南卫视",
            "C8000000000000000001754379224528" to "海峡卫视",
            "C8000000000000000001756971678508" to "宁夏卫视",
            "C8000000000000000001756971970875" to "辽宁卫视",
            "C8000000000000000001764834058579" to "重庆卫视",
            "C8000000000000000001658200465881" to "24h轮播",
            "C8000000000000000001586755568202" to "传奇剧场",
            "C8000000000000000001586755334304" to "热血剧场",
            "C8000000000000000001681195984396" to "往昔影院",
            "C8000000000000000001698305874412" to "国产佳作",
            "C8000000000000000001698218775729" to "岁月男神",
            "C8000000000000000001698298656887" to "心动投送",
            "C8000000000000000001698297745509" to "宅家剧场",
            "C8000000000000000001681196041195" to "怀旧经典",
            "C8000000000000000001659935357556" to "放映厅",
            "C8000000000000000001681368925801" to "红色经典",
            "C8000000000000000001658992595677" to "大咖面对面",
            "C8000000000000000001680847039258" to "周润发系列",
            "C8000000000000000001754901397069" to "中国教育电视台CETV-1",
            "C8000000000000000001754901854135" to "中国教育电视台CETV-2",
            "C8000000000000000001754901970533" to "中国教育电视台CETV-4",
            "C8000000000000000001764833313189" to "新闻综合",
        )

        /** 未配置天翼超高清凭据时不提供任何频道，登录后解锁卫视、教育与轮播频道 */
        val CHANNELS: List<TvChannel>
            get() = if (CredentialStore.tianyiCredentials().configured) {
                CHANNEL_SOURCE.map { TvChannel("tianyi", it.first, it.second, "天翼超高清") }
            } else {
                emptyList()
            }

        private const val SEGMENT_CACHE_TTL_MS = 120_000L
        private const val SEGMENT_CACHE_MAX = 40
        private val URI_ATTR_RE = Regex("URI=\"([^\"]+)\"")
        private val STREAM_URL_RE = Regex("^https?://", RegexOption.IGNORE_CASE)

        /** 分片允许的主机：以 tv189.com 为根，并补充实际清单中出现的 CDN 主机 */
        private val allowedHosts = ConcurrentHashMap<String, Boolean>().apply {
            put("nty.tv189.com", true)
            put("tv189.com", true)
        }

        private fun playHeaders(): Map<String, String> = linkedMapOf(
            "User-Agent" to TianyiAuth.H5_UA,
            "Referer" to TianyiAuth.REFERER,
            "Accept" to "*/*",
        )
    }

    private data class CacheEntry(val buf: ByteArray, val exp: Long)

    private val segmentCache = ConcurrentHashMap<String, CacheEntry>()

    override val module: String = "tianyi"

    private fun resolveLiveId(vodId: String?): String {
        val key = vodId?.trim().orEmpty()
        CHANNEL_SOURCE.firstOrNull { it.first == key }?.let { return it.first }
        throw ApiError(403, "channel not supported")
    }

    /** 节目单不可用时回退到当前时段（现在起 1 小时） */
    private fun getProgramTimes(liveId: String): Pair<String, String> {
        val now = System.currentTimeMillis()
        val fallbackStart = TianyiAuth.formatDateTime(Date(now))
        val fallbackEnd = TianyiAuth.formatDateTime(Date(now + 60 * 60 * 1000L))
        return try {
            val result = TianyiBff.bffRequest(
                "/bff/apis/content/nowliveprogram",
                mapOf("liveid" to liveId),
            )
            val json = TianyiBff.parseJson(result, "节目单")
            val info = json.opt("info") as? JSONArray
            val program = info?.optJSONObject(0)
            val start = program?.let { TianyiBff.textField(it, "starttime") }.orEmpty()
            val end = program?.let { TianyiBff.textField(it, "endtime") }.orEmpty()
            if (start.isNotEmpty() && end.isNotEmpty()) start to end else fallbackStart to fallbackEnd
        } catch (e: Exception) {
            fallbackStart to fallbackEnd
        }
    }

    private fun getPlayUrl(liveId: String, ctId: String): String {
        val (startTime, endTime) = getProgramTimes(liveId)
        val result = TianyiBff.bffRequest(
            "/bff/apis/content/authPlayLive",
            linkedMapOf(
                "contentId" to liveId,
                "startTime" to startTime,
                "endTime" to endTime,
            ),
            ctId = ctId,
        )
        val json = TianyiBff.parseJson(result, "播放鉴权")
        TianyiBff.checkResult(json, "播放鉴权")
        val info = TianyiBff.infoOf(json)
        val playUrl = listOf("playUrl", "playurl", "url")
            .firstNotNullOfOrNull { key ->
                TianyiBff.textField(info, key).takeIf { it.isNotEmpty() }
            }.orEmpty()
        if (!STREAM_URL_RE.containsMatchIn(playUrl.trim())) {
            throw TianyiBff.TianyiBffError("天翼播放鉴权未返回 playUrl")
        }
        return playUrl.trim()
    }

    override fun getPlaylist(baseUrl: String, params: Map<String, String>): PlaylistResult {
        val liveId = resolveLiveId(params["vodId"])
        val credentials = CredentialStore.tianyiCredentials()
        if (!credentials.configured) {
            throw ApiError(403, "请先在凭据菜单登录天翼超高清账号（短信验证码）")
        }
        val streamUrl = getPlayUrl(liveId, credentials.ctId)
        val res = TianyiBff.httpRequest(streamUrl, headers = playHeaders())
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
        return "$baseUrl/api/tianyi/seg?u=$encoded"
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

        val res = TianyiBff.httpRequest(
            url,
            headers = playHeaders(),
            timeoutMs = 20000,
        )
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
}
