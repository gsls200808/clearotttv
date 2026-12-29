package com.clearotttv.tv.provider

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

data class NmtvChannel(
    val vodId: String,
    val upstreamId: Int,
    val rawName: String,
    val name: String,
    val fallbackUrl: String? = null,
)

/**
 * 内蒙古广播电视台「奔腾融媒」，对应 NestJS src/nmtv/nmtv.service.ts。
 * 20 路频道：POST XXTEA 加密接口动态取流，防盗链 Referer，仅 play1-qk 允许 http 备用入口；
 * 清单与媒体统一本地代理，主机白名单与路径校验避免开放代理。
 */
class NmtvProvider : TvProvider {

    companion object {
        val SOURCE = listOf(
            NmtvChannel("satellite", 3845522, "内蒙古卫视", "内蒙古卫视"),
            NmtvChannel("mongolian-satellite", 2315, "内蒙古蒙古语卫视", "内蒙古蒙古语卫视"),
            NmtvChannel("news-general", 2316, "新闻综合", "内蒙古新闻综合"),
            NmtvChannel("economy-life", 2317, "经济生活", "内蒙古经济生活"),
            NmtvChannel("kids", 2318, "少儿频道", "内蒙古少儿"),
            NmtvChannel("culture-sports", 2319, "文体娱乐", "内蒙古文体娱乐"),
            NmtvChannel("agriculture", 2320, "农牧频道", "内蒙古农牧"),
            NmtvChannel(
                "mongolian-culture", 2321, "内蒙古蒙古语文化频道", "内蒙古蒙古语文化频道",
                "http://play1-qk.nmtv.cn/live/1769652109096027.m3u8",
            ),
            NmtvChannel("hohhot", 2331, "呼和浩特", "呼和浩特"),
            NmtvChannel("baotou", 2358, "包头", "包头"),
            NmtvChannel("wuhai", 2355, "乌海", "乌海"),
            NmtvChannel("chifeng", 2351, "赤峰", "赤峰"),
            NmtvChannel("hulunbuir", 2356, "呼伦贝尔", "呼伦贝尔"),
            NmtvChannel("hinggan", 2357, "兴安盟", "兴安盟"),
            NmtvChannel("tongliao", 2353, "通辽", "通辽"),
            NmtvChannel("xilingol", 2346, "锡林郭勒", "锡林郭勒"),
            NmtvChannel("ulanqab", 2354, "乌兰察布", "乌兰察布"),
            NmtvChannel("ordos", 2349, "鄂尔多斯", "鄂尔多斯"),
            NmtvChannel("bayannur", 2348, "巴彦淖尔", "巴彦淖尔"),
            NmtvChannel("alxa", 2347, "阿拉善", "阿拉善"),
        )

        val CHANNELS = SOURCE.map { TvChannel("nmtv", it.vodId, it.name, "内蒙古广电") }

        private val CHANNEL_BY_VOD = SOURCE.associateBy { it.vodId }
        private val UPSTREAM_IDS = SOURCE.map { it.upstreamId }.toSet()

        private const val NMTV_API = "https://api-bt.nmtv.cn/broadcast/list"
        private const val NMTV_API_KEY = "5b28bae827e651b3"
        private const val DELTA = -1640531527 // 0x9e3779b9
        private const val REFERER = "https://www.nmtv.cn/"
        private const val NMTV_PAGE = "https://www.nmtv.cn/liveTv"
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
        private const val MAX_API_BYTES = 2 * 1024 * 1024
        private const val CHANNEL_LIST_TTL_MS = 30_000L
        private const val SEGMENT_CACHE_TTL_MS = 120_000L
        private const val SEGMENT_CACHE_MAX = 40
        private val MEDIA_HOSTS = setOf("play1-qk.nmtv.cn", "livestream-bt.nmtv.cn")
        private val ASSET_PATH_RE = Regex("^/(?:live|nmtv)/[A-Za-z0-9_./-]+$")
        private val BASE64_RE = Regex("^[A-Za-z\\d+/]+={0,2}$")
        private val URI_ATTR_RE = Regex("URI=\"([^\"]+)\"")

        private fun toWords(bytes: ByteArray, includeLength: Boolean): IntArray {
            val size = (bytes.size + 3) / 4
            val words = IntArray(size + if (includeLength) 1 else 0)
            for (i in bytes.indices) {
                words[i ushr 2] = words[i ushr 2] or ((bytes[i].toInt() and 0xFF) shl ((i and 3) shl 3))
            }
            if (includeLength) words[size] = bytes.size
            return words
        }

        private fun toBytes(words: IntArray, includeLength: Boolean): ByteArray {
            var size = words.size shl 2
            if (includeLength) {
                val expected = words[words.size - 1]
                size -= 4
                if (expected < size - 3 || expected > size) {
                    throw RuntimeException("内蒙古广电接口数据解密失败")
                }
                size = expected
            }
            val bytes = ByteArray(size)
            for (i in 0 until size) {
                bytes[i] = (words[i ushr 2] ushr ((i and 3) shl 3)).toByte()
            }
            return bytes
        }

        private fun xxteaKey(): IntArray = toWords(NMTV_API_KEY.toByteArray(Charsets.UTF_8), false).copyOf(4)

        private fun encryptBase64(value: String): String {
            val data = value.toByteArray(Charsets.UTF_8)
            if (data.isEmpty()) return ""
            val words = toWords(data, true)
            val key = xxteaKey()
            val last = words.lastIndex
            var y = words[0]
            var z = words[last]
            var sum = 0
            var rounds = 6 + 52 / words.size
            while (rounds-- > 0) {
                sum += DELTA
                val e = (sum ushr 2) and 3
                for (p in 0 until last) {
                    y = words[p + 1]
                    val mix = (((z ushr 5) xor (y shl 2)) + ((y ushr 3) xor (z shl 4))) xor
                        ((sum xor y) + (key[(p and 3) xor e] xor z))
                    z = words[p] + mix
                    words[p] = z
                }
                y = words[0]
                val mix = (((z ushr 5) xor (y shl 2)) + ((y ushr 3) xor (z shl 4))) xor
                    ((sum xor y) + (key[(last and 3) xor e] xor z))
                z = words[last] + mix
                words[last] = z
            }
            return HttpUtil.b64Encode(toBytes(words, false))
        }

        private fun decryptBase64(value: String): String {
            if (!BASE64_RE.matches(value)) throw RuntimeException("内蒙古广电接口没有返回有效密文")
            val data = HttpUtil.b64Decode(value)
            if (data.isEmpty()) return ""
            val words = toWords(data, false)
            val key = xxteaKey()
            val last = words.lastIndex
            var y = words[0]
            var z = words[last]
            var sum = (6 + 52 / words.size) * DELTA
            while (sum != 0) {
                val e = (sum ushr 2) and 3
                for (p in last downTo 1) {
                    z = words[p - 1]
                    val mix = (((z ushr 5) xor (y shl 2)) + ((y ushr 3) xor (z shl 4))) xor
                        ((sum xor y) + (key[(p and 3) xor e] xor z))
                    y = words[p] - mix
                    words[p] = y
                }
                z = words[last]
                val mix = (((z ushr 5) xor (y shl 2)) + ((y ushr 3) xor (z shl 4))) xor
                    ((sum xor y) + (key[e] xor z))
                y = words[0] - mix
                words[0] = y
                sum -= DELTA
            }
            return String(toBytes(words, true), Charsets.UTF_8)
        }

        private fun parsePortalResponse(text: String): JSONArray {
            val envelope = try {
                JSONTokener(text).nextValue()
            } catch (e: Exception) {
                throw RuntimeException("内蒙古广电频道接口没有返回有效 JSON")
            }
            val obj = if (envelope is String) {
                try {
                    JSONObject(decryptBase64(envelope))
                } catch (e: Exception) {
                    throw RuntimeException("内蒙古广电频道数据不是有效 JSON")
                }
            } else {
                envelope as? JSONObject ?: throw RuntimeException("内蒙古广电频道接口没有返回有效列表")
            }
            val data = obj.optJSONArray("data")
            if (obj.optInt("code") != 0 || data == null) {
                throw RuntimeException("内蒙古广电频道接口没有返回有效列表")
            }
            return data
        }

        /** 全代理登记清单、分片前执行，拒绝任意外部回源；仅 play1-qk 允许 http 备用入口 */
        private fun officialAssetUrl(raw: String): String {
            val u = try {
                URL(raw.trim())
            } catch (e: Exception) {
                throw ApiError(403, "invalid url")
            }
            val plainFallback = u.host.equals("play1-qk.nmtv.cn", ignoreCase = true) && u.protocol == "http"
            val secureMedia = u.host.lowercase() in MEDIA_HOSTS && u.protocol == "https"
            if (!u.userInfo.isNullOrEmpty() ||
                u.port != -1 ||
                (!plainFallback && !secureMedia) ||
                !ASSET_PATH_RE.matches(u.path)
            ) {
                throw ApiError(403, "内蒙古广电返回了非官方媒体地址")
            }
            return u.toString()
        }

        private fun officialHlsUrl(raw: String): String {
            val url = officialAssetUrl(raw)
            if (!URL(url).path.lowercase().endsWith(".m3u8")) {
                throw ApiError(403, "内蒙古广电返回的不是 HLS 地址")
            }
            return url
        }

        private fun portalStream(entry: JSONObject): String? {
            val data = entry.optJSONObject("data")
            for (candidate in listOf(
                data?.optString("streamUrl"),
                entry.optString("streamUrl"),
                entry.optString("url"),
            )) {
                if (!candidate.isNullOrBlank()) return candidate
            }
            return null
        }

        /** 普通话卫视改过编号，旧 play1-qk 备用流实际是蒙古语卫视；只信唯一同名且编号自洽的条目 */
        private fun entryFor(channel: NmtvChannel, entries: JSONArray): JSONObject? {
            val matches = ArrayList<JSONObject>()
            for (i in 0 until entries.length()) {
                val item = entries.optJSONObject(i) ?: continue
                if (item.optString("title").trim() == channel.rawName) matches.add(item)
            }
            if (channel.vodId != "satellite") {
                return matches.firstOrNull { it.optString("id").toIntOrNull() == channel.upstreamId }
            }
            if (matches.size != 1) return null
            val entry = matches[0]
            val id = entry.optString("id").toIntOrNull() ?: return null
            val data = entry.optJSONObject("data")
            if (data != null && data.has("indexId") && data.optString("indexId").toIntOrNull() != id) return null
            if (id == channel.upstreamId) return entry
            if (id > 0 && data != null && data.has("indexId") && id !in UPSTREAM_IDS) return entry
            return null
        }

        private fun streamFor(channel: NmtvChannel, entries: JSONArray): String {
            val entry = entryFor(channel, entries) ?: throw RuntimeException("官网当前没有返回${channel.name}直播地址")
            val stream = portalStream(entry) ?: throw RuntimeException("官网当前没有返回${channel.name}直播地址")
            val urlStr = officialHlsUrl(stream)
            val u = URL(urlStr)
            val dynamic = u.host.equals("livestream-bt.nmtv.cn", ignoreCase = true)
            if ((!dynamic && channel.vodId == "satellite") ||
                (dynamic && u.path != "/nmtv/${entry.optString("id")}general.m3u8")
            ) {
                throw RuntimeException("内蒙古广电直播频道与请求不一致")
            }
            return urlStr
        }

        private fun encodeB64Url(s: String): String =
            HttpUtil.b64UrlEncode(s.toByteArray(Charsets.UTF_8))

        private fun decodeB64Url(s: String): String =
            String(HttpUtil.b64UrlDecode(s), Charsets.UTF_8)

        private fun segUrl(base: String, absolute: String): String =
            "$base/api/nmtv/seg?u=${encodeB64Url(absolute)}&b=${encodeB64Url(base)}"
    }

