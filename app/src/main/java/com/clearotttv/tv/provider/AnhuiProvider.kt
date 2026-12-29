package com.clearotttv.tv.provider

import org.json.JSONObject
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

data class AnhuiChannel(
    val ref: String,
    val articleId: String,
    val liveId: String,
    val rawName: String,
    val name: String,
)

private data class LiveConfig(val authKey: String, val referer: String)
private data class ChannelConfig(val liveId: String, val liveDomain: String, val catalogHost: String? = null)
private data class StreamEntry(
    var url: String,
    val catalogHost: String?,
    val referer: String,
    val expiresAt: Long,
)

/** 安徽广电「安徽视讯」七路：加密配置 + 电视栏目组件 + 腾讯云直播签名，清单与分片全代理，对应 NestJS src/anhui/anhui.service.ts */
class AnhuiProvider : TvProvider {

    companion object {
        private const val CONFIG_API = "https://console.ahsx.ahtv.cn/api/appapi/api/config-other-encrypt"
        private const val CATALOG_API = "https://console.ahsx.ahtv.cn/api/appapi/api/content/list/15"
        private const val API_CDN_BASE = "https://web.ahsx.ahtv.cn/facadestatic/appapi/"
        private const val TENANT_ID = "771d57f88da621c541053ca5be56cd7a"
        private const val APP_CONFIG_SEED = "fa7ecd4f54066ee282b8a3413553c77f"
        private const val APP_API_VERSION = "4.0.3"
        private const val SEC_LIVE_HOST = "seclive.ahsx.ahtv.cn"
        private val APP_MEDIA_HOSTS = setOf(
            SEC_LIVE_HOST, "live.ahcartv.dev.geek-zoo.cn", "dlbimve.ahsx.ahtv.cn",
        )
        private val MEDIA_HOSTS = setOf(
            "live.ahsx.ahtv.cn", "lives.ahsx.ahtv.cn", "nrtapush.ahsx.ahtv.cn",
        ) + APP_MEDIA_HOSTS
        private const val APP_MEDIA_UA = "Lavf/58.12.100"
        private const val MEDIA_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
        private const val API_UA = MEDIA_UA
        private const val LAST_KNOWN_REFERER = "https://aqlx.ahsx.IIIl.cn"
        private const val TOKEN_LIFETIME_MS = 2 * 60 * 60 * 1000L
        private const val AUTH_KEY_TTL_MS = 15 * 60 * 1000L
        private const val STREAM_URL_TTL_MS = 30 * 60 * 1000L
        private const val CATALOG_TTL_MS = 60 * 1000L
        private const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024
        private val APP_HOST_RE = Regex("^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.ahsx\\.ahtv\\.cn$")
        private val NON_MEDIA_HOSTS = setOf("console.ahsx.ahtv.cn", "web.ahsx.ahtv.cn")
        private val AUTH_KEY_RE = Regex("^[\\x21-\\x7e]{16,128}$")
        private val LIVE_DOMAIN_PATH_RE = Regex("^/(?:[a-z\\d_-]+/){0,3}(?:[a-z\\d_-]+/?)?$", RegexOption.IGNORE_CASE)
        private val LIVE_ID_RE = Regex("^[a-z\\d_-]{1,96}$", RegexOption.IGNORE_CASE)
        private val FORBID_PATH_RE = Regex("^/forbid(?:/|$)", RegexOption.IGNORE_CASE)
        private val ESCAPE_RE = Regex("[\\s\"'<>\\\\]")
        private val TRANSIENT_PARAMS = setOf("t", "sign-timestamp", "sign-guid", "sign-re")
        private const val SEGMENT_CACHE_TTL_MS = 120_000L
        private const val SEGMENT_CACHE_MAX = 40
        private const val MAX_SEGMENT_BYTES = 8 * 1024 * 1024

        val CHANNELS = listOf(
            AnhuiChannel("anhui-ahwssx", "121120", "ahwssx", "安徽卫视", "安徽卫视"),
            AnhuiChannel("anhui-jjshtv", "7363", "jjshtv", "经济生活", "安徽经济生活"),
            AnhuiChannel("anhui-ystv", "7364", "ystv", "影视频道", "安徽影视"),
            AnhuiChannel("anhui-ggtv", "327303", "ggtv", "公共频道", "安徽公共"),
            AnhuiChannel("anhui-nykjtv", "10270", "nykjtv", "农业科教", "安徽农业科教"),
            AnhuiChannel("anhui-zytytv", "10266", "zytytv", "综艺体育", "安徽综艺体育"),
            AnhuiChannel("anhui-gjtv", "10157", "gjtv", "国际频道", "安徽国际"),
        )
        val TV_CHANNELS = CHANNELS.map { TvChannel("anhui", it.ref, it.name, "安徽广电") }
        private val CHANNEL_BY_REF = CHANNELS.associateBy { it.ref }
        private val KNOWN_IDS = CHANNELS.map { it.articleId }.toSet()
        private val KNOWN_TITLES = CHANNELS.map { it.rawName }.toSet()

        private fun safeUrl(raw: String, label: String): URL {
            return try {
                URL(raw.trim())
            } catch (e: Exception) {
                throw RuntimeException("安徽视讯返回了无效${label}地址")
            }
        }

        /** 媒体白名单：只认官方域名与栏目下发的同域直播域名，并拒绝旧官网 /forbid/ 下线占位 */
        private fun officialMediaUrl(raw: String, catalogHost: String? = null): String {
            val url = safeUrl(raw, "媒体")
            val protocolAllowed = url.protocol == "https" || (url.protocol == "http" && url.host == SEC_LIVE_HOST)
            val host = url.host.lowercase()
            val fromCatalog = host == catalogHost && APP_HOST_RE.matches(host) && !NON_MEDIA_HOSTS.contains(host)
            if (!protocolAllowed || url.userInfo.isNullOrEmpty().not() ||
                (url.port != -1 && url.port != 80 && url.port != 443) ||
                (url.port == 80 && url.protocol == "https") ||
                (url.port == 443 && url.protocol == "http") ||
                (!MEDIA_HOSTS.contains(host) && !fromCatalog) ||
                url.path.contains("%2f", true) || url.path.contains("%5c", true) ||
                !url.ref.isNullOrEmpty()
            ) {
                throw ApiError(403, "安徽视讯返回了非官方媒体地址")
            }
            if (FORBID_PATH_RE.containsMatchIn(url.path)) {
                throw ApiError(403, "安徽视讯返回了直播下线占位地址")
            }
            return url.toString()
        }

        private fun officialHlsUrl(raw: String, catalogHost: String? = null): String {
            val url = officialMediaUrl(raw, catalogHost)
            if (!url.substringBefore('?').lowercase().endsWith(".m3u8")) {
                throw RuntimeException("安徽视讯返回的不是有效 HLS 入口")
            }
            return url
        }

        private fun upstreamHeadersFor(raw: String, catalogHost: String?, referer: String, knownHosts: Set<String>): Map<String, String> {
            val host = safeUrl(raw, "媒体").host.lowercase()
            val appMedia = host == catalogHost || APP_MEDIA_HOSTS.contains(host) || knownHosts.contains(host)
            if (!appMedia) return mapOf("User-Agent" to MEDIA_UA)
            return if (referer.isNotEmpty()) {
                mapOf("User-Agent" to APP_MEDIA_UA, "Referer" to referer)
            } else {
                mapOf("User-Agent" to APP_MEDIA_UA)
            }
        }

        private fun mediaReferer(value: Any?): String {
            val raw = (value as? String)?.trim().orEmpty()
            if (raw.isEmpty() || raw.length > 200 || ESCAPE_RE.containsMatchIn(raw)) return ""
            return try {
                val url = URL(raw)
                if ((url.protocol != "http" && url.protocol != "https") ||
                    !url.userInfo.isNullOrEmpty() || !url.ref.isNullOrEmpty()
                ) "" else raw
            } catch (e: Exception) {
                ""
            }
        }

        private fun jsonObject(value: Any?, label: String): JSONObject {
            if (value is JSONObject) return value
            if (value is String) {
                try {
                    val parsed = JSONObject(value)
                    return parsed
                } catch (e: Exception) {
                    // 下面统一报错
                }
            }
            throw RuntimeException("安徽视讯接口没有返回有效的${label}")
        }

        private fun decryptClientValue(value: String): String {
            if (value.isEmpty()) throw RuntimeException("安徽视讯加密配置为空")
            return try {
                val key = HttpUtil.md5Hex(TENANT_ID).substring(8, 24).toByteArray(Charsets.UTF_8)
                val iv = HttpUtil.md5Hex(APP_CONFIG_SEED).substring(8, 24).toByteArray(Charsets.UTF_8)
                val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
                String(cipher.doFinal(HttpUtil.b64Decode(value)), Charsets.UTF_8)
            } catch (e: Exception) {
                throw RuntimeException("安徽视讯加密配置无法解码")
            }
        }

        private fun parseLiveConfig(text: String): LiveConfig {
            val payload = try {
                JSONObject(text)
            } catch (e: Exception) {
                throw RuntimeException("安徽视讯配置接口返回了无效 JSON")
            }
            if (!payload.optBoolean("state") || payload.opt("data") !is JSONObject) {
                throw RuntimeException("安徽视讯配置接口没有返回配置")
            }
            val data = payload.getJSONObject("data")
            val encrypted = data.optInt("is_encrypt") == 1
            val keyConfig = jsonObject(if (encrypted) decryptClientValue(data.optString("key")) else data.opt("key"), "密钥配置")
            val authKey = if (encrypted) decryptClientValue(keyConfig.optString("tx_auth_key")) else keyConfig.optString("tx_auth_key")
            if (!AUTH_KEY_RE.matches(authKey)) throw RuntimeException("安徽视讯配置没有返回有效的直播鉴权密钥")
            var referer = mediaReferer(keyConfig.opt("referer"))
            if (referer.isEmpty() && encrypted && keyConfig.optString("referer").isNotEmpty()) {
                try {
                    referer = mediaReferer(decryptClientValue(keyConfig.optString("referer")))
                } catch (e: Exception) {
                    // 兜底用上次已知 Referer
                }
            }
            return LiveConfig(authKey, referer.ifEmpty { LAST_KNOWN_REFERER })
        }

        private fun apiQuery(): String =
            "client=android&tenantid=$TENANT_ID&cms_app_id=1&app_id=1&api_version=$APP_API_VERSION"

        private fun configUrl(): String = "$CONFIG_API?${apiQuery()}"
        private fun catalogUrl(): String = "$CATALOG_API?${apiQuery()}&no_content=1&page=1&perPage=50"

        /** App GETBadInterceptor：参数按名称排序后拼 key=value;，md5 作为官方 CDN 静态副本文件名 */
        private fun apiCdnUrl(raw: String): String {
            val url = safeUrl(raw, "配置")
            val base = url.protocol + "://" + url.host + url.path
            if (!url.userInfo.isNullOrEmpty() || !url.ref.isNullOrEmpty() ||
                (base != CONFIG_API && base != CATALOG_API)
            ) {
                throw RuntimeException("安徽官方 CDN 备用接口引用无效")
            }
            val entries = url.query.orEmpty().split('&').mapNotNull { pair ->
                val idx = pair.indexOf('=')
                if (idx < 0) null else pair.substring(0, idx) to pair.substring(idx + 1)
            }
            val params = entries.groupBy { it.first }.keys
                .filter { it.isNotEmpty() && !TRANSIENT_PARAMS.contains(it) }
                .sorted()
                .joinToString("") { key -> "$key=${entries.first { it.first == key }.second};" }
            val path = url.path.removePrefix("/api/appapi/")
            return "$API_CDN_BASE$path/${HttpUtil.md5Hex(params)}.json"
        }

        private fun parseTvCatalog(text: String): List<JSONObject> {
            val payload = try {
                JSONObject(text)
            } catch (e: Exception) {
                throw RuntimeException("安徽电视栏目返回了无效 JSON")
            }
            val data = if (payload.optBoolean("state")) payload.optJSONObject("data") else null
            val components = data?.optJSONArray("components")
                ?: throw RuntimeException("安徽电视栏目没有返回组件列表")
            val records = ArrayList<JSONObject>()
            for (i in 0 until components.length()) {
                val component = components.optJSONObject(i) ?: continue
                if (component.optInt("widget") != 132 || component.isNull("element")) continue
                val element = component.optJSONArray("element")
                    ?: throw RuntimeException("安徽电视组件没有返回频道列表")
                for (j in 0 until element.length()) {
                    val record = element.optJSONObject(j) ?: continue
                    val id = record.optString("id")
                    val title = record.optString("title")
                    if (KNOWN_IDS.contains(id) || KNOWN_TITLES.contains(title)) records.add(record)
                }
            }
            if (records.isEmpty()) throw RuntimeException("安徽电视栏目没有返回已收录的电视频道")
            return records
        }

        private fun recordLiveId(record: JSONObject?): String {
            return try {
                val custom = jsonObject(record?.opt("AppCustomParams"), "频道配置")
                jsonObject(custom.opt("movie"), "直播配置").optString("liveId")
            } catch (e: Exception) {
                ""
            }
        }

        private fun channelConfigFromCatalog(records: List<JSONObject>, channel: AnhuiChannel): ChannelConfig {
            var matches = records.filter { it.optString("id") == channel.articleId }
            if (matches.isEmpty()) {
                matches = records.filter {
                    it.optString("title") == channel.rawName && recordLiveId(it) == channel.liveId
                }
            }
            if (matches.isEmpty()) throw RuntimeException("安徽电视栏目缺少频道配置（${channel.rawName}）")
            if (matches.size > 1) throw RuntimeException("安徽电视栏目存在重复频道（${channel.rawName}）")
            val meta = matches[0]
            if (meta.optString("title") != channel.rawName) throw RuntimeException("安徽电视栏目配置与请求频道不符")
            val explicitlyUnpublished = meta.has("status") && meta.optInt("status") != 30
            if (explicitlyUnpublished || meta.optString("PayType") != "0") {
                throw RuntimeException("安徽频道未发布或未开放免费直播")
            }
            val custom = jsonObject(meta.opt("AppCustomParams"), "频道配置")
            val movie = jsonObject(custom.opt("movie"), "直播配置")
            if (movie.optString("txFlag") != "1" || !LIVE_ID_RE.matches(movie.optString("liveId"))) {
                throw RuntimeException("安徽频道直播配置无效或签名方式已变化")
            }
            val domain = safeUrl(movie.optString("liveDomain"), "媒体")
            val catalogHost = if (MEDIA_HOSTS.contains(domain.host.lowercase())) null else domain.host.lowercase()
            officialMediaUrl(domain.toString(), catalogHost)
            if (!domain.query.isNullOrEmpty() || !LIVE_DOMAIN_PATH_RE.matches(domain.path)) {
                throw RuntimeException("安徽频道直播目录无效")
            }
            return ChannelConfig(movie.optString("liveId"), domain.toString(), catalogHost)
        }

        /** 腾讯云直播签名：txTime 为过期时刻（十六进制秒），txSecret = md5(key + liveId + txTime) */
        private fun signedStreamUrl(
            liveId: String, authKey: String, now: Long, liveDomain: String, catalogHost: String?,
        ): String {
            if (!LIVE_ID_RE.matches(liveId) || authKey.isEmpty()) throw RuntimeException("安徽视讯直播鉴权参数无效")
            val txTime = ((now + TOKEN_LIFETIME_MS) / 1000L).toString(16)
            val txSecret = HttpUtil.md5Hex("$authKey$liveId$txTime")
            return officialHlsUrl("$liveDomain/$liveId.m3u8?txSecret=$txSecret&txTime=$txTime", catalogHost)
        }

        private fun requestOnce(url: String, headers: Map<String, String>, maxBytes: Int = MAX_RESPONSE_BYTES): HttpResult {
            val res = HttpUtil.request(url, "GET", headers, null, 15000, false)
            if (res.body.size > maxBytes) throw RuntimeException("安徽视讯上游响应过大")
            return HttpResult(res.status, res.body, url, res.header("Location"))
        }

        private fun requestApiText(url: String, label: String): String {
            val headers = mapOf("User-Agent" to API_UA, "Accept" to "application/json")
            var primaryStatus = 0
            var res = requestOnce(url, headers, 512 * 1024)
            if (res.status in 300..399) throw RuntimeException("${label}返回了不安全的重定向")
            if (res.status in 400..599) {
                primaryStatus = res.status
                res = requestOnce(apiCdnUrl(url), headers, 512 * 1024)
                if (res.status in 300..399) throw RuntimeException("${label}官方 CDN 备用返回了不安全的重定向")
            }
            if (res.body.isEmpty() || res.status !in 200..299) {
                throw RuntimeException(
                    if (primaryStatus != 0) "${label} HTTP $primaryStatus；官方 CDN 备用接口 HTTP ${res.status}"
                    else "${label} HTTP ${res.status}",
                )
            }
            return String(res.body, Charsets.UTF_8)
        }

        private fun validateHls(text: String, baseUrl: String, catalogHost: String?) {
            if (!text.trimStart().startsWith("#EXTM3U")) throw RuntimeException("安徽视讯上游不是 HLS 清单")
            for (rawLine in text.removePrefix("﻿").split(Regex("\r?\n"))) {
                val value = rawLine.trim()
                if (value.isEmpty()) continue
                if (value.startsWith("#")) {
                    for (m in Regex("URI=\"([^\"]+)\"").findAll(value)) {
                        officialMediaUrl(HttpUtil.resolveUrl(baseUrl, m.groupValues[1]), catalogHost)
                    }
                } else {
                    officialMediaUrl(HttpUtil.resolveUrl(baseUrl, value), catalogHost)
                }
            }
        }

        private fun encodeB64Url(s: String): String =
            HttpUtil.b64UrlEncode(s.toByteArray(Charsets.UTF_8))

        private fun decodeB64Url(s: String): String =
            String(HttpUtil.b64UrlDecode(s), Charsets.UTF_8)

        private fun segUrl(base: String, absolute: String): String =
            "$base/api/anhui/seg?u=${encodeB64Url(absolute)}"
    }

