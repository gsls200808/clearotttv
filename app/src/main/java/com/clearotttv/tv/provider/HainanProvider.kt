package com.clearotttv.tv.provider

import org.json.JSONObject
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/** 海南广电「海南网络广播电视台」，对应 NestJS src/hainan/hainan.service.ts */
class HainanProvider : TvProvider {

    companion object {
        val CHANNELS = listOf(
            TvChannel("hainan", "13", "海南卫视", "海南广电"),
            TvChannel("hainan", "5", "三沙卫视", "海南广电"),
            TvChannel("hainan", "1", "海南自贸", "海南广电"),
            TvChannel("hainan", "3", "海南新闻", "海南广电"),
            TvChannel("hainan", "4", "海南社会与法", "海南广电"),
            TvChannel("hainan", "6", "海南文旅", "海南广电"),
            TvChannel("hainan", "7", "海南少儿", "海南广电"),
            TvChannel("hainan", "9", "海南新闻广播", "海南广电", ChannelKind.RADIO),
            TvChannel("hainan", "10", "海南交通广播", "海南广电", ChannelKind.RADIO),
            TvChannel("hainan", "20", "海南音乐广播", "海南广电", ChannelKind.RADIO),
            TvChannel("hainan", "8", "海南民生广播", "海南广电", ChannelKind.RADIO),
        )

        private const val API =
            "https://www.hnntv.cn/mi4-web/tv/get_chanel_list?type=2&chanel_type=0&wbId=1"
        private const val API_REFRESH_MS = 300000L
        private const val FALLBACK_TTL_MS = 3600000L
        private val PATH_RE = Regex("^/mi4-web/tv/live/[A-Za-z0-9_-]+/(index\\.m3u8|seg)$")
        private val QUERY_KEYS = setOf("tk", "e")
        private val API_HEADERS = mapOf(
            "User-Agent" to HlsProxy.BROWSER_UA,
            "Referer" to "https://www.hnntv.cn/lives.html",
            "X-Requested-With" to "XMLHttpRequest",
        )
        private val MEDIA_HEADERS = mapOf("Referer" to "https://www.hnntv.cn/lives.html")

        fun validateUrl(raw: String): String {
            val u = try {
                URL(raw.trim())
            } catch (e: Exception) {
                throw ApiError(403, "海南广电返回了无效媒体地址")
            }
            if (u.protocol != "https" ||
                u.host.lowercase() != "newapp.hnntv.cn" ||
                !u.userInfo.isNullOrEmpty() ||
                u.port != -1 ||
                u.ref != null ||
                !PATH_RE.matches(u.path)
            ) {
                throw ApiError(403, "海南广电返回了非官方媒体地址")
            }
            if (!u.query.isNullOrEmpty()) {
                for (pair in u.query.split('&')) {
                    val key = pair.substringBefore('=')
                    if (!QUERY_KEYS.contains(key)) throw ApiError(403, "海南广电返回了非官方媒体地址")
                }
            }
            return u.toString()
        }
    }

    override val module: String = "hainan"

    private val proxy = HlsProxy(module, { validateUrl(it) }, upstreamHeaders = { MEDIA_HEADERS })
    private val urls = ConcurrentHashMap<String, Pair<String, Long>>()
    @Volatile
    private var nextFetch = 0L
    private val refreshLock = Any()

    private fun refresh() {
        val res = HttpUtil.request(API, "GET", API_HEADERS, null, 10000, false)
        if (res.status != 200) throw RuntimeException("海南广电接口 HTTP ${res.status}")
        val data = try {
            JSONObject(res.text())
        } catch (e: Exception) {
            throw RuntimeException("海南广电接口没有返回有效 JSON")
        }
        val list = data.optJSONArray("list") ?: throw RuntimeException("海南广电接口没有返回频道列表")
        val next = ConcurrentHashMap<String, Pair<String, Long>>()
        val now = System.currentTimeMillis()
        for (i in 0 until list.length()) {
            val row = list.optJSONObject(i) ?: continue
            val id = row.optString("chanel_id")
            val raw = row.optString("chanel_media_url")
            if (id.isEmpty() || raw.isEmpty()) continue
            val tk = try {
                URL(raw).query.orEmpty().split('&')
                    .firstOrNull { it.startsWith("tk=") }?.substringAfter('=')
            } catch (e: Exception) {
                null
            }
            val expire = tk?.substringBefore('.')?.toLongOrNull()
            next[id] = raw to (if (expire != null) expire * 1000L - 60000L else now + FALLBACK_TTL_MS)
        }
        urls.clear()
        urls.putAll(next)
        nextFetch = System.currentTimeMillis() + API_REFRESH_MS
    }

    private fun resolve(vodId: String): String {
        val now = System.currentTimeMillis()
        urls[vodId]?.let { if (it.second > now) return validateUrl(it.first) }
        synchronized(refreshLock) {
            if (System.currentTimeMillis() >= nextFetch) refresh()
        }
        val hit = urls[vodId] ?: throw RuntimeException("海南广电没有该频道的播放地址：$vodId")
        return validateUrl(hit.first)
    }

    override fun getPlaylist(baseUrl: String, params: Map<String, String>): PlaylistResult {
        val vodId = params["vodId"].orEmpty()
        if (CHANNELS.none { it.vodId == vodId }) throw ApiError(403, "海南频道不存在")
        return proxy.getPlaylist(baseUrl, vodId, resolve = { resolve(vodId) })
    }

    override fun getSegment(params: Map<String, String>, range: String?): SegmentResult =
        proxy.getSegment(params, range)
}
