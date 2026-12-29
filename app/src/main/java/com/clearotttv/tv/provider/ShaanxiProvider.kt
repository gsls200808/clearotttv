package com.clearotttv.tv.provider

import org.json.JSONObject
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

data class ShaanxiChannel(
    val ref: String,
    val name: String,
    val key: String,
)

/** 陕西广电 8 路：官网 AES-128-CBC 加密目录 + 随机流名轮换，清单与分片全代理，对应 NestJS src/shaanxi/shaanxi.service.ts */
class ShaanxiProvider : TvProvider {

    companion object {
        private const val LIVE_PAGE = "http://live.snrtv.com/"
        private const val CATALOG_URL = "https://toutiao.cnwest.com/static/v1/group/stream.js"
        private const val MEDIA_HOST = "stream.snrtv.com"
        private const val CATALOG_REFRESH_MS = 5 * 60 * 1000L
        private const val CATALOG_RETRY_MS = 30 * 1000L
        private const val CATALOG_HARD_TTL_MS = 24 * 60 * 60 * 1000L
        private const val MANIFEST_ATTEMPT_MS = 3000
        private const val MANIFEST_ATTEMPTS = 3
        private const val UA =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36"
        private val TV_RE = Regex("\\bvar\\s+sTV\\s*=\\s*\"([A-Za-z0-9+/=]+)\"")
        private val RADIO_RE = Regex("\\bvar\\s+sRadio\\s*=\\s*\"([A-Za-z0-9+/=]+)\"")
        private val ASSET_PATH_RE = Regex("^/[A-Za-z0-9][A-Za-z0-9_-]{0,63}\\.(?:m3u8|ts)$")
        private const val MAX_RESPONSE_SIZE = 1024 * 1024
        private const val MAX_SEGMENT_BYTES = 8 * 1024 * 1024
        private const val SEGMENT_CACHE_TTL_MS = 120_000L
        private const val SEGMENT_CACHE_MAX = 40

        val CHANNELS = listOf(
            ShaanxiChannel("satellite", "陕西卫视", "star"),
            ShaanxiChannel("news", "陕西新闻资讯频道", "1"),
            ShaanxiChannel("urban-youth", "陕西都市青春频道", "2"),
            ShaanxiChannel("silver-age", "陕西银龄频道", "3"),
            ShaanxiChannel("qinqiang", "陕西秦腔频道", "5"),
            ShaanxiChannel("sports-leisure", "陕西体育休闲频道", "7"),
            ShaanxiChannel("nonglin", "农林卫视", "nl"),
            ShaanxiChannel("mobile", "陕西移动电视", "11"),
        )
        val TV_CHANNELS = CHANNELS.map { TvChannel("shaanxi", it.ref, it.name, "陕西广电") }
        private val CHANNEL_BY_REF = CHANNELS.associateBy { it.ref }

        /** 媒体地址白名单：只认 stream.snrtv.com 根目录下的清单与分片 */
        fun officialAssetUrl(raw: String): String {
            val u = try {
                URL(raw.trim())
            } catch (e: Exception) {
                throw ApiError(403, "陕西广电返回了无效媒体地址")
            }
            val ok = (u.protocol == "https" || u.protocol == "http") &&
                u.host == MEDIA_HOST &&
                u.userInfo.isNullOrEmpty() &&
                (u.port == -1 || u.port == 80 || u.port == 443) &&
                u.ref.isNullOrEmpty() &&
                ASSET_PATH_RE.matches(u.path)
            if (!ok) throw ApiError(403, "陕西广电返回了非官方媒体地址")
            return u.toString()
        }

        /** stream.js → 频道键到当前清单地址；只收频道表里的八路 */
        private fun decodeCatalog(script: String): Map<String, String> {
            val tv = TV_RE.find(script)?.groupValues?.get(1).orEmpty()
            val radio = RADIO_RE.find(script)?.groupValues?.get(1).orEmpty()
            if (tv.length < 32 || radio.length < 16) {
                throw RuntimeException("陕西广电频道目录格式已变化")
            }
            val plain = try {
                val cipher = Cipher.getInstance("AES/CBC/NoPadding")
                cipher.init(
                    Cipher.DECRYPT_MODE,
                    SecretKeySpec(tv.substring(0, 16).toByteArray(Charsets.UTF_8), "AES"),
                    IvParameterSpec(radio.substring(0, 16).toByteArray(Charsets.UTF_8)),
                )
                String(cipher.doFinal(HttpUtil.b64Decode(tv.substring(16))), Charsets.UTF_8)
                    .trimEnd(0.toChar())
            } catch (e: Exception) {
                throw RuntimeException("陕西广电频道目录解密失败")
            }
            val data = try {
                JSONObject(plain)
            } catch (e: Exception) {
                throw RuntimeException("陕西广电频道目录解密失败")
            }
            val group = data.optJSONObject("sxbc") ?: throw RuntimeException("陕西广电频道目录里没有电视分组")
            val urls = LinkedHashMap<String, String>()
            for (channel in CHANNELS) {
                val url = group.optJSONObject(channel.key)?.optString("m3u8").orEmpty()
                if (url.isEmpty()) continue
                try {
                    val checked = officialAssetUrl(url)
                    if (checked.lowercase().endsWith(".m3u8")) urls[channel.key] = checked
                } catch (e: Exception) {
                    // 单路异常跳过
                }
            }
            if (urls.isEmpty()) throw RuntimeException("陕西广电频道目录里没有可用的电视频道")
            return urls
        }

        /** 清单请求地址加秒级时间戳参数，重试时换值以避开卡顿的边缘节点 */
        private fun manifestRequestUrl(streamUrl: String, now: Long, attempt: Int = 0): String {
            val base = officialAssetUrl(streamUrl).substringBefore('?')
            val stamp = "${now / 1000}${if (attempt > 0) "-$attempt" else ""}"
            return "$base?_=$stamp"
        }

        private fun requestText(url: String, headers: Map<String, String>, timeoutMs: Int = 15000): String {
            val res = try {
                HttpUtil.request(url, "GET", mapOf("User-Agent" to UA) + headers, null, timeoutMs, false)
            } catch (e: SocketTimeoutException) {
                throw RuntimeException("upstream timeout")
            }
            if (res.status in 300..399) {
                throw RuntimeException("陕西广电上游重定向到 ${res.header("Location").orEmpty()}")
            }
            if (res.status !in 200..299) throw RuntimeException("陕西广电上游 HTTP ${res.status}")
            if (res.body.size > MAX_RESPONSE_SIZE) throw RuntimeException("陕西广电上游响应过大")
            return res.text()
        }

        private fun requestMedia(url: String, timeoutMs: Int = 15000): ByteArray {
            val res = HttpUtil.request(url, "GET", mapOf("User-Agent" to UA), null, timeoutMs, false)
            if (res.status !in 200..299) throw RuntimeException("陕西广电直播 HTTP ${res.status}")
            if (res.body.size > MAX_SEGMENT_BYTES) throw RuntimeException("陕西广电响应过大")
            return res.body
        }

        private fun encodeB64Url(s: String): String =
            HttpUtil.b64UrlEncode(s.toByteArray(Charsets.UTF_8))

        private fun decodeB64Url(s: String): String =
            String(HttpUtil.b64UrlDecode(s), Charsets.UTF_8)

        private fun segUrl(base: String, absolute: String): String =
            "$base/api/shaanxi/seg?u=${encodeB64Url(absolute)}&b=${encodeB64Url(base)}"
    }