    override val module: String = "anhui"

    private data class HttpResult(val status: Int, val body: ByteArray, val url: String, val location: String? = null)
    private data class ConfigCache(val value: LiveConfig, val expiresAt: Long = 0L)
    private data class CatalogCache(val value: List<JSONObject>, val expiresAt: Long = 0L)

    @Volatile
    private var liveConfig: ConfigCache? = null
    private val configLock = Any()
    @Volatile
    private var catalog: CatalogCache? = null
    private val catalogLock = Any()
    private val streams = ConcurrentHashMap<String, StreamEntry>()
    private val knownCatalogHosts = java.util.Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val mediaCache = ConcurrentHashMap<String, Pair<ByteArray, Long>>()

    private fun liveConfigFor(now: Long): LiveConfig {
        liveConfig?.let { if (it.expiresAt > now) return it.value }
        return synchronized(configLock) {
            val t = System.currentTimeMillis()
            val hit = liveConfig
            if (hit != null && hit.expiresAt > t) {
                hit.value
            } else {
                val value = parseLiveConfig(requestApiText(configUrl(), "安徽视讯配置接口"))
                liveConfig = ConfigCache(value, t + AUTH_KEY_TTL_MS)
                value
            }
        }
    }

    private fun catalogFor(now: Long): List<JSONObject> {
        catalog?.let { if (it.expiresAt > now) return it.value }
        return synchronized(catalogLock) {
            val t = System.currentTimeMillis()
            val hit = catalog
            if (hit != null && hit.expiresAt > t) {
                hit.value
            } else {
                val value = parseTvCatalog(requestApiText(catalogUrl(), "安徽电视栏目"))
                catalog = CatalogCache(value, t + CATALOG_TTL_MS)
                value
            }
        }
    }

