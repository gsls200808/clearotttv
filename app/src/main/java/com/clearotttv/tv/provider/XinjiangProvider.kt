package com.clearotttv.tv.provider

import org.json.JSONObject
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

data class XinjiangChannel(
    val ref: String,
    val channelId: String,
    val callSign: String,
    val name: String,
    val path: String,
)

private data class ChannelEntry(val url: String, val title: String)
private data class ChannelCache(val urls: Map<String, ChannelEntry>, val refreshAt: Long = 0L, val retryAt: Long = 0L)
private data class SigningCache(val value: XinjiangSigningMaterial, val expiresAt: Long = 0L)
private data class ManifestResult(val body: ByteArray, val url: String)

/** 新疆广电「新疆网络广播电视台」五路：Nuxt 签名材料静态解析 + RSA/PoW 签名取流，清单与分片全代理，对应 NestJS src/xinjiang/xinjiang.service.ts */
class XinjiangProvider : TvProvider {

    companion object {
        private const val XINJIANG_PAGE = "https://xjtvs.com.cn/"
        private const val XINJIANG_API_ORIGIN = "https://slstapi.xjtvs.com.cn"
        private const val XINJIANG_CHANNEL_ENDPOINT = "/api/TVLiveV100/TVChannelList"
        private const val XINJIANG_TIMESTAMP_URL = "$XINJIANG_API_ORIGIN/api/Func/Timestamp?json=true"
        private const val MEDIA_HOST = "slstplay.xjtvs.com.cn"
        private val WEB_HOSTS = setOf("xjtvs.com.cn", "www.xjtvs.com.cn")
        private const val CHANNEL_CACHE_TTL_MS = 5 * 60 * 1000L
        private const val CHANNEL_RETRY_MS = 15 * 1000L
        private const val SIGNING_CACHE_TTL_MS = 6 * 60 * 60 * 1000L
        private const val MAX_RESPONSE_BYTES = 4 * 1024 * 1024
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36"
        private val PAGE_HEADERS = mapOf(
            "User-Agent" to UA, "Origin" to "https://www.xjtvs.com.cn", "Referer" to XINJIANG_PAGE,
        )
        private val AUTH_KEY_RE = Regex("^\\d{10}-\\d+-\\d+-[a-f0-9]{32}$", RegexOption.IGNORE_CASE)
        private val UUID_RE = Regex("^[a-f0-9]{8}-[a-f0-9]{4}-[1-5][a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}$", RegexOption.IGNORE_CASE)
        private const val SEGMENT_CACHE_TTL_MS = 120_000L
        private const val SEGMENT_CACHE_MAX = 40
        private const val MAX_SEGMENT_BYTES = 8 * 1024 * 1024

        // 参考项目注释标明 xjtv-4 新疆汉语综艺、xjtv-5 维吾尔语影视部分时段 IsForbidden=true / CDN 404，已剔除
        val CHANNELS = listOf(
            XinjiangChannel("xjtv-1", "1", "XJTV-1", "新疆卫视", "/xjtv1/xjtv1stream.m3u8"),
            XinjiangChannel("xjtv-2", "3", "XJTV-2", "维吾尔语新闻综合", "/xjtv2/xjtv2stream.m3u8"),
            XinjiangChannel("xjtv-3", "4", "XJTV-3", "哈萨克语新闻综合", "/xjtv3/xjtv3stream.m3u8"),
            XinjiangChannel("xjtv-7", "21", "XJTV-7", "新疆体育健康", "/xjtv10/xjtv10stream.m3u8"),
            XinjiangChannel("xjtv-8", "23", "XJTV-8", "新疆少儿", "/xjtv12/xjtv12stream.m3u8"),
        )
        val TV_CHANNELS = CHANNELS.map { TvChannel("xinjiang", it.ref, it.name, "新疆广电") }
        private val CHANNEL_BY_REF = CHANNELS.associateBy { it.ref }
        private val MEDIA_PREFIXES = CHANNELS.map { it.path.substring(0, it.path.lastIndexOf('/') + 1) }.toSet()

        private fun officialAssetUrl(raw: String, fallbackAuthKey: String? = null): String {
            val url = try {
                URL(raw.trim())
            } catch (e: Exception) {
                throw ApiError(403, "新疆广电返回了无效媒体地址")
            }
            val authKey = url.query.orEmpty().split('&').firstOrNull { it.startsWith("auth_key=") }
                ?.substringAfter('=') ?: fallbackAuthKey.orEmpty()
            val queryKeys = url.query.orEmpty().split('&').filter { it.isNotEmpty() }
                .mapNotNull { it.substringBefore('=').takeIf { key -> key.isNotEmpty() } }
            val ok = url.protocol == "https" &&
                url.host.lowercase() == MEDIA_HOST &&
                url.userInfo.isNullOrEmpty() &&
                url.port == -1 &&
                url.ref.isNullOrEmpty() &&
                !url.path.contains("%2f", true) &&
                !url.path.contains("%5c", true) &&
                !url.path.split('/').contains("..") &&
                MEDIA_PREFIXES.any { url.path.startsWith(it) } &&
                queryKeys.all { it == "auth_key" || it == "aliyun_uuid" } &&
                AUTH_KEY_RE.matches(authKey)
            if (!ok) throw ApiError(403, "新疆广电返回了非官方媒体地址")
            val builder = StringBuilder(url.protocol).append("://").append(url.host).append(url.path)
                .append("?auth_key=").append(HttpUtil.encodeURIComponent(authKey))
            val uuid = queryKeys.firstOrNull { it == "aliyun_uuid" }
            if (uuid != null) {
                val value = url.query.orEmpty().split('&').first { it.startsWith("aliyun_uuid=") }.substringAfter('=')
                builder.append("&aliyun_uuid=").append(HttpUtil.encodeURIComponent(value))
            }
            return builder.toString()
        }

        private fun signedChannelUrl(endpoint: String, stamp: String, material: XinjiangSigningMaterial): String {
            val signed = XinjiangSigning.createSignedParams(endpoint, stamp, material)
            val query = LinkedHashMap<String, String>()
            query["type"] = "1"
            query.putAll(signed)
            query["json"] = "true"
            return XINJIANG_API_ORIGIN + endpoint + "?" +
                query.entries.joinToString("&") { (k, v) -> "$k=${HttpUtil.encodeURIComponent(v)}" }
        }

        private fun encodeB64Url(s: String): String =
            HttpUtil.b64UrlEncode(s.toByteArray(Charsets.UTF_8))

        private fun decodeB64Url(s: String): String =
            String(HttpUtil.b64UrlDecode(s), Charsets.UTF_8)

        private fun segUrl(base: String, absolute: String): String =
            "$base/api/xinjiang/seg?u=${encodeB64Url(absolute)}"
    }

