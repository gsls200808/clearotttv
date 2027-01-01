package com.clearotttv.tv.provider

import org.json.JSONObject
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/**
 * 四川观察（四川广播电视台 www.sctv.com），对应 NestJS src/sichuan/sichuan-stream.service.ts：
 * 官网目录解析频道播放地址，取流需调长江云网关 getLiveSecret 换取 auth_key 签名，
 * 清单与分片经本地代理重写并按需续签。
 */
class SichuanProvider : TvProvider {

    companion object {
        data class SichuanChannel(
            val vodId: String,
            val name: String,
            val url: String,
            val host: String,
            val path: String,
        )

        private const val CATALOG_PAGE = "https://www.sctv.com/channelLive"
        private const val AUTH_API = "https://gw.scgchc.com/exp/v1/anti/user/getLiveSecret"
        private val MEDIA_HOSTS = setOf(
            "sub-tvshowf.scgczm.com",
            "sub-hmmslivef.scgczm.com",
            "tvshowf.scgczm.com",
            "hmmslivef.scgczm.com",
            "mmslivef.scgchc.com",
        )
        private val MEDIA_HEADERS = mapOf(
            "User-Agent" to HlsProxy.BROWSER_UA,
            "Origin" to "https://www.sctv.com",
            "Referer" to CATALOG_PAGE,
        )
        private val NAME_OVERRIDES = mapOf(
            "新闻频道" to "四川新闻",
            "经济频道" to "四川经济",
            "文化旅游" to "四川文化旅游",
            "文旅体育" to "四川文旅体育",
            "影视文艺" to "四川影视文艺",
            "妇女儿童" to "四川妇女儿童",
        )
        private const val CATALOG_TTL_MS = 4 * 60 * 60 * 1000L

        private fun toChannel(url: String, officialName: String): SichuanChannel {
            val u = URL(url)
            val stem = u.path.substringAfterLast('/').removeSuffix(".m3u8")
            return SichuanChannel(
                vodId = stem,
                name = NAME_OVERRIDES[officialName] ?: officialName,
                url = u.toString(),
                host = u.host.lowercase(),
                path = u.path,
            )
        }

        /** 官网目录不可用时的兜底频道（与当前目录解析结果一致） */
        val CHANNEL_SOURCE: List<SichuanChannel> = listOf(
            toChannel("https://sub-tvshowf.scgczm.com/live/sctv1.m3u8", "四川卫视"),
            toChannel("https://sub-tvshowf.scgczm.com/live/sctv4.m3u8", "新闻频道"),
            toChannel("https://sub-tvshowf.scgczm.com/live/sctv3.m3u8", "文旅体育"),
            toChannel("https://sub-tvshowf.scgczm.com/live/sctv5.m3u8", "影视文艺"),
            toChannel("https://sub-tvshowf.scgczm.com/live/sctv7.m3u8", "妇女儿童"),
            toChannel("https://sub-tvshowf.scgczm.com/live/sctv9.m3u8", "四川乡村"),
            toChannel("https://sub-tvshowf.scgczm.com/live/kangba.m3u8", "康巴卫视"),
            toChannel("https://sub-hmmslivef.scgczm.com/live/4ksctv1.m3u8", "四川卫视4K超高清SDR"),
        )

        /** 未配置四川观察凭据时不提供任何频道，登录后解锁四川电视直播 */
        val CHANNELS: List<TvChannel>
            get() = if (CredentialStore.sichuanCredentials().configured) {
                CHANNEL_SOURCE.map { TvChannel("sichuan", it.vodId, it.name, "四川观察") }
            } else {
                emptyList()
            }

        @Volatile
        private var catalogCache: Pair<Long, List<SichuanChannel>>? = null
        private val catalogLock = Any()

        /** 官网目录解析（4 小时缓存），失败回退到固定频道表 */
        private fun catalog(): List<SichuanChannel> {
            val now = System.currentTimeMillis()
            catalogCache?.let { if (it.first > now) return it.second }
            synchronized(catalogLock) {
                catalogCache?.let { if (it.first > now) return it.second }
                val parsed = try {
                    val res = HttpUtil.get(CATALOG_PAGE, MEDIA_HEADERS, 12000)
                    if (res.status == 200) parseCatalog(res.text()) else emptyList()
                } catch (e: Exception) {
                    emptyList()
                }
                val channels = if (parsed.size >= 8) parsed else CHANNEL_SOURCE
                catalogCache = (now + CATALOG_TTL_MS) to channels
                return channels
            }
        }

        private fun parseCatalog(html: String): List<SichuanChannel> {
            val decoded = html.replace("\\\"", "\"").replace("\\/", "/")
            val pattern = Regex(
                "\\{\"id\":\"([^\"]+)\",\"name\":\"([^\"]+)\",\"playAddress\":\"(https:[^\"]+\\.m3u8[^\"]*)\""
            )
            val found = LinkedHashMap<String, SichuanChannel>()
            for (match in pattern.findAll(decoded)) {
                val name = match.groupValues[2].replace(Regex("\\s+"), " ").trim()
                if (name.isEmpty() || name.contains("购物")) continue
                val channel = try {
                    toChannel(match.groupValues[3], name)
                } catch (e: Exception) {
                    continue
                }
                if (channel.host !in MEDIA_HOSTS) continue
                if (!Regex("^[a-z0-9_-]+$", RegexOption.IGNORE_CASE).matches(channel.vodId)) continue
                found[channel.vodId] = channel
            }
            return found.values.toList()
        }

        fun validateAssetUrl(raw: String): URL {
            val u = try {
                URL(raw)
            } catch (e: Exception) {
                throw ApiError(403, "四川广电返回了无效媒体地址")
            }
            if (u.protocol != "https" ||
                u.host.lowercase() !in MEDIA_HOSTS ||
                !u.userInfo.isNullOrEmpty() ||
                (u.port != -1 && u.port != 443)
            ) {
                throw ApiError(403, "四川广电返回了非官方媒体地址")
            }
            return u
        }

        private fun withAuthKey(raw: String, authKey: String, host: String): String {
            val u = validateAssetUrl(raw)
            if (u.host.lowercase() != host) return u.toString()
            // 同名参数覆盖（对应 URLSearchParams.set），避免重复 auth_key
            val query = u.query.orEmpty().split('&')
                .filter { it.isNotEmpty() && !it.startsWith("auth_key=") }
                .joinToString("&")
            val target = "${u.protocol}://${u.host}${u.path}"
            return if (query.isEmpty()) {
                "$target?auth_key=${HttpUtil.urlEncode(authKey)}"
            } else {
                "$target?$query&auth_key=${HttpUtil.urlEncode(authKey)}"
            }
        }
    }

