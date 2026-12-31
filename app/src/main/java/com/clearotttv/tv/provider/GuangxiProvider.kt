package com.clearotttv.tv.provider

import org.json.JSONObject
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/** 广西广电「广西网络广播电视台」，对应 NestJS src/guangxi/guangxi.service.ts */
class GuangxiProvider : TvProvider {

    companion object {
        val CHANNELS = listOf(
            TvChannel("guangxi", "e7a7ab7df9fe11e88bcfe41f13b60c62", "广西卫视", "广西广电"),
            TvChannel("guangxi", "f3335975f9fe11e88bcfe41f13b60c62", "广西综艺旅游", "广西广电"),
            TvChannel("guangxi", "fdbaf085f9fe11e88bcfe41f13b60c62", "广西都市", "广西广电"),
            TvChannel("guangxi", "5e923d82058e11e9ba67e41f13b60c62", "广西影视", "广西广电"),
            TvChannel("guangxi", "9dfd8600075811e9ba67e41f13b60c62", "广西新闻", "广西广电"),
            TvChannel("guangxi", "bfa17b64157f11e999f0e41f13b60c62", "广西国际", "广西广电"),
            TvChannel("guangxi", "ed58bc4a207811e999f0e41f13b60c62", "广西乐思购", "广西广电"),
            TvChannel("guangxi", "78dbfd44e6b74ab687204d2d8113cbf5", "广西移动数字电视", "广西广电"),
            TvChannel("guangxi", "ffa6b6e1b32b4a16a73eb3ef66f8bfc7", "中国教育电视台1", "广西广电"),
            TvChannel("guangxi", "80d0ffb42c114eaf9663708629ff0a3e", "中国教育电视台2", "广西广电"),
            TvChannel("guangxi", "67eace939278435bb4bca90800fb4225", "中国教育电视台4", "广西广电"),
        )

        private const val API = "https://api2019.gxtv.cn/memberApi/channel/channelList"
        private const val DEPT_ID = "0a509685ba1a11e884e55cf3fc49331c"
        private const val PLATFORM_ID = "bd7d620a502d43c09b35469b3cd8c211"
        private const val API_TTL_MS = 3600000L
        private const val API_REFRESH_MS = 300000L
        private val MEDIA_PATH = Regex("^/live/[A-Za-z0-9_-]{1,64}/[A-Za-z0-9_-]{1,128}\\.(m3u8|ts)$")
        private val LIVE_PREFIX = Regex("/live/[A-Za-z0-9_-]+/")
        private val MEDIA_HOSTS = setOf("hlscdn.liangtv.cn", "txlivecdn.liangtv.cn")
        private const val DECRYPT_CACHE_TTL_MS = 120000L
        private const val DECRYPT_CACHE_MAX = 40
        private val API_HEADERS = mapOf(
            "User-Agent" to HlsProxy.BROWSER_UA,
            "Content-Type" to "application/x-www-form-urlencoded; charset=UTF-8",
            "Referer" to "https://tv.gxtv.cn/",
            "Origin" to "https://tv.gxtv.cn",
        )
        private val MEDIA_HEADERS = mapOf(
            "Referer" to "https://tv.gxtv.cn/",
            "Origin" to "https://tv.gxtv.cn",
        )
        private val API_BODY =
            "loadFlag=false&pageNo=1&pageSize=1000&liveMethod=0&deptId=$DEPT_ID&platformId=$PLATFORM_ID"

        fun validateUrl(raw: String): String {
            val u = try {
                URL(raw.trim())
            } catch (e: Exception) {
                throw ApiError(403, "广西广电返回了无效媒体地址")
            }
            if (u.protocol != "https" ||
                !u.userInfo.isNullOrEmpty() ||
                u.port != -1 ||
                u.ref != null ||
                !MEDIA_HOSTS.contains(u.host.lowercase()) ||
                !MEDIA_PATH.matches(u.path)
            ) {
                throw ApiError(403, "广西广电返回了非官方媒体地址")
            }
            return u.toString()
        }
    }

    override val module: String = "guangxi"

    private val proxy = HlsProxy(module, { validateUrl(it) }, upstreamHeaders = { MEDIA_HEADERS })
    private val apiCache = ConcurrentHashMap<String, Pair<String, Long>>()
    private val keyByPrefix = ConcurrentHashMap<String, Pair<String, String>>()
    private val decryptCache = ConcurrentHashMap<String, Pair<ByteArray, Long>>()
    @Volatile
    private var apiNextFetch = 0L
    private val apiLock = Any()

