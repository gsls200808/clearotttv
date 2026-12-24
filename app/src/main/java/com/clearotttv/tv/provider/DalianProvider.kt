package com.clearotttv.tv.provider

import org.json.JSONObject
import java.net.URL
import java.net.URLEncoder

/**
 * 大连云电视直播流，对应 NestJS src/dalian/dalian.service.ts + dalian-auth.ts。
 * 仅移植正式电视直播链路（SM2 匿名媒体票据、目录探测与腾讯云 HLS 分片代理），不含 EPG。
 */
class DalianProvider : TvProvider {
    companion object {
        private const val API_ORIGIN = "https://wan-dlrm.dlrm.cn"
        private const val API_BASE = "$API_ORIGIN/app/"
        private const val APP_VERSION = "5.7.0"
        private const val UA = "DalianCloud/$APP_VERSION (Android; MediaX)"
        private const val APP_KEY = "mediax-dev-app"
        private const val STREAM_HOST = "livepull.dlrm.cn"
        private const val RESOURCE_HOST = "nginx-dlrm.dlrm.cn"

        private const val CATALOG_TTL_MS = 5 * 60 * 1000L
        private const val STALE_TTL_MS = 30 * 60 * 1000L
        private const val RETRY_TTL_MS = 60 * 1000L
        private const val REQUEST_TIMEOUT_MS = 10000
        private const val MAX_API_BYTES = 256 * 1024
        private const val MAX_MANIFEST_BYTES = 512 * 1024

        private val FORMAL_TV = linkedMapOf(
            7 to Pair("大连新闻综合", "新闻综合频道"),
            8 to Pair("大连生活", "生活频道"),
            9 to Pair("大连文体", "文体频道"),
        )

        private val FORMAL_ORDER = FORMAL_TV.keys.toList()
        private val STREAM_PATH_RE = Regex("^/dlrm/[0-9a-f-]{36}\\.m3u8$", RegexOption.IGNORE_CASE)
        private val SEGMENT_PATH_RE = Regex("^/dlrm/[0-9a-f-]{36}(-\\d+)?\\.(ts|m3u8)$", RegexOption.IGNORE_CASE)
        private val SEGMENT_NAME_RE = Regex("^/dlrm/[0-9a-f-]{36}-\\d+\\.ts$", RegexOption.IGNORE_CASE)
        private val PUBLIC_KEY_RE = Regex("^04[0-9a-f]{128}$", RegexOption.IGNORE_CASE)
        private val TOKEN_RE = Regex("^app\\.[A-Za-z0-9.]+$")

        internal data class DalianChannelRow(
            val id: Int,
            val name: String,
            val upstreamName: String,
            val url: String,
        )

        private data class MediaToken(
            val token: String,
            val timeout: Long,
            val key: String,
            val secret: String,
            val offsetMs: Long,
        )

        private data class CatalogCache(
            val rows: List<DalianChannelRow>,
            val expiresAt: Long,
            val staleUntil: Long,
            val retryAt: Long = 0L,
        )

        val CHANNELS: List<TvChannel> = FORMAL_TV.map { (id, info) ->
            TvChannel("dalian", "dalian-$id", info.first, "大连云")
        }

        @Volatile
        private var catalogCache: CatalogCache? = null

        private fun httpFailureText(status: Int): String =
            if (status == 404) {
                "被官网拦截（HTTP 404），通常是服务器不在中国大陆网络（在境外、香港，或出网走了境外代理）"
            } else {
                "HTTP ${status}"
            }

        private fun requestHttp(
            rawUrl: String,
            method: String = "GET",
            body: String? = null,
            headers: Map<String, String> = emptyMap(),
            timeoutMs: Int = REQUEST_TIMEOUT_MS,
        ): HttpUtil.Response {
            val u = try {
                URL(rawUrl)
            } catch (e: Exception) {
                throw RuntimeException("invalid upstream url")
            }
            val hs = HashMap<String, String>()
            hs["Accept"] = "application/json"
            hs["User-Agent"] = UA
            hs["Content-Type"] = "application/json"
            hs.putAll(headers)
            val res = HttpUtil.request(
                rawUrl,
                method = method,
                headers = hs,
                body = body?.toByteArray(Charsets.UTF_8),
                timeoutMs = timeoutMs,
                followRedirects = false,
            )
            val contentLength = res.header("Content-Length")?.toLongOrNull() ?: -1L
            if (contentLength > MAX_API_BYTES || res.body.size > MAX_API_BYTES) {
                throw RuntimeException("大连云响应过大")
            }
            if (res.status !in 200..299) {
                throw RuntimeException("大连云 ${u.path}：${httpFailureText(res.status)}")
            }
            return res.copy(finalUrl = rawUrl)
        }

        private fun requestJson(
            url: String,
            method: String = "GET",
            body: String? = null,
            headers: Map<String, String> = emptyMap(),
        ): JSONObject {
            val res = requestHttp(url, method, body, headers)
            if (res.finalUrl != url) throw RuntimeException("大连云接口发生重定向")
            return try {
                JSONObject(res.text())
            } catch (e: Exception) {
                throw RuntimeException("大连云响应不是 JSON")
            }
        }

        private fun decodeResponse(payload: JSONObject, privateKey: String, label: String): JSONObject {
            if (payload.optInt("status", -1) != 0) {
                throw RuntimeException(payload.optString("message").ifEmpty { "${label}状态 ${payload.opt("status")}" })
            }
            val data = payload.opt("data") as? String ?: throw RuntimeException("${label}解密失败")
            return try {
                JSONObject(String(DalianSm2.decrypt(privateKey, data), Charsets.UTF_8))
            } catch (e: Exception) {
                throw RuntimeException("${label}解密失败")
            }
        }

        private fun encrypt(key: String, value: String): String = "04" + DalianSm2.encrypt(key, value)

        private fun requestMediaToken(): MediaToken {
            val (privateKey, publicKey) = DalianSm2.generateKeyPair()
            val timePayload = requestJson("${API_BASE}time")
            if (timePayload.optInt("status", -1) != 0) {
                throw RuntimeException(timePayload.optString("message").ifEmpty { "大连云服务器时间无效" })
            }
            val serverTime = optLong(timePayload, "data")
            if (serverTime <= 0L) throw RuntimeException("大连云服务器时间无效")
            val offsetMs = serverTime - System.currentTimeMillis()

            val keyPayload = requestJson(
                "${API_BASE}security/keySecret",
                method = "POST",
                body = JSONObject().put("publicKey", publicKey).toString(),
            )
            val meta = decodeResponse(keyPayload, privateKey, "大连云动态参数")
            val key = meta.optString("key")
            val secret = meta.optString("secret")
            if (!PUBLIC_KEY_RE.matches(key) || secret.isEmpty()) {
                throw RuntimeException("大连云动态参数无效")
            }
            val receivedAt = System.currentTimeMillis()

            val tokenUrl = "${API_BASE}security/token?" + listOf(
                "type" to encrypt(key, "app"),
                "publicKey" to encrypt(key, publicKey),
                "key" to encrypt(key, APP_KEY),
                "secret" to encrypt(key, secret),
            ).joinToString("&") { (k, v) -> "$k=$v" }
            val tokenPayload = requestJson(
                tokenUrl,
                headers = mapOf("ticketV2" to "no", "Content-Type" to "application/x-www-form-urlencoded"),
            )
            val data = decodeResponse(tokenPayload, privateKey, "媒体令牌")
            val token = data.optString("token")
            val expire = optLong(meta, "expire")
            val keyTimeout = when {
                expire > 1_000_000_000_000L -> expire - offsetMs
                expire > 0L -> receivedAt + expire * 1000L
                else -> Long.MAX_VALUE
            }
            val timeout = optLong(data, "timeout") - offsetMs
            if (!TOKEN_RE.matches(token) || timeout <= System.currentTimeMillis()) {
                throw RuntimeException("媒体令牌内容无效或已过期")
            }
            return MediaToken(token, minOf(timeout, keyTimeout), key, secret, offsetMs)
        }

        private fun optLong(obj: JSONObject, key: String): Long {
            val value = obj.opt(key) ?: return 0L
            return when (value) {
                is Number -> value.toLong()
                is String -> value.trim().toLongOrNull() ?: value.trim().toDoubleOrNull()?.toLong() ?: 0L
                else -> 0L
            }
        }

        /** 电视目录会话；并发请求共用一次换票，401 时最多重新获取一次 */
        @Volatile
        private var mediaToken: MediaToken? = null

        @Synchronized
        private fun getMediaPayload(resource: String, params: Map<String, String>): JSONObject {
            if (resource != "channels" && resource != "programs") {
                throw RuntimeException("大连云接口类型无效")
            }
            var auth = mediaToken
            val now = System.currentTimeMillis()
            if (auth == null || auth.timeout <= now + 30_000L) {
                val fresh = requestMediaToken()
                mediaToken = fresh
                auth = fresh
            }
            val current = auth ?: throw RuntimeException("媒体令牌不可用")
            val payload = requestTv(resource, params, current)
            if (payload.optInt("status", -1) != 401) return payload
            mediaToken = null
            val refreshed = requestMediaToken()
            mediaToken = refreshed
            return requestTv(resource, params, refreshed)
        }

        private fun requestTv(
            resource: String,
            params: Map<String, String>,
            auth: MediaToken,
        ): JSONObject {
            val timestamp = System.currentTimeMillis() + auth.offsetMs
            val query = LinkedHashMap<String, String>(params)
            query["siteId"] = "1"
            query["siteID"] = "1"
            query["siteid"] = "1"
            query["appID"] = "1"
            query["timestamp"] = timestamp.toString()
            val qs = query.entries.joinToString("&") { (k, v) ->
                "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
            }
            val ticketV2 = encrypt(
                auth.key,
                JSONObject()
                    .put("token", auth.token)
                    .put("secret", auth.secret)
                    .put("timestamp", timestamp)
                    .toString(),
            )
            return requestJson(
                "${API_BASE}tv/$resource?$qs",
                headers = mapOf("ticketV2" to ticketV2, "source" to "APP"),
            )
        }

        private fun exactHttpsUrl(raw: Any?, hostname: String): URL? {
            val u = try {
                URL(raw?.toString().orEmpty())
            } catch (e: Exception) {
                return null
            }
            return if (u.protocol == "https" && u.host?.lowercase() == hostname &&
                u.userInfo.isNullOrEmpty() && u.ref.isNullOrEmpty() && u.port == -1
            ) {
                u
            } else {
                null
            }
        }

        fun officialStreamUrl(raw: Any?, now: Long = System.currentTimeMillis()): String {
            val url = exactHttpsUrl(raw, STREAM_HOST) ?: return ""
            if (!STREAM_PATH_RE.matches(url.path ?: "")) return ""
            val query = url.query ?: return ""
            val parts = query.split('&')
            val secret = parts.firstOrNull { it.startsWith("txSecret=") }?.substringAfter('=')
            val expiresHex = parts.firstOrNull { it.startsWith("txTime=") }?.substringAfter('=')
            if (secret == null || !Regex("^[0-9a-f]{64}$", RegexOption.IGNORE_CASE).matches(secret) ||
                expiresHex == null || !Regex("^[0-9a-f]{8}$", RegexOption.IGNORE_CASE).matches(expiresHex)
            ) {
                return ""
            }
            if (parts.any { it != "txSecret=$secret" && it != "txTime=$expiresHex" }) return ""
            val expiresAt = java.lang.Long.parseLong(expiresHex!!, 16) * 1000L
            return if (expiresAt > now + 60_000L) url.toString() else ""
        }

        private fun officialLogo(raw: Any?): String {
            val url = exactHttpsUrl(raw, RESOURCE_HOST) ?: return ""
            return if ((url.path ?: "").startsWith("/dlrm/site1/resource/tv/dlrm/")) url.toString() else ""
        }

        /** 仅归一化正式电视服务，不按显示名推断频道 */
        internal fun normalizeChannels(payload: JSONObject, now: Long = System.currentTimeMillis()): List<DalianChannelRow> {
            if (payload.optInt("status", -1) != 0) return emptyList()
            val channels = payload.optJSONObject("data")?.optJSONArray("channels") ?: return emptyList()
            val out = ArrayList<DalianChannelRow>()
            val seen = HashSet<Int>()
            for (i in 0 until channels.length()) {
                val channel = channels.optJSONObject(i) ?: continue
                val id = channel.optString("id").toIntOrNull() ?: continue
                val formal = FORMAL_TV[id] ?: continue
                if (id in seen || channel.optInt("siteID", -1) != 1 || channel.optInt("type", -1) != 1) continue
                val name = channel.optString("name").trim()
                if (name != formal.second || Regex("购物|测试|研发").containsMatchIn(name)) continue
                val url = officialStreamUrl(channel.opt("liveUrl"), now)
                if (url.isEmpty()) continue
                seen.add(id)
                out.add(DalianChannelRow(id, formal.first, formal.second, url))
            }
            return out.sortedBy { FORMAL_ORDER.indexOf(it.id) }
        }

        private fun upstreamHeaders(extra: Map<String, String> = emptyMap()): Map<String, String> = mapOf(
            "Accept" to "application/vnd.apple.mpegurl, application/x-mpegURL, */*",
            "User-Agent" to UA,
            "Referer" to "$API_ORIGIN/",
        ) + extra

        private fun assertResponseUrl(res: HttpUtil.Response, hostname: String): URL {
            val u = exactHttpsUrl(res.finalUrl.ifEmpty { null }, hostname)
                ?: throw RuntimeException("上游响应被重定向到非官方地址")
            return u
        }

        private fun requestMedia(url: String, timeoutMs: Int, maxRedirects: Int): HttpUtil.Response {
            var cur = url
            for (i in 0..maxRedirects) {
                val res = HttpUtil.request(
                    cur,
                    method = "GET",
                    headers = upstreamHeaders(),
                    timeoutMs = timeoutMs,
                    followRedirects = false,
                )
                val loc = res.header("Location")
                if ((res.status == 301 || res.status == 302 || res.status == 303 ||
                        res.status == 307 || res.status == 308) &&
                    !loc.isNullOrEmpty() && i < maxRedirects
                ) {
                    cur = HttpUtil.resolveUrl(cur, loc)
                    continue
                }
                return res.copy(finalUrl = cur)
            }
            throw RuntimeException("大连云媒体重定向次数过多")
        }

        internal fun probeLive(row: DalianChannelRow): Boolean {
            val res = requestMedia(row.url, 8000, 2)
            assertResponseUrl(res, STREAM_HOST)
            if (res.status !in 200..299) throw RuntimeException("HLS HTTP ${res.status}")
            val text = res.text()
            if (text.length > MAX_MANIFEST_BYTES) throw RuntimeException("官方地址清单过大")
            val lines = text.trim().split(Regex("\r?\n"))
            val segments = lines.filter { it.isNotEmpty() && !it.startsWith("#") }
            if (lines.isEmpty() || lines[0] != "#EXTM3U" ||
                !lines.any { it.startsWith("#EXTINF:") } || segments.isEmpty()
            ) {
                throw RuntimeException("官方地址没有返回正在产出的 HLS 清单")
            }
            val lastSeg = try {
                URL(URL(res.finalUrl.ifEmpty { row.url }), segments.last()).toString()
            } catch (e: Exception) {
                ""
            }
            val u = exactHttpsUrl(lastSeg, STREAM_HOST)
            if (u == null || !SEGMENT_NAME_RE.matches(u.path ?: "")) {
                throw RuntimeException("官方地址没有返回正在产出的 HLS 清单")
            }
            return true
        }

        @Synchronized
        private fun cachedCatalog(): List<DalianChannelRow> {
            val now = System.currentTimeMillis()
            val cached = catalogCache
            if (cached != null && (cached.expiresAt > now || cached.retryAt > now)) return cached.rows
            return try {
                val payload = getMediaPayload("channels", mapOf("type" to "1"))
                if (payload.optInt("status", -1) != 0) {
                    throw RuntimeException(payload.optString("message").ifEmpty { "频道目录状态 ${payload.opt("status")}" })
                }
                val catalog = normalizeChannels(payload)
                val rows = ArrayList<DalianChannelRow>()
                for (row in catalog) {
                    try {
                        probeLive(row)
                        rows.add(row)
                    } catch (e: Exception) {
                        // 单频道停播不拖掉其余频道
                    }
                }
                catalogCache = CatalogCache(rows, now + CATALOG_TTL_MS, now + STALE_TTL_MS)
                rows
            } catch (e: Exception) {
                if (cached == null || cached.staleUntil <= now) throw e
                catalogCache = cached.copy(retryAt = now + RETRY_TTL_MS)
                cached.rows
            }
        }

        private fun rewriteManifest(text: String, baseUrl: String, upstreamFinalUrl: String): String {
            val segBase = "$baseUrl/api/dalian/seg?u="
            val bParam = "&b=" + HttpUtil.b64UrlEncode(baseUrl.toByteArray(Charsets.UTF_8))
            return text.split(Regex("\r?\n")).joinToString("\n") { line ->
                val t = line.trim()
                if (t.isEmpty()) {
                    line
                } else if (t.startsWith("#")) {
                    Regex("URI=\"([^\"]+)\"").replace(line) { m ->
                        val uri = m.groupValues[1]
                        if (uri.startsWith("data:", ignoreCase = true)) {
                            m.value
                        } else {
                            try {
                                val abs = URL(URL(upstreamFinalUrl), uri).toString()
                                "URI=\"$segBase${HttpUtil.b64UrlEncode(abs.toByteArray(Charsets.UTF_8))}$bParam\""
                            } catch (e: Exception) {
                                m.value
                            }
                        }
                    }
                } else {
                    try {
                        val abs = URL(URL(upstreamFinalUrl), t).toString()
                        "$segBase${HttpUtil.b64UrlEncode(abs.toByteArray(Charsets.UTF_8))}$bParam"
                    } catch (e: Exception) {
                        line
                    }
                }
            }
        }
    }