    private data class SignedChannel(
        val url: String,
        val authKey: String,
        val host: String,
        val refreshAt: Long,
    )

    private val signedCache = ConcurrentHashMap<String, SignedChannel>()
    private val signedLocks = ConcurrentHashMap<String, Any>()

    override val module: String = "sichuan"

    private fun resolveChannel(vodId: String): SichuanChannel? {
        val key = vodId.trim()
        if (key.isEmpty()) return null
        return catalog().firstOrNull { it.vodId == key }
            ?: CHANNEL_SOURCE.firstOrNull { it.vodId == key }
    }

    private fun getSigned(channel: SichuanChannel, renew: Boolean = false): SignedChannel {
        val now = System.currentTimeMillis()
        if (!renew) {
            signedCache[channel.vodId]?.let { if (it.refreshAt > now) return it }
        }
        synchronized(HttpUtil.lockFor(signedLocks, channel.vodId)) {
            if (!renew) {
                signedCache[channel.vodId]?.let { if (it.refreshAt > System.currentTimeMillis()) return it }
            }
            val cached = signedCache[channel.vodId]
            return try {
                val signed = requestSign(channel)
                signedCache[channel.vodId] = signed
                signed
            } catch (e: Exception) {
                if (renew || cached == null || cached.refreshAt <= now) throw e
                cached
            }
        }
    }

    private fun requestSign(channel: SichuanChannel): SignedChannel {
        val credentials = CredentialStore.sichuanCredentials()
        if (!credentials.configured) {
            throw ApiError(403, "请先在凭据菜单登录四川观察账号（短信验证码）")
        }
        val endpoint = "$AUTH_API?streamName=${HttpUtil.urlEncode(channel.path)}" +
            "&host=${HttpUtil.urlEncode(channel.host)}"
        val headers = MEDIA_HEADERS + mapOf(
            "Authorization" to if (credentials.token.startsWith("Bearer ")) {
                credentials.token
            } else {
                "Bearer ${credentials.token}"
            },
        )
        val res = HttpUtil.get(endpoint, headers, 10000)
        if (res.status != 200) throw RuntimeException("四川取流签名 HTTP ${res.status}")
        val json = try {
            JSONObject(res.text())
        } catch (e: Exception) {
            throw RuntimeException("四川取流签名返回无效 JSON")
        }
        if (json.opt("rs") != 200) {
            val message = json.optString("error").ifEmpty { "四川取流签名失败" }
            throw RuntimeException(message)
        }
        val data = json.optJSONObject("data") ?: throw RuntimeException("四川取流签名缺少 data")
        val authKey = data.optString("auth_key").ifEmpty { data.optString("secret") }
            .removePrefix("auth_key=")
        if (authKey.isEmpty()) throw RuntimeException("四川取流签名缺少 auth_key")
        val expiresIn = data.optLong("expires_in").let { if (it > 0) it else 3600L }
        val refreshAt = System.currentTimeMillis() + maxOf((expiresIn - 60) * 1000, expiresIn * 900)
        return SignedChannel(withAuthKey(channel.url, authKey, channel.host), authKey, channel.host, refreshAt)
    }