    private fun refreshChannelList() {
        val res = HttpUtil.request(API, "POST", API_HEADERS, API_BODY.toByteArray(Charsets.UTF_8), 10000, false)
        if (res.status != 200) throw RuntimeException("广西广电接口 HTTP ${res.status}")
        val data = try {
            JSONObject(res.text())
        } catch (e: Exception) {
            throw RuntimeException("广西广电接口没有返回有效 JSON")
        }
        val rows = data.optJSONObject("data")?.optJSONArray("rows")
            ?: throw RuntimeException("广西广电接口没有返回频道列表")
        val next = ConcurrentHashMap<String, Pair<String, Long>>()
        val keys = ConcurrentHashMap<String, Pair<String, String>>()
        val expires = System.currentTimeMillis() + API_TTL_MS
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: continue
            val id = row.optString("id")
            val url = row.optString("encodeM3u8")
            if (id.isNotEmpty() && url.isNotEmpty()) {
                next[id] = url to expires
                val prefix = LIVE_PREFIX.find(url)?.value
                val customId = row.optString("encodingId").trim()
                val contentId = row.optString("encodingKey").trim()
                if (prefix != null && customId.isNotEmpty() && contentId.isNotEmpty()) {
                    keys[prefix] = customId to contentId
                }
            }
        }
        apiCache.clear()
        apiCache.putAll(next)
        keyByPrefix.clear()
        keyByPrefix.putAll(keys)
        decryptCache.clear()
        apiNextFetch = System.currentTimeMillis() + API_REFRESH_MS
    }

    private fun resolve(vodId: String): String {
        val now = System.currentTimeMillis()
        apiCache[vodId]?.let { if (it.second > now) return validateUrl(it.first) }
        if (now >= apiNextFetch) {
            synchronized(apiLock) {
                if (System.currentTimeMillis() >= apiNextFetch) refreshChannelList()
            }
        }
        val hit = apiCache[vodId] ?: throw RuntimeException("广西广电没有该频道的播放地址：$vodId")
        return validateUrl(hit.first)
    }

    override fun getPlaylist(baseUrl: String, params: Map<String, String>): PlaylistResult {
        val vodId = params["vodId"].orEmpty()
        if (CHANNELS.none { it.vodId == vodId }) throw ApiError(403, "广西频道不存在")
        return proxy.getPlaylist(baseUrl, vodId, resolve = { resolve(vodId) })
    }

    private fun findCredentials(url: String): Pair<String, String>? {
        val path = try { URL(url).path } catch (e: Exception) { return null }
        return keyByPrefix.entries.firstOrNull { path.startsWith(it.key) }?.value
    }

    override fun getSegment(params: Map<String, String>, range: String?): SegmentResult {
        // 始终拉取完整分片再解密，Range 在解密后的明文上裁剪，避免破坏 PES 边界
        val data = proxy.getSegment(params, null)
        val encoded = params["u"] ?: return SegmentRange.slice(data.body, range)
        val url = try { HlsProxy.decodeB64Url(encoded) } catch (e: Exception) { return SegmentRange.slice(data.body, range) }
        val credentials = findCredentials(url)
        if (credentials == null || data.contentType.contains("mpegurl", true)) {
            return SegmentRange.slice(data.body, range)
        }
        val now = System.currentTimeMillis()
        val body = decryptCache[url]?.let { if (it.second > now) it.first else null }
            ?: ArcvideoDecrypt.decryptArcvideoTs(data.body, credentials.first, credentials.second).also { plain ->
                if (decryptCache.size >= DECRYPT_CACHE_MAX) {
                    val it = decryptCache.entries.iterator()
                    while (it.hasNext()) {
                        if (it.next().value.second <= now) it.remove()
                    }
                    while (decryptCache.size >= DECRYPT_CACHE_MAX) {
                        val oldest = decryptCache.entries.iterator()
                        if (!oldest.hasNext()) break
                        oldest.next()
                        oldest.remove()
                    }
                }
                decryptCache[url] = plain to (now + DECRYPT_CACHE_TTL_MS)
            }
        return SegmentRange.slice(body, range)
    }
}