    override val module: String = "dalian"

    override fun getPlaylist(baseUrl: String, params: Map<String, String>): PlaylistResult {
        val raw = params["vodId"]?.trim().orEmpty()
        val id = (if (raw.startsWith("dalian-")) raw.substring("dalian-".length) else raw).toIntOrNull()
        if (id == null || !FORMAL_TV.containsKey(id)) throw ApiError(404, "大连云频道引用格式错误")
        return try {
            val row = cachedCatalog().firstOrNull { it.id == id }
                ?: throw ApiError(404, "该大连频道当前没有真实在线直播")
            val url = officialStreamUrl(row.url)
            if (url.isEmpty()) throw RuntimeException("大连云返回的播放地址已过期或域名异常")
            val res = requestMedia(url, REQUEST_TIMEOUT_MS, 3)
            assertResponseUrl(res, STREAM_HOST)
            if (res.status !in 200..299) throw RuntimeException("upstream playlist ${res.status}")
            val text = res.text()
            if (!text.trimStart().startsWith("#EXTM3U")) throw RuntimeException("upstream playlist invalid")
            PlaylistResult.M3u8(rewriteManifest(text, baseUrl, res.finalUrl.ifEmpty { url }))
        } catch (e: ApiError) {
            throw e
        } catch (e: Exception) {
            throw ApiError(502, "大连云链接请求失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    override fun getSegment(params: Map<String, String>, range: String?): SegmentResult {
        val encoded = params["u"]
        if (encoded.isNullOrEmpty()) throw ApiError(403, "missing url")
        val urlText = String(HttpUtil.b64UrlDecode(encoded), Charsets.UTF_8)
        val u = try {
            URL(urlText)
        } catch (e: Exception) {
            throw ApiError(403, "invalid url")
        }
        if (u.protocol != "https" || u.host?.lowercase() != STREAM_HOST ||
            !SEGMENT_PATH_RE.matches(u.path ?: "")
        ) {
            throw ApiError(403, "host or path not allowed")
        }
        return try {
            val res = requestMedia(u.toString(), 15000, 3)
            assertResponseUrl(res, STREAM_HOST)
            if (res.status !in 200..299) throw RuntimeException("upstream segment ${res.status}")
            val ct = res.header("Content-Type").orEmpty().lowercase()
            val prefix = String(res.body, 0, minOf(7, res.body.size), Charsets.UTF_8)
            if (ct.contains("mpegurl") || ct.contains("m3u8") || prefix == "#EXTM3U") {
                val base = params["b"]?.let {
                    try { String(HttpUtil.b64UrlDecode(it), Charsets.UTF_8) } catch (e: Exception) { "" }
                }.orEmpty()
                val body = if (base.isNotEmpty()) {
                    rewriteManifest(res.text(), base, res.finalUrl.ifEmpty { u.toString() })
                        .toByteArray(Charsets.UTF_8)
                } else {
                    res.body
                }
                SegmentResult(200, body, null, "application/vnd.apple.mpegurl; charset=utf-8")
            } else {
                SegmentRange.slice(res.body, range)
            }
        } catch (e: ApiError) {
            throw e
        } catch (e: Exception) {
            throw ApiError(502, "大连云分片请求失败：${e.message ?: e.javaClass.simpleName}")
        }
    }
}