    override val module: String = "shaanxi"

    private data class Catalog(
        val urls: Map<String, String>,
        val loadedAt: Long = 0L,
        val refreshAt: Long = 0L,
        val hardExpiresAt: Long = 0L,
        val retryAt: Long = 0L,
    )
    @Volatile
    private var catalog: Catalog? = null
    private val catalogLock = Any()
    private val mediaCache = ConcurrentHashMap<String, Pair<ByteArray, Long>>()

    private fun loadCatalog(): Map<String, String> =
        decodeCatalog(requestText(CATALOG_URL, mapOf("Accept" to "*/*", "Referer" to LIVE_PAGE)))

    private fun catalogUrls(now: Long, force: Boolean = false): Map<String, String> {
        val hit = catalog
        val backingOff = hit != null && hit.retryAt > now && hit.hardExpiresAt > now
        val fresh = if (force) {
            hit != null && (hit.loadedAt > now - CATALOG_RETRY_MS || backingOff)
        } else {
            hit != null && (hit.refreshAt > now || backingOff)
        }
        if (fresh) return hit!!.urls
        return synchronized(catalogLock) {
            val t = System.currentTimeMillis()
            val current = catalog
            val backOffNow = current != null && current.retryAt > t && current.hardExpiresAt > t
            val freshNow = if (force) {
                current != null && (current.loadedAt > t - CATALOG_RETRY_MS || backOffNow)
            } else {
                current != null && (current.refreshAt > t || backOffNow)
            }
            if (freshNow) {
                current!!.urls
            } else {
                try {
                    val urls = loadCatalog()
                    catalog = Catalog(
                        urls,
                        loadedAt = t,
                        refreshAt = t + CATALOG_REFRESH_MS,
                        hardExpiresAt = t + CATALOG_HARD_TTL_MS,
                        retryAt = 0L,
                    )
                    urls
                } catch (e: Exception) {
                    if (current == null || current.hardExpiresAt <= t) throw e
                    catalog = current.copy(retryAt = t + CATALOG_RETRY_MS)
                    current.urls
                }
            }
        }
    }