    private fun streamFor(channel: AnhuiChannel, now: Long): StreamEntry {
        streams[channel.ref]?.let { if (it.expiresAt > now) return it }
        return synchronized(this) {
            val t = System.currentTimeMillis()
            val hit = streams[channel.ref]
            if (hit != null && hit.expiresAt > t) {
                hit
            } else {
                val config = liveConfigFor(t)
                val records = catalogFor(t)
                val ch = channelConfigFromCatalog(records, channel)
                val entry = StreamEntry(
                    url = signedStreamUrl(ch.liveId, config.authKey, t, ch.liveDomain, ch.catalogHost),
                    catalogHost = ch.catalogHost,
                    referer = config.referer,
                    expiresAt = t + STREAM_URL_TTL_MS,
                )
                if (ch.catalogHost != null) knownCatalogHosts.add(ch.catalogHost)
                streams[channel.ref] = entry
                entry
            }
        }
    }

    private fun invalidate() {
        streams.clear()
        liveConfig = null
        catalog = null
    }

    private fun headersFor(url: String, catalogHost: String?, referer: String): Map<String, String> =
        upstreamHeadersFor(url, catalogHost, referer, knownCatalogHosts)

    /** 清单与分片逐跳校验官方入口并带上对应 UA / Referer；seclive 证书不匹配时仅该域名降级为同域 HTTP */
    private fun requestManifest(
        raw: String,
        catalogHost: String?,
        referer: String,
        validateM3u8: Boolean = true,
    ): HttpResult {
        var url = officialMediaUrl(raw, catalogHost)
        if (url.startsWith("https://$SEC_LIVE_HOST/")) {
            try {
                val res = requestOnce(url, headersFor(url, catalogHost, referer))
                if (res.status !in 300..399) return res.copy(url = url)
            } catch (e: Exception) {
                if (!isCertMismatch(e)) throw e
                val parsed = URL(url)
                url = officialMediaUrl("http://$SEC_LIVE_HOST${parsed.path}${parsed.query?.let { "?$it" }.orEmpty()}", catalogHost)
            }
        }
        for (redirects in 0..3) {
            val res = try {
                requestOnce(url, headersFor(url, catalogHost, referer))
            } catch (e: Exception) {
                val parsed = URL(url)
                if (!isCertMismatch(e) || parsed.host.lowercase() != SEC_LIVE_HOST || parsed.protocol != "https") throw e
                url = officialHlsUrl("http://$SEC_LIVE_HOST${parsed.path}${parsed.query?.let { "?$it" }.orEmpty()}", catalogHost)
                continue
            }
            if (res.status in 300..399) {
                val location = res.location ?: throw RuntimeException("安徽直播清单重定向缺少地址")
                url = officialMediaUrl(HttpUtil.resolveUrl(url, location), catalogHost)
                continue
            }
            if (res.status !in 200..299) throw RuntimeException("安徽直播清单 HTTP ${res.status}")
            if (validateM3u8) validateHls(String(res.body, Charsets.UTF_8), url, catalogHost)
            return res.copy(url = url)
        }
        throw RuntimeException("安徽直播清单重定向次数过多")
    }

