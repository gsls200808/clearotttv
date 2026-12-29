package com.clearotttv.tv.provider

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

data class JlntvChannel(
    val vodId: String,
    val broadcastId: String,
    val rawName: String,
    val name: String,
    val url: String? = null,
)

/**
 * 吉林广电（吉祥新闻网），对应 NestJS src/jlntv/jlntv.service.ts。
 * 6 路省级频道由 /broadcast/list 返回 XXTEA 加密的带 txSecret/txTime 动态地址，
 * 9 路地方台为固定直链；清单与媒体统一走本地代理，主机白名单校验避免开放代理。
 */
class JlntvProvider : TvProvider {

    companion object {
        val SOURCE = listOf(
            JlntvChannel("satellite", "1531", "吉林卫视", "吉林卫视"),
            JlntvChannel("city", "1532", "都市频道", "吉林都市"),
            JlntvChannel("life", "1534", "生活频道", "吉林生活"),
            JlntvChannel("movies", "1535", "影视频道", "吉林影视"),
            JlntvChannel("rural", "1536", "乡村频道", "吉林乡村"),
            JlntvChannel("variety-culture", "1538", "综艺·文化频道", "吉林综艺文化"),
            JlntvChannel("changchun", "812402", "长春综合", "长春综合", "https://stream2.jlntv.cn/jlcc/sd/live.m3u8"),
            JlntvChannel("jilin-city", "812373", "吉林新闻综合", "吉林新闻综合", "https://stream2.jlntv.cn/jilin1/sd/live.m3u8"),
            JlntvChannel("siping", "812374", "四平新闻综合", "四平新闻综合", "https://stream2.jlntv.cn/sptv/sd/live.m3u8"),
            JlntvChannel("liaoyuan", "812376", "辽源新闻综合", "辽源新闻综合", "https://stream2.jlntv.cn/liaoyuan1/sd/live.m3u8"),
            JlntvChannel("tonghua", "812379", "通化新闻综合", "通化新闻综合", "https://live-master.jlntv.cn/thhd/sd/live.m3u8"),
            JlntvChannel("baishan", "812383", "白山新闻综合", "白山新闻综合", "https://stream2.jlntv.cn/baishan1/sd/live.m3u8"),
            JlntvChannel("baicheng", "812380", "白城新闻综合", "白城新闻综合", "https://stream2.jlntv.cn/baicheng1/sd/live.m3u8"),
            JlntvChannel("songyuan", "812382", "松原新闻综合", "松原新闻综合", "https://stream2.jlntv.cn/sytv/sd/live.m3u8"),
            JlntvChannel("yanbian", "812244", "延边卫视", "延边卫视", "https://stream2.jlntv.cn/jlyb/sd/live.m3u8"),
        )

        val CHANNELS = SOURCE.map { TvChannel("jlntv", it.vodId, it.name, "吉林广电") }

        private val CHANNEL_BY_VOD = SOURCE.associateBy { it.vodId }

        private const val API_ORIGIN = "https://clientapi.jlntv.cn"
        private const val BROADCAST_LIST_PATH = "/broadcast/list?page=1&size=10000&type=1"
        private const val XXTEA_KEY = "5b28bae827e651b3"
        private const val DELTA = -1640531527 // 0x9e3779b9
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
        private const val DYNAMIC_MEDIA_HOST = "hls.avap.jilintv.cn"
        private val MEDIA_HOSTS = setOf(
            DYNAMIC_MEDIA_HOST,
            "stream2.jlntv.cn",
            "live-master.jlntv.cn",
        )
        private const val MAX_RESPONSE_SIZE = 2 * 1024 * 1024
        private const val MIN_TOKEN_LIFETIME_MS = 60_000L
        private const val API_CACHE_MS = 45_000L
        private const val SEGMENT_CACHE_TTL_MS = 120_000L
        private const val SEGMENT_CACHE_MAX = 40

        private val URI_ATTR_RE = Regex("URI=\"([^\"]+)\"")
        private val BASE64_RE = Regex("^[A-Za-z\\d+/]+={0,2}$")
        private val DYNAMIC_PATH_RE = Regex("^/zqvk7vpj/channel/[a-z\\d]+/index\\.m3u8$", RegexOption.IGNORE_CASE)

        private fun toUint32Array(bytes: ByteArray, includeLength: Boolean): IntArray {
            val length = (bytes.size + 3) / 4
            val result = IntArray(length + if (includeLength) 1 else 0)
            for (i in bytes.indices) {
                result[i ushr 2] = result[i ushr 2] or ((bytes[i].toInt() and 0xFF) shl ((i and 3) shl 3))
            }
            if (includeLength) result[length] = bytes.size
            return result
        }

        private fun toBytes(values: IntArray, includeLength: Boolean): ByteArray {
            var length = values.size * 4
            if (includeLength) {
                val declared = values[values.size - 1]
                length -= 4
                if (declared < length - 3 || declared > length) {
                    throw RuntimeException("吉林广电接口解密长度无效")
                }
                length = declared
            }
            val result = ByteArray(length)
            for (i in 0 until length) {
                result[i] = (values[i ushr 2] ushr ((i and 3) shl 3)).toByte()
            }
            return result
        }

        private fun mx(sum: Int, y: Int, z: Int, p: Int, e: Int, key: IntArray): Int =
            (((z ushr 5) xor (y shl 2)) + ((y ushr 3) xor (z shl 4))) xor
                ((sum xor y) + (key[(p and 3) xor e] xor z))

        /** 官网响应是 JSON 包裹的 XXTEA 密文，只解包为数据，不执行响应内容 */
        private fun decryptJlntvResponse(text: String): JSONObject {
            val envelope = try {
                JSONTokener(text).nextValue()
            } catch (e: Exception) {
                throw RuntimeException("吉林广电接口返回了无效 JSON")
            }
            val ciphertext = if (envelope is JSONObject && !envelope.has("code")) {
                envelope.opt("data")
            } else {
                envelope
            }
            if (ciphertext !is String || !BASE64_RE.matches(ciphertext)) {
                throw RuntimeException("吉林广电接口没有返回有效密文")
            }
            val cipherBytes = HttpUtil.b64Decode(ciphertext)
            if (cipherBytes.isEmpty() || cipherBytes.size % 4 != 0) {
                throw RuntimeException("吉林广电接口密文长度无效")
            }
            val values = toUint32Array(cipherBytes, false)
            val key = toUint32Array(XXTEA_KEY.toByteArray(Charsets.UTF_8), false)
            val last = values.lastIndex
            var y = values[0]
            var sum = (6 + 52 / values.size) * DELTA
            while (sum != 0) {
                val e = (sum ushr 2) and 3
                for (p in last downTo 1) {
                    val z = values[p - 1]
                    y = values[p] - mx(sum, y, z, p, e, key)
                    values[p] = y
                }
                val z = values[last]
                y = values[0] - mx(sum, y, z, 0, e, key)
                values[0] = y
                sum -= DELTA
            }
            val payload = try {
                JSONObject(String(toBytes(values, true), Charsets.UTF_8))
            } catch (e: Exception) {
                throw RuntimeException("吉林广电接口解密失败")
            }
            if (payload.optInt("code") != 0) {
                throw RuntimeException("吉林广电接口请求失败：${payload.optString("message")}")
            }
            return payload
        }

        /** 全代理登记清单、分片前执行，拒绝任意外部回源 */
        private fun officialAssetUrl(raw: String): String {
            val u = try {
                URL(raw.trim())
            } catch (e: Exception) {
                throw ApiError(403, "invalid url")
            }
            if (u.protocol != "https" ||
                !u.userInfo.isNullOrEmpty() ||
                u.host.lowercase() !in MEDIA_HOSTS
            ) {
                throw ApiError(403, "吉林广电返回了非官方媒体地址")
            }
            return u.toString()
        }

        private fun officialHlsUrl(raw: String): String {
            val url = officialAssetUrl(raw)
            if (!URL(url).path.lowercase().endsWith(".m3u8")) {
                throw ApiError(403, "吉林广电返回的不是 HLS 地址")
            }
            return url
        }

        private fun validateDynamicStreamUrl(raw: String): String {
            val urlStr = officialHlsUrl(raw)
            val u = URL(urlStr)
            if (!u.host.equals(DYNAMIC_MEDIA_HOST, ignoreCase = true) ||
                !u.ref.isNullOrEmpty() ||
                !DYNAMIC_PATH_RE.matches(u.path)
            ) {
                throw RuntimeException("吉林广电返回了非官方动态媒体地址")
            }
            val query = u.query.orEmpty()
            if (query.isEmpty()) throw RuntimeException("吉林广电没有返回完整的 CDN 鉴权参数")
            val params = LinkedHashMap<String, ArrayList<String>>()
            for (pair in query.split('&')) {
                if (pair.isEmpty()) continue
                val idx = pair.indexOf('=')
                val k = if (idx < 0) pair else pair.substring(0, idx)
                val v = if (idx < 0) "" else pair.substring(idx + 1)
                params.getOrPut(k) { ArrayList() }.add(v)
            }
            val secrets = params["txSecret"]
            val times = params["txTime"]
            if (params.keys.any { it != "txSecret" && it != "txTime" } ||
                secrets == null || secrets.size != 1 ||
                times == null || times.size != 1 ||
                !Regex("^[a-f\\d]{32}$", RegexOption.IGNORE_CASE).matches(secrets[0]) ||
                !Regex("^[a-f\\d]{8,16}$", RegexOption.IGNORE_CASE).matches(times[0])
            ) {
                throw RuntimeException("吉林广电没有返回完整的 CDN 鉴权参数")
            }
            val expiresAt = times!![0].toLong(16) * 1000L
            if (expiresAt <= System.currentTimeMillis() + MIN_TOKEN_LIFETIME_MS) {
                throw RuntimeException("吉林广电返回的 CDN 鉴权已经过期")
            }
            return urlStr
        }

        private fun encodeB64Url(s: String): String =
            HttpUtil.b64UrlEncode(s.toByteArray(Charsets.UTF_8))

        private fun decodeB64Url(s: String): String =
            String(HttpUtil.b64UrlDecode(s), Charsets.UTF_8)

        private fun segUrl(base: String, absolute: String): String =
            "$base/api/jlntv/seg?u=${encodeB64Url(absolute)}&b=${encodeB64Url(base)}"
    }