    override val module: String = "xinjiang"

    private data class HttpResult(val status: Int, val body: ByteArray, val url: String, val location: String? = null)

    @Volatile
    private var signing: SigningCache? = null
    private val signingLock = Any()
    @Volatile
    private var channels: ChannelCache? = null
    private val channelsLock = Any()
    private val mediaCache = ConcurrentHashMap<String, Pair<ByteArray, Long>>()

    private fun requestOnce(url: String, headers: Map<String, String>, timeoutMs: Int = 15000): HttpResult {
        val res = HttpUtil.request(url, "GET", headers, null, timeoutMs, false)
        if (res.body.size > MAX_RESPONSE_BYTES) throw RuntimeException("新疆广电上游响应过大")
        return HttpResult(res.status, res.body, url, res.header("Location"))
    }

    private fun requestText(
        url: String,
        headers: Map<String, String>,
        timeoutMs: Int = 15000,
        redirects: Int = 5,
    ): HttpResult {
        var current = url
        var currentHeaders = headers
        for (i in 0..redirects) {
            val res = requestOnce(current, currentHeaders, timeoutMs)
            if (res.status in 300..399) {
                val location = res.location ?: throw RuntimeException("新疆广电重定向缺少地址")
                current = HttpUtil.resolveUrl(current, location)
                currentHeaders = mapOf("User-Agent" to UA)
                continue
            }
            return res.copy(url = current)
        }
        throw RuntimeException("新疆广电重定向次数过多")
    }

    private fun parseJson(body: String, label: String): JSONObject {
        return try {
            JSONObject(body.removePrefix("﻿"))
        } catch (e: Exception) {
            throw RuntimeException("新疆广电${label}没有返回有效 JSON")
        }
    }

    private fun parseChannelList(body: String, now: Long): Map<String, ChannelEntry> {
        val payload = parseJson(body, "频道接口")
        if (!payload.optBoolean("success") || payload.opt("data") !is org.json.JSONArray) {
            throw RuntimeException("新疆广电频道接口返回失败或格式变化")
        }
        val data = payload.getJSONArray("data")
        val urls = LinkedHashMap<String, ChannelEntry>()
        for (channel in CHANNELS) {
            val matches = ArrayList<JSONObject>()
            for (i in 0 until data.length()) {
                val item = data.optJSONObject(i) ?: continue
                if (item.optString("Id") == channel.channelId &&
                    item.optString("SimpleName").trim() == channel.callSign
                ) {
                    matches.add(item)
                }
            }
            if (matches.size != 1 || matches[0].optBoolean("IsForbidden")) continue
            val record = matches[0]
            val rawUrl = record.optString("PlayStreamUrl")
            if (rawUrl.isEmpty()) continue
            try {
                val url = officialAssetUrl(rawUrl)
                if (url.substringBefore('?') != "https://$MEDIA_HOST" + channel.path) continue
                val query = url.substringAfter('?').split('&').associate { pair ->
                    val idx = pair.indexOf('=')
                    if (idx < 0) pair to "" else pair.substring(0, idx) to pair.substring(idx + 1)
                }
                val uuid = query["aliyun_uuid"].orEmpty()
                if (!UUID_RE.matches(uuid)) continue
                val expiresAt = query["auth_key"].orEmpty().split('-').firstOrNull()?.toLongOrNull()?.times(1000L) ?: 0L
                if (expiresAt <= now + 60 * 1000L) continue
                urls[channel.ref] = ChannelEntry(url, record.optString("title"))
            } catch (e: Exception) {
                // 单路异常跳过
            }
        }
        return urls
    }

