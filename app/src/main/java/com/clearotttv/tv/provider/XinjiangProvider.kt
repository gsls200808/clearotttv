package com.clearotttv.tv.provider

import org.json.JSONObject
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

data class XinjiangChannel(
    val ref: String,
    val callSign: String,
    val name: String,
)

private data class ChannelEntry(val url: String, val title: String)
private data class ChannelCache(val urls: Map<String, ChannelEntry>, val refreshAt: Long = 0L, val retryAt: Long = 0L)
private data class ManifestResult(val body: ByteArray, val url: String)

/**
 * 新疆广播电视台七路：官网 /kds/ 看电视页的 quklive 链路（sha256 签名 + 主备双流）。
 * 对应 NestJS src/xinjiang/xinjiang.service.ts 与 src/xinjiang/quklive.ts（2026-12-30 弃用 slst 自有链路）。
 */
class XinjiangProvider : TvProvider {

    companion object {
        private const val APP_SALT = "P7NfP5pugQTa5UU&"
        private const val ORIGIN_HOST = "www.xjtvs.com.cn"
        private const val KDS_PAGE = "https://www.xjtvs.com.cn/kds/"
        private const val CHANNEL_LIST_API = "/api/quklive/channel/list"
        private const val CHANNEL_LIST_SIGN = "/openapi/quklive/channel/list"
        private const val CHANNEL_INFO_API = "/api/quklive/channel/info"
        private const val CHANNEL_INFO_SIGN = "/openapi/quklive/channel/info"
        private const val CHANNEL_CACHE_TTL_MS = 5 * 60 * 1000L
        private const val CHANNEL_RETRY_MS = 15 * 1000L
        private const val MAX_RESPONSE_BYTES = 4 * 1024 * 1024
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36"
        private val PAGE_HEADERS = mapOf("User-Agent" to UA, "Referer" to KDS_PAGE)
        private val QUKLIVE_HOST = Regex("^play-[a-z0-9-]+\\.quklive\\.com$", RegexOption.IGNORE_CASE)
        private val AUTH_KEY_RE = Regex("^\\d{10}-[a-f0-9]+-\\d+-[a-f0-9]{32}$", RegexOption.IGNORE_CASE)
        private val BACKUP_SUFFIX = Regex("-(主|备)$")
        private const val SEGMENT_CACHE_TTL_MS = 120_000L
        private const val SEGMENT_CACHE_MAX = 40

        val CHANNELS = listOf(
            XinjiangChannel("xjtv-1", "XJTV-1", "新疆卫视"),
            XinjiangChannel("xjtv-2", "XJTV-2", "维吾尔语新闻综合"),
            XinjiangChannel("xjtv-3", "XJTV-3", "哈萨克语新闻综合"),
            XinjiangChannel("xjtv-4", "XJTV-4", "新疆汉语综艺"),
            XinjiangChannel("xjtv-5", "XJTV-5", "维吾尔语影视"),
            XinjiangChannel("xjtv-7", "XJTV-7", "新疆体育健康"),
            XinjiangChannel("xjtv-8", "XJTV-8", "新疆少儿"),
        )
        val TV_CHANNELS = CHANNELS.map { TvChannel("xinjiang", it.ref, it.name, "新疆广电") }
        private val CHANNEL_BY_REF = CHANNELS.associateBy { it.ref }
        private val CALL_SIGNS = CHANNELS.map { it.callSign }.toSet()
        private val REF_BY_CALL_SIGN = CHANNELS.associateBy { it.callSign }.mapValues { it.value.ref }

        private fun officialAssetUrl(raw: String, fallbackAuthKey: String? = null): String {
            val url = try {
                URL(raw.trim())
            } catch (e: Exception) {
                throw ApiError(403, "新疆广电返回了无效媒体地址")
            }
            val query = url.query.orEmpty().split('&').filter { it.isNotEmpty() }
            val keys = query.mapNotNull { pair ->
                val idx = pair.indexOf('=')
                (if (idx < 0) pair else pair.substring(0, idx)).takeIf { it.isNotEmpty() }
            }
            val authKey = query.firstOrNull { it.startsWith("auth_key=") }?.substringAfter('=')
                ?: fallbackAuthKey.orEmpty()
            val ok = url.protocol == "https" &&
                QUKLIVE_HOST.matches(url.host.lowercase()) &&
                url.userInfo.isNullOrEmpty() &&
                url.port == -1 &&
                url.ref.isNullOrEmpty() &&
                url.path.startsWith("/live/") &&
                !url.path.contains("%2f", true) &&
                !url.path.contains("%5c", true) &&
                !url.path.split('/').contains("..") &&
                keys.all { it == "auth_key" } &&
                AUTH_KEY_RE.matches(authKey)
            if (!ok) throw ApiError(403, "新疆广电返回了非官方媒体地址")
            return url.protocol + "://" + url.host + url.path + "?auth_key=" + HttpUtil.encodeURIComponent(authKey)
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
    private var channels: ChannelCache? = null
    private val channelsLock = Any()
    private val pendingChannelsLock = Any()
    private var pendingChannels: Map<String, ChannelEntry>? = null
    private val mediaCache = ConcurrentHashMap<String, Pair<ByteArray, Long>>()

    private fun requestOnce(url: String, headers: Map<String, String>, timeoutMs: Int = 15000): HttpResult {
        val res = HttpUtil.request(url, "GET", headers, null, timeoutMs, false)
        if (res.body.size > MAX_RESPONSE_BYTES) throw RuntimeException("新疆广电上游响应过大")
        return HttpResult(res.status, res.body, url, res.header("Location"))
    }

    private fun parseJson(body: String, label: String): JSONObject {
        return try {
            JSONObject(body.removePrefix("﻿"))
        } catch (e: Exception) {
            throw RuntimeException("新疆广电${label}没有返回有效 JSON")
        }
    }

    private fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private fun randomNonce(): String {
        val bytes = ByteArray(8)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private fun postJson(apiPath: String, signPath: String, payload: JSONObject): JSONObject {
        val body = payload.toString()
        val timestamp = System.currentTimeMillis().toString()
        val nonce = randomNonce()
        val sign = sha256Hex("$signPath|$body|$timestamp|$nonce|$APP_SALT")
        val headers = mapOf(
            "Content-Type" to "application/json",
            "X-Quk-Timestamp" to timestamp,
            "X-Quk-Nonce" to nonce,
            "X-Quk-Sign" to sign,
            "User-Agent" to UA,
            "Referer" to KDS_PAGE,
            "Origin" to "https://$ORIGIN_HOST",
        )
        val res = HttpUtil.request(
            "https://$ORIGIN_HOST$apiPath", "POST", headers,
            body.toByteArray(Charsets.UTF_8), 15000, false,
        )
        if (res.status !in 200..299) throw RuntimeException("quklive 接口 HTTP ${res.status}")
        val json = parseJson(res.text(), "quklive 接口")
        if (json.optString("code") != "OK") {
            throw RuntimeException("quklive 接口返回 ${json.optString("code", "未知错误")}")
        }
        return json
    }

    private fun validPlayUrl(raw: String?): String? {
        if (raw.isNullOrEmpty()) return null
        return try {
            officialAssetUrl(raw)
        } catch (e: Exception) {
            null
        }
    }

    /** 拉取 7 路主用流地址；主备双流优先主路，单路 info 失败只跳过该路 */
    private fun fetchQukliveChannels(): Map<String, ChannelEntry> {
        val list = postJson(CHANNEL_LIST_API, CHANNEL_LIST_SIGN, JSONObject().put("type", 1))
        val rows = list.optJSONArray("data") ?: throw RuntimeException("quklive 频道列表为空")
        if (rows.length() == 0) throw RuntimeException("quklive 频道列表为空")
        val chosen = LinkedHashMap<String, JSONObject>()
        val backupFlags = HashMap<String, Boolean>()
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: continue
            val callSign = row.optString("name").trim()
            if (!CALL_SIGNS.contains(callSign)) continue
            val isBackup = row.optString("summary").endsWith("-备")
            val prev = chosen[callSign]
            if (prev == null || (backupFlags[callSign] == true && !isBackup)) {
                chosen[callSign] = row
                backupFlags[callSign] = isBackup
            }
        }
        if (chosen.isEmpty()) throw RuntimeException("quklive 频道列表没有匹配到已知频道")
        val entries = ConcurrentHashMap<String, ChannelEntry>()
        val latch = CountDownLatch(chosen.size)
        for ((callSign, row) in chosen) {
            val t = Thread({
                try {
                    val info = postJson(CHANNEL_INFO_API, CHANNEL_INFO_SIGN, JSONObject().put("id", row.optLong("id")))
                    val hls = validPlayUrl(info.optJSONObject("data")?.optJSONObject("urlGroup")?.optString("hlsUrl"))
                    if (hls != null) {
                        entries[callSign] = ChannelEntry(hls, BACKUP_SUFFIX.replace(row.optString("summary"), ""))
                    }
                } catch (e: Exception) {
                    // 单路失败不影响其余频道
                } finally {
                    latch.countDown()
                }
            }, "xinjiang-quklive-$callSign")
            t.isDaemon = true
            t.start()
        }
        latch.await(20, TimeUnit.SECONDS)
        if (entries.isEmpty()) throw RuntimeException("quklive 没有拿到任何可用流地址")
        return entries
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
                val task = synchronized(pendingChannelsLock) {
                    if (pendingChannels == null) {
                        pendingChannels = fetchQukliveChannels().also { byCallSign ->
                            val urls = HashMap<String, ChannelEntry>()
                            for (channel in CHANNELS) {
                                byCallSign[channel.callSign]?.let { urls[channel.ref] = it }
                            }
                            if (urls.isEmpty()) throw RuntimeException("quklive 没有映射到任何已知频道")
                            channels = ChannelCache(urls, t + CHANNEL_CACHE_TTL_MS, 0L)
                        }
                    }
                    pendingChannels
                }
                try {
                    task ?: throw RuntimeException("quklive 频道表不可用")
                } catch (e: Exception) {
                    synchronized(pendingChannelsLock) { pendingChannels = null }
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
                current = officialAssetUrl(HttpUtil.resolveUrl(current, location), queryAuthKey(current))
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

    private fun resolveManifest(ref: String, name: String, now: Long): ManifestResult {
        var lastError: Exception? = null
        for (force in listOf(false, true)) {
            val entry = try {
                channelListFor(now, force)[ref]
            } catch (e: Exception) {
                lastError = e
                continue
            }
            if (entry == null) continue
            try {
                val manifest = requestManifest(entry.url)
                parseManifest(String(manifest.body, Charsets.UTF_8), manifest.url)
                return manifest
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw lastError ?: RuntimeException("${name}当前没有可用的直播源")
    }

    override fun getPlaylist(baseUrl: String, params: Map<String, String>): PlaylistResult {
        val channel = CHANNEL_BY_REF[params["vodId"].orEmpty()] ?: throw ApiError(403, "新疆频道不存在")
        val manifest = resolveManifest(channel.ref, channel.name, System.currentTimeMillis())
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