    override val module: String = "jlntv"

    @Volatile
    private var apiCache: Pair<String, Long>? = null
    private val apiLock = Any()
    private val segmentCache = ConcurrentHashMap<String, Pair<ByteArray, Long>>()

    private fun signedList(): String {
        apiCache?.let { if (it.second > System.currentTimeMillis()) return it.first }
        return synchronized(apiLock) {
            apiCache?.let { if (it.second > System.currentTimeMillis()) return@synchronized it.first }
            val res = HttpUtil.get(
                API_ORIGIN + BROADCAST_LIST_PATH,
                headers = mapOf(
                    "User-Agent" to UA,
                    "Accept" to "application/json, text/plain, */*",
                    "Client-Type" to "web",
                ),
                timeoutMs = 15000,
            )
            if (res.status !in 200..299) throw RuntimeException("吉林广电接口 HTTP ${res.status}")
            val text = res.text()
            apiCache = text to (System.currentTimeMillis() + API_CACHE_MS)
            text
        }
    }

    private fun resolveManifestUrl(vodId: String): String {
        val channel = CHANNEL_BY_VOD[vodId] ?: throw ApiError(403, "吉林频道不存在")
        channel.url?.let { return officialHlsUrl(it) }
        val payload = decryptJlntvResponse(signedList())
        val items = payload.optJSONArray("data") ?: JSONArray()
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val data = item.optJSONObject("data") ?: continue
            if (item.optString("id") == channel.broadcastId &&
                item.optString("contentType") == "tv" &&
                item.optString("title") == channel.rawName &&
                data.optString("indexId") == channel.broadcastId
            ) {
                return validateDynamicStreamUrl(data.optString("streamUrl"))
            }
        }
        throw RuntimeException("吉林广电没有返回指定电视频道")
    }

    private fun getBaseUrl(baseUrl: String): String = baseUrl.trimEnd('/')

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

    private fun upstreamGet(url: String): HttpUtil.Response {
        val res = HttpUtil.get(url, headers = mapOf("User-Agent" to UA), timeoutMs = 15000)
        if (res.body.size > MAX_RESPONSE_SIZE) throw RuntimeException("吉林广电响应过大")
        return res
    }

    override fun getPlaylist(baseUrl: String, params: Map<String, String>): PlaylistResult {
        val url = resolveManifestUrl(params["vodId"].orEmpty())
        val res = upstreamGet(url)
        if (res.status !in 200..299) throw RuntimeException("吉林广电直播清单 HTTP ${res.status}")
        val text = res.text()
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
            segmentCache[url]?.let { if (it.second > now) return SegmentResult(200, it.first) }
        }
        val res = upstreamGet(url)
        if (res.status !in 200..299) throw RuntimeException("吉林广电直播媒体 HTTP ${res.status}")
        if (isManifest) {
            val text = res.text()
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
            val body = if (base.isNotEmpty()) rewritePlaylist(text, url, base) else text
            return SegmentResult(
                200,
                body.toByteArray(Charsets.UTF_8),
                contentType = "application/vnd.apple.mpegurl; charset=utf-8",
            )
        }
        val body = res.body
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