    private fun isCertMismatch(e: Exception): Boolean {
        var cur: Throwable? = e
        while (cur != null) {
            if (cur.javaClass.simpleName.contains("SSL") || cur.javaClass.simpleName.contains("Cert") ||
                cur.message.orEmpty().contains("Certificate") || cur.message.orEmpty().contains("Hostname")
            ) return true
            cur = cur.cause
        }
        return false
    }

    private fun getBaseUrl(baseUrl: String): String = baseUrl.trimEnd('/')

    private fun rewritePlaylist(
        text: String, baseUrl: String, base: String, catalogHost: String? = null,
    ): String {
        return text.split(Regex("\r?\n")).joinToString("\n") { line ->
            val t = line.trim()
            if (t.isEmpty()) return@joinToString line
            if (t.startsWith("#")) {
                line.replace(Regex("URI=\"([^\"]+)\"")) { m ->
                    val uri = m.groupValues[1]
                    if (uri.startsWith("data:", ignoreCase = true)) return@replace m.value
                    try {
                        val abs = officialMediaUrl(HttpUtil.resolveUrl(baseUrl, uri), catalogHost)
                        "URI=\"${segUrl(base, abs)}\""
                    } catch (e: Exception) {
                        m.value
                    }
                }
            } else {
                try {
                    val abs = officialMediaUrl(HttpUtil.resolveUrl(baseUrl, t), catalogHost)
                    segUrl(base, abs)
                } catch (e: Exception) {
                    line
                }
            }
        }
    }