    private fun segUrl(base: String, vodId: String, asset: String): String =
        "$base/api/sichuan/seg?u=${HlsProxy.encodeB64Url("$vodId|$asset")}" +
            "&b=${HlsProxy.encodeB64Url(base)}"

    private fun rewriteManifest(text: String, baseUrl: String, base: String, signed: SignedChannel, vodId: String): String {
        val out = StringBuilder()
        for (rawLine in text.split(Regex("\r?\n"))) {
            val line = rawLine.trim()
            if (line.isEmpty()) {
                out.append('\n')
                continue
            }
            if (line.startsWith("#")) {
                out.append(Regex("URI=\"([^\"]+)\"").replace(line) { m ->
                    val uri = m.groupValues[1]
                    if (uri.startsWith("data:", ignoreCase = true)) {
                        m.value
                    } else {
                        try {
                            val asset = withAuthKey(
                                HttpUtil.resolveUrl(baseUrl, uri),
                                signed.authKey,
                                signed.host,
                            )
                            "URI=\"${segUrl(base, vodId, asset)}\""
                        } catch (e: Exception) {
                            m.value
                        }
                    }
                }).append('\n')
                continue
            }
            try {
                val asset = withAuthKey(HttpUtil.resolveUrl(baseUrl, line), signed.authKey, signed.host)
                out.append(segUrl(base, vodId, asset)).append('\n')
            } catch (e: Exception) {
                out.append(line).append('\n')
            }
        }
        return out.toString()
    }

    private fun fetchUpstream(url: String, range: String?): HttpUtil.Response =
        HttpUtil.request(
            url,
            "GET",
            MEDIA_HEADERS + (if (range.isNullOrEmpty()) emptyMap() else mapOf("Range" to range)),
            null,
            12000,
            false,
        )

    override fun getPlaylist(baseUrl: String, params: Map<String, String>): PlaylistResult {
        val vodId = params["vodId"]?.trim().orEmpty()
        val channel = resolveChannel(vodId) ?: throw ApiError(403, "channel not supported")
        if (!CredentialStore.sichuanCredentials().configured) {
            throw ApiError(403, "请先在凭据菜单登录四川观察账号（短信验证码）")
        }
        val base = baseUrl.trimEnd('/')
        var signed = getSigned(channel)
        var res = fetchUpstream(signed.url, null)
        if (res.status != 200) {
            signed = getSigned(channel, true)
            res = fetchUpstream(signed.url, null)
        }
        if (res.status != 200) throw RuntimeException("四川官方清单 HTTP ${res.status}")
        val text = res.text()
        if (!text.trimStart().startsWith("#EXTM3U")) throw RuntimeException("四川官方清单不是 HLS")
        return PlaylistResult.M3u8(rewriteManifest(text, signed.url, base, signed, vodId))
    }

    override fun getSegment(params: Map<String, String>, range: String?): SegmentResult {
        val encoded = params["u"] ?: throw ApiError(403, "missing url")
        val decoded = try {
            HlsProxy.decodeB64Url(encoded)
        } catch (e: Exception) {
            throw ApiError(403, "invalid url")
        }
        val sep = decoded.indexOf('|')
        if (sep <= 0) throw ApiError(403, "invalid url")
        val vodId = decoded.substring(0, sep)
        val rawUrl = decoded.substring(sep + 1)
        validateAssetUrl(rawUrl)
        val base = params["b"]?.let {
            try {
                HlsProxy.decodeB64Url(it).trimEnd('/')
            } catch (e: Exception) {
                ""
            }
        }.orEmpty()
        val channel = resolveChannel(vodId) ?: throw ApiError(403, "channel not supported")

        var signed = getSigned(channel)
        var url = withAuthKey(rawUrl, signed.authKey, signed.host)
        var res = fetchUpstream(url, range)
        if (res.status == 403) {
            signed = getSigned(channel, true)
            url = withAuthKey(rawUrl, signed.authKey, signed.host)
            res = fetchUpstream(url, range)
        }
        if (res.status !in 200..299) throw RuntimeException("四川官方分片 HTTP ${res.status}")
        val isManifest = res.header("Content-Type").orEmpty().contains("mpegurl", ignoreCase = true) ||
            url.substringBefore('?').lowercase().endsWith(".m3u8")
        val contentType = if (isManifest) "application/vnd.apple.mpegurl; charset=utf-8" else "video/mp2t"
        if (res.status == 206) {
            return SegmentResult(206, res.body, res.header("Content-Range"), contentType)
        }
        val body = if (isManifest && base.isNotEmpty()) {
            rewriteManifest(res.text(), url, base, signed, vodId).toByteArray(Charsets.UTF_8)
        } else {
            res.body
        }
        return SegmentResult(res.status, body, null, contentType)
    }
}