    private fun signingFor(now: Long): XinjiangSigningMaterial {
        signing?.let { if (it.expiresAt > now) return it.value }
        return synchronized(signingLock) {
            val t = System.currentTimeMillis()
            val hit = signing
            if (hit != null && hit.expiresAt > t) {
                hit.value
            } else {
                val page = requestText(XINJIANG_PAGE, mapOf("User-Agent" to UA, "Accept" to "text/html"))
                if (page.status !in 200..299) throw RuntimeException("新疆广电官网页面 HTTP ${page.status}")
                val scripts = XinjiangSigning.scriptUrls(String(page.body, Charsets.UTF_8), page.url)
                if (scripts.isEmpty()) throw RuntimeException("新疆广电官网页面没有脚本入口")
                val date = XinjiangSigning.shanghaiDate(t)
                var lastError: Exception? = null
                var material: XinjiangSigningMaterial? = null
                for (script in scripts) {
                    try {
                        val res = requestText(script, mapOf("User-Agent" to UA, "Accept" to "text/javascript"))
                        if (res.status !in 200..299) continue
                        val found = XinjiangSigning.extractSigningMaterial(String(res.body, Charsets.UTF_8), date)
                        if (WEB_HOSTS.contains(URL(script).host.lowercase())) {
                            material = found
                            break
                        }
                    } catch (e: Exception) {
                        lastError = e
                    }
                }
                val value = material ?: throw (lastError ?: RuntimeException("新疆广电官网脚本没有 $date 的签名材料"))
                signing = SigningCache(value, t + SIGNING_CACHE_TTL_MS)
                value
            }
        }
    }

    private fun channelListFor(now: Long, force: Boolean = false): Map<String, ChannelEntry> {
        val hit = channels
        if (!force && hit != null && (hit.refreshAt > now || (hit.retryAt > now && hit.refreshAt > 0L))) {
            return hit.urls
        }
        return synchronized(channelsLock) {
            val t = System.currentTimeMillis()
            val current = channels
            if (!force && current != null && (current.refreshAt > t || (current.retryAt > t && current.refreshAt > 0L))) {
                current.urls
            } else {
                try {
                    val stampRes = requestText(XINJIANG_TIMESTAMP_URL, PAGE_HEADERS)
                    if (stampRes.status !in 200..299) throw RuntimeException("新疆广电时间戳接口 HTTP ${stampRes.status}")
                    val material = signingFor(t)
                    val stamp = parseJson(String(stampRes.body, Charsets.UTF_8), "时间戳接口").optString("data")
                    if (!stamp.matches(Regex("^\\d{10,16}$"))) throw RuntimeException("新疆广电时间戳无效")
                    val url = signedChannelUrl(XINJIANG_CHANNEL_ENDPOINT, stamp, material)
                    val res = requestText(url, PAGE_HEADERS)
                    if (res.status !in 200..299) throw RuntimeException("新疆广电频道接口 HTTP ${res.status}")
                    val urls = parseChannelList(String(res.body, Charsets.UTF_8), t)
                    channels = ChannelCache(urls, t + CHANNEL_CACHE_TTL_MS, 0L)
                    urls
                } catch (e: Exception) {
                    if (current == null) throw e
                    channels = current.copy(retryAt = t + CHANNEL_RETRY_MS)
                    current.urls
                }
            }
        }
    }

    private fun requestManifest(raw: String, fallbackAuthKey: String? = null): ManifestResult {
        var current = officialAssetUrl(raw, fallbackAuthKey)
        for (redirects in 0..5) {
            val res = requestOnce(current, PAGE_HEADERS)
            if (res.status in 300..399) {
                val location = res.location ?: throw RuntimeException("新疆广电直播清单重定向缺少地址")
                val authKey = queryAuthKey(current)
                current = officialAssetUrl(HttpUtil.resolveUrl(current, location), authKey)
                continue
            }
            if (res.status !in 200..299) throw ApiError(res.status, "新疆广电直播清单 HTTP ${res.status}")
            return ManifestResult(res.body, current)
        }
        throw RuntimeException("新疆广电直播清单重定向次数过多")
    }