    private fun streamUrlFor(channel: ShaanxiChannel, now: Long, force: Boolean = false): String =
        catalogUrls(now, force)[channel.key]
            ?: throw RuntimeException("${channel.name}当前不在官网直播目录里")

    private fun requestManifest(streamUrl: String, now: Long, timeoutMs: Int = 15000): Pair<String, String> {
        for (attempt in 0 until MANIFEST_ATTEMPTS) {
            val last = attempt == MANIFEST_ATTEMPTS - 1
            val url = manifestRequestUrl(streamUrl, now, attempt)
            val limit = if (last) timeoutMs else minOf(MANIFEST_ATTEMPT_MS, timeoutMs)
            val text = try {
                requestText(url, mapOf("Accept" to "*/*"), limit)
            } catch (e: Exception) {
                if (!last && e.message == "upstream timeout") continue
                throw e
            }
            if (!text.trimStart().startsWith("#EXTM3U")) throw RuntimeException("陕西广电直播清单不是 HLS")
            return url to text
        }
        throw RuntimeException("陕西广电直播清单获取失败")
    }

    private fun currentManifest(channel: ShaanxiChannel, now: Long): Pair<String, String> {
        val streamUrl = streamUrlFor(channel, now)
        return try {
            requestManifest(streamUrl, now)
        } catch (e: Exception) {
            val fresh = try {
                streamUrlFor(channel, now, true)
            } catch (ignore: Exception) {
                streamUrl
            }
            if (fresh == streamUrl) throw e
            requestManifest(fresh, now)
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
        val channel = CHANNEL_BY_REF[params["vodId"].orEmpty()] ?: throw ApiError(403, "陕西频道不存在")
        val manifest = currentManifest(channel, System.currentTimeMillis())
        val text = manifest.second
        if (!text.contains("#EXTINF:") && !text.contains("#EXT-X-STREAM-INF:")) {
            throw RuntimeException("官方没有返回直播媒体清单")
        }
        return PlaylistResult.M3u8(rewritePlaylist(text, manifest.first, getBaseUrl(baseUrl)))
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