    override fun getPlaylist(baseUrl: String, params: Map<String, String>): PlaylistResult {
        val channel = CHANNEL_BY_REF[params["vodId"].orEmpty()] ?: throw ApiError(403, "安徽频道不存在")
        var stream = streamFor(channel, System.currentTimeMillis())
        var result: HttpResult
        try {
            result = requestManifest(stream.url, stream.catalogHost, stream.referer)
        } catch (e: Exception) {
            invalidate()
            stream = streamFor(channel, System.currentTimeMillis())
            result = requestManifest(stream.url, stream.catalogHost, stream.referer)
        }
        stream.url = result.url
        return PlaylistResult.M3u8(
            rewritePlaylist(String(result.body, Charsets.UTF_8), result.url, getBaseUrl(baseUrl), stream.catalogHost),
        )
    }

    override fun getSegment(params: Map<String, String>, range: String?): SegmentResult {
        val encoded = params["u"] ?: throw ApiError(403, "missing url")
        val url = officialMediaUrl(decodeB64Url(encoded))
        val isManifest = URL(url).path.lowercase().endsWith(".m3u8")
        val referer = liveConfig?.value?.referer.orEmpty().ifEmpty { LAST_KNOWN_REFERER }
        if (!isManifest) {
            val now = System.currentTimeMillis()
            mediaCache[url]?.let { if (it.second > now) return SegmentResult(200, it.first) }
        }
        val res = requestManifest(url, null, referer, isManifest)
        if (isManifest) {
            val text = String(res.body, Charsets.UTF_8)
            if (!text.trimStart().startsWith("#EXTM3U")) throw RuntimeException("安徽视讯上游不是 HLS 清单")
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