    private fun queryAuthKey(url: String): String? =
        url.substringAfter('?').split('&').firstOrNull { it.startsWith("auth_key=") }?.substringAfter('=')

    private fun parseManifest(text: String, baseUrl: String) {
        val body = text.removePrefix("﻿")
        if (!body.trimStart().startsWith("#EXTM3U")) throw RuntimeException("新疆广电上游不是 HLS 清单")
        val fallbackAuthKey = queryAuthKey(baseUrl)
        for (rawLine in body.split(Regex("\r?\n"))) {
            val value = rawLine.trim()
            if (value.isEmpty()) continue
            if (value.startsWith("#")) {
                for (m in Regex("URI=\"([^\"]+)\"").findAll(value)) {
                    officialAssetUrl(HttpUtil.resolveUrl(baseUrl, m.groupValues[1]), fallbackAuthKey)
                }
            } else {
                officialAssetUrl(HttpUtil.resolveUrl(baseUrl, value), fallbackAuthKey)
            }
        }
    }

    private fun getBaseUrl(baseUrl: String): String = baseUrl.trimEnd('/')

    private fun rewritePlaylist(text: String, baseUrl: String, base: String): String {
        val fallbackAuthKey = queryAuthKey(baseUrl)
        return text.split(Regex("\r?\n")).joinToString("\n") { line ->
            val t = line.trim()
            if (t.isEmpty()) return@joinToString line
            if (t.startsWith("#")) {
                line.replace(Regex("URI=\"([^\"]+)\"")) { m ->
                    val uri = m.groupValues[1]
                    if (uri.startsWith("data:", ignoreCase = true)) return@replace m.value
                    try {
                        val abs = officialAssetUrl(HttpUtil.resolveUrl(baseUrl, uri), fallbackAuthKey)
                        "URI=\"${segUrl(base, abs)}\""
                    } catch (e: Exception) {
                        m.value
                    }
                }
            } else {
                try {
                    val abs = officialAssetUrl(HttpUtil.resolveUrl(baseUrl, t), fallbackAuthKey)
                    segUrl(base, abs)
                } catch (e: Exception) {
                    line
                }
            }
        }
    }

    override fun getPlaylist(baseUrl: String, params: Map<String, String>): PlaylistResult {
        val channel = CHANNEL_BY_REF[params["vodId"].orEmpty()] ?: throw ApiError(403, "新疆频道不存在")
        var entry = channelListFor(System.currentTimeMillis())[channel.ref]
            ?: throw RuntimeException("${channel.name}当前没有可用的直播源")
        var manifest: ManifestResult
        try {
            manifest = requestManifest(entry.url)
            parseManifest(String(manifest.body, Charsets.UTF_8), manifest.url)
        } catch (e: ApiError) {
            if (e.status !in listOf(401, 403, 404, 410)) throw e
            entry = channelListFor(System.currentTimeMillis(), true)[channel.ref]
                ?: throw RuntimeException("${channel.name}当前没有可用的直播源")
            manifest = requestManifest(entry.url)
            parseManifest(String(manifest.body, Charsets.UTF_8), manifest.url)
        }
        return PlaylistResult.M3u8(
            rewritePlaylist(String(manifest.body, Charsets.UTF_8), manifest.url, getBaseUrl(baseUrl)),
        )
    }

    override fun getSegment(params: Map<String, String>, range: String?): SegmentResult {
        val encoded = params["u"] ?: throw ApiError(403, "missing url")
        val url = officialAssetUrl(decodeB64Url(encoded))
        val isManifest = URL(url).path.lowercase().endsWith(".m3u8")
        if (!isManifest) {
            val now = System.currentTimeMillis()
            mediaCache[url]?.let { if (it.second > now) return SegmentResult(200, it.first) }
        }
        val res = requestManifest(url, queryAuthKey(url))
        if (isManifest) {
            val text = String(res.body, Charsets.UTF_8)
            parseManifest(text, res.url)
            val base = params["b"]?.let {
                try {
                    decodeB64Url(it)
                } catch (e: Exception) {
                    ""
                }
            }.orEmpty()
            val rewritten = if (base.isNotEmpty()) rewritePlaylist(text, res.url, getBaseUrl(base)) else text
            return SegmentResult(
                200,
                rewritten.toByteArray(Charsets.UTF_8),
                contentType = "application/vnd.apple.mpegurl; charset=utf-8",
            )
        }
        mediaCache[url] = res.body to (System.currentTimeMillis() + SEGMENT_CACHE_TTL_MS)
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
        return SegmentResult(200, res.body)
    }
}