    override val module: String = "nmtv"

    @Volatile
    private var listCache: Pair<JSONArray, Long>? = null
    private val listLock = Any()
    private val segmentCache = ConcurrentHashMap<String, Pair<ByteArray, Long>>()

    private fun portalChannels(): JSONArray {
        listCache?.let { if (it.second > System.currentTimeMillis()) return it.first }
        return synchronized(listLock) {
            listCache?.let { if (it.second > System.currentTimeMillis()) return@synchronized it.first }
            val res = HttpUtil.request(
                NMTV_API,
                "POST",
                linkedMapOf(
                    "User-Agent" to UA,
                    "Referer" to NMTV_PAGE,
                    "Accept" to "application/json",
                    "Client-Type" to "web",
                    "Content-Type" to "application/json",
                    "Origin" to "https://www.nmtv.cn",
                ),
                encryptBase64("""{"type":1,"size":100}""").toByteArray(Charsets.UTF_8),
                15000,
            )
            if (res.status !in 200..299) throw RuntimeException("内蒙古广电请求 HTTP ${res.status}")
            if (res.body.size > MAX_API_BYTES) throw RuntimeException("内蒙古广电响应过大")
            val entries = parsePortalResponse(res.text())
            listCache = entries to (System.currentTimeMillis() + CHANNEL_LIST_TTL_MS)
            entries
        }
    }

    private fun resolveManifestUrl(vodId: String): String {
        val channel = CHANNEL_BY_VOD[vodId] ?: throw ApiError(403, "内蒙古频道不存在")
        return try {
            streamFor(channel, portalChannels())
        } catch (e: Exception) {
            channel.fallbackUrl?.let { officialHlsUrl(it) } ?: throw e
        }
    }

    private fun getBaseUrl(baseUrl: String): String = baseUrl.trimEnd('/')

    private fun upstreamGet(url: String): HttpUtil.Response {
        val res = HttpUtil.get(
            url,
            headers = mapOf("User-Agent" to UA, "Referer" to REFERER),
            timeoutMs = 15000,
        )
        if (res.status !in 200..299) throw RuntimeException("内蒙古广电请求 HTTP ${res.status}")
        return res
    }

    private fun rewritePlaylist(text: String, baseUrl: String, base: String): String {
        return text.split(Regex("\r?\n")).joinToString("\n") { line ->
            val t = line.trim()
            if (t.isEmpty()) return@joinToString line
            if (t.startsWith("#")) {
                line.replace(URI_ATTR_RE) { m ->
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
