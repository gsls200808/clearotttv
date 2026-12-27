package com.clearotttv.tv.provider

import org.json.JSONObject
import java.net.URL
import java.net.URLDecoder
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 中国视听（com.prc.chinaaudiovisual.app），对应 NestJS src/csst/csst-api.ts 与 csst.service.ts。
 * 频道目录取官方栏目接口快照（见 CsstChannels），已剔除 32 个上游不可播频道。
 * 电视/广播播放先走 app 签名接口获取上游地址，分片经本地代理并按来源重写播放列表。
 */
class CsstProvider : TvProvider {
    companion object {
        val CHANNELS: List<TvChannel> = CsstChannels.ALL

        private const val CSST_BASE = "https://api.chinaaudiovisual.cn"
        private const val CSST_VERSION = "1.1.4"
        private const val CSST_APP_TOKEN = "0faQcPpV3TUZlWIA69XwxCR4Vl0NUnHuVR8oYwBBRFE="

        // App 内置 AES-256-ECB 签名密钥
        private val SIGN_KEY = "01234567890123450123456789012345".toByteArray(Charsets.UTF_8)

        // App 运行时下发给 libytdecipher.so 的固定配置与盐
        private const val RADIO_DECRYPT_CONFIG = "3c495db49d233d1fd3cd1416a3fefe51"
        private const val RADIO_DECRYPT_SUFFIX = "xS559RXNm0P7JVekafsTqkozDbHhiLbr"
        private const val RADIO_DECRYPT_IV = "tXTUDEdBs5zGlvy3"
        private val RADIO_KEY =
            HttpUtil.md5Hex(RADIO_DECRYPT_CONFIG + RADIO_DECRYPT_SUFFIX).toByteArray(Charsets.UTF_8)

        // 上游 CDN（江西/广东/湖南4K 等）校验 App 内置 Ali 播放器的 UA，其他 UA 返回 403。
        private const val CSST_TV_UA =
            "aliplayer(appv=1.1.4&av=7.2.0&av2=7.2.0_44961357&os=android&ov=7.1.2&dm=PCLM10)"

        private const val SEGMENT_TTL_MS = 120000L
        private const val MAX_SEGMENT_CACHE = 60
        private val REDIRECT_STATUS = setOf(301, 302, 303, 307, 308)
        private val URI_ATTR_RE = Regex("URI=\"([^\"]+)\"")
        private val DIGITS_RE = Regex("^\\d+$")

        // 只记录由上游播放列表重写出来的分片域名，避免 /seg 变成任意 URL 代理。
        private val hostPolicy = ConcurrentHashMap<String, String>()

        private fun createSign(
            url: String,
            params: List<Pair<String, String>>,
            time: String = System.currentTimeMillis().toString(),
        ): String {
            val sortedParams = params.sortedBy { it.first }
                .joinToString("&") { "${it.first}=${it.second}" }
            val payload = "{\"time\":\"$time\",\"params\":\"$sortedParams\",\"url\":\"$url\"}"
                .replace("=", "\\u003d")
                .replace("&", "\\u0026")
            val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(SIGN_KEY, "AES"))
            return HttpUtil.b64Encode(cipher.doFinal(payload.toByteArray(Charsets.UTF_8)))
        }

        /** geHuaLive 跳转接口需要与 App 相同的 sign/version/referer 请求头。 */
        private fun createLiveHeaders(code: String): Map<String, String> = mapOf(
            "sign" to createSign("$CSST_BASE/storage/geHuaLive", listOf("code" to code)),
            "version" to CSST_VERSION,
            "referer" to CSST_BASE,
            "User-Agent" to "curl/8.7.0-DEV",
            "Accept" to "*/*",
        )

        /** 解密云听电台详情接口返回的 playURL（AES-256-CBC，PKCS7）。 */
        private fun decryptRadioUrl(cipherText: String): String {
            if (cipherText.isEmpty()) throw RuntimeException("empty radio play url")
            val plain = try {
                val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
                cipher.init(
                    Cipher.DECRYPT_MODE,
                    SecretKeySpec(RADIO_KEY, "AES"),
                    IvParameterSpec(RADIO_DECRYPT_IV.toByteArray(Charsets.UTF_8)),
                )
                String(cipher.doFinal(HttpUtil.b64Decode(cipherText)), Charsets.UTF_8)
            } catch (e: Exception) {
                throw RuntimeException("decrypt radio play url failed")
            }
            val index = plain.indexOf("ytType=")
            var url = if (index >= 0) plain.substring(0, index) else plain
            if (url.endsWith("&")) url = url.dropLast(1)
            if (!Regex("^https?://", RegexOption.IGNORE_CASE).containsMatchIn(url)) {
                throw RuntimeException("decrypted radio play url invalid")
            }
            return url
        }

        private fun postCsstJson(
            path: String,
            params: List<Pair<String, String>>,
            timeoutMs: Int = 15000,
        ): JSONObject {
            val allParams = params + listOf(
                "token" to HttpUtil.urlEncode(CSST_APP_TOKEN),
                "version" to CSST_VERSION,
            )
            val body = allParams.joinToString("&") { "${it.first}=${it.second}" }
            val sign = createSign("$CSST_BASE$path", allParams)
            val res = HttpUtil.request(
                "$CSST_BASE$path",
                "POST",
                mapOf(
                    "Content-Type" to "application/x-www-form-urlencoded",
                    "sign" to sign,
                ),
                body.toByteArray(Charsets.UTF_8),
                timeoutMs,
                followRedirects = false,
            )
            if (res.status !in 200..299) {
                throw RuntimeException("chinaaudiovisual api $path ${res.status}")
            }
            return try {
                JSONObject(res.text())
            } catch (e: Exception) {
                throw RuntimeException("chinaaudiovisual api $path invalid json")
            }
        }

        private fun objString(obj: JSONObject?, key: String): String? {
            val value = obj?.opt(key) ?: return null
            if (value == JSONObject.NULL) return null
            return if (value is String) value else value.toString()
        }

        private fun hasCsstError(payload: JSONObject?): Boolean {
            if (payload == null) return true
            if (payload.has("success") && payload.opt("success") == false) return true
            if (payload.has("code")) {
                val code = objString(payload, "code")?.toDoubleOrNull()
                if (code != null && code != 0.0 && code != 200.0) return true
            }
            return false
        }

        private fun csstErrorText(payload: JSONObject?): String {
            if (payload == null) return "error"
            val msg = objString(payload, "msg").orEmpty()
            if (msg.isNotEmpty()) return msg
            val message = objString(payload, "message").orEmpty()
            if (message.isNotEmpty()) return message
            val code = objString(payload, "code").orEmpty()
            return if (code.isNotEmpty() && code != "0") code else "error"
        }

        private fun isGeHuaLiveUrl(rawUrl: String): Boolean = try {
            URL(rawUrl).path == "/storage/geHuaLive"
        } catch (e: Exception) {
            false
        }

        private fun queryParam(rawUrl: String, name: String): String = try {
            val query = URL(rawUrl).query
            if (query.isNullOrEmpty()) {
                ""
            } else {
                var found = ""
                for (pair in query.split("&")) {
                    val idx = pair.indexOf('=')
                    val key = if (idx >= 0) pair.substring(0, idx) else pair
                    if (key == name) {
                        val value = if (idx >= 0) pair.substring(idx + 1) else ""
                        found = URLDecoder.decode(value, "UTF-8")
                        break
                    }
                }
                found
            }
        } catch (e: Exception) {
            ""
        }

        private fun tvHeaders(): Map<String, String> = mapOf(
            "Referer" to "$CSST_BASE/",
            "User-Agent" to CSST_TV_UA,
            "Accept" to "*/*",
        )

        private fun segmentHeaders(mode: String): Map<String, String> = when (mode) {
            "gehua" -> mapOf("User-Agent" to "curl/8.7.0-DEV", "Accept" to "*/*")
            "tv" -> tvHeaders()
            else -> emptyMap()
        }

        private fun isCertDateError(error: Throwable): Boolean {
            var cur: Throwable? = error
            var depth = 0
            while (cur != null && depth < 10) {
                if (cur is CertificateExpiredException || cur is CertificateNotYetValidException) return true
                val msg = cur.message.orEmpty().lowercase()
                if (msg.contains("expired") || msg.contains("not yet valid")) return true
                cur = cur.cause
                depth++
            }
            return false
        }

        /**
         * 手动跟随重定向：geHuaLive 会从 https 跳到 http（端口 8088），
         * HttpURLConnection 不会自动跟随跨协议跳转，导致央视等 geHuaLive 频道无法播放。
         */
        private fun csstHttpRequest(
            url: String,
            headers: Map<String, String>,
            timeoutMs: Int = 15000,
            redirects: Int = 4,
            insecureTls: Boolean = false,
        ): HttpUtil.Response {
            var currentUrl = url
            var remaining = redirects
            while (true) {
                val res = HttpUtil.request(
                    currentUrl, "GET", headers, null, timeoutMs,
                    followRedirects = false, insecureTls = insecureTls,
                )
                if (res.status in REDIRECT_STATUS && remaining > 0) {
                    val location = res.header("Location")
                    if (!location.isNullOrBlank()) {
                        currentUrl = try {
                            URL(URL(currentUrl), location).toString()
                        } catch (e: Exception) {
                            throw RuntimeException("chinaaudiovisual invalid redirect")
                        }
                        remaining--
                        continue
                    }
                }
                return res.copy(finalUrl = currentUrl)
            }
        }

        // App 内置 Aliplayer 不校验证书有效期；部分云南上游证书已过期但仍可播放。
        private fun requestTvUpstream(url: String, headers: Map<String, String>): HttpUtil.Response {
            return try {
                csstHttpRequest(url, headers)
            } catch (e: Exception) {
                if (!isCertDateError(e)) throw e
                csstHttpRequest(url, headers, insecureTls = true)
            }
        }

        private fun isPrivateHostname(hostname: String): Boolean {
            val host = hostname.lowercase()
            if (host == "localhost" || host.endsWith(".localhost") ||
                host.endsWith(".local") || host.contains(':')) {
                return true
            }
            val m = Regex("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$").matchEntire(host) ?: return false
            val a = m.groupValues[1].toIntOrNull() ?: -1
            val b = m.groupValues[2].toIntOrNull() ?: -1
            if (a == 0 || a == 10 || a == 127) return true
            if (a == 169 && b == 254) return true
            if (a == 172 && b in 16..31) return true
            if (a == 192 && b == 168) return true
            if (a == 100 && b in 64..127) return true
            return false
        }

        private fun rememberHost(rawUrl: String, mode: String) {
            try {
                val host = URL(rawUrl).host?.lowercase().orEmpty()
                if (host.isNotEmpty() && !hostPolicy.containsKey(host)) hostPolicy[host] = mode
            } catch (e: Exception) {
                // ignore invalid uri in playlist
            }
        }

        private fun segUrl(base: String, absolute: String): String {
            val u = HttpUtil.b64UrlEncode(absolute.toByteArray(Charsets.UTF_8))
            val b = HttpUtil.b64UrlEncode(base.toByteArray(Charsets.UTF_8))
            return "$base/api/csst/seg?u=$u&b=$b"
        }

        private fun rewritePlaylist(
            text: String,
            finalUrl: String,
            base: String,
            mode: String,
        ): String {
            return text.split(Regex("\\r?\\n")).joinToString("\n") { line ->
                val trimmed = line.trim()
                when {
                    trimmed.isEmpty() -> line
                    trimmed.startsWith("#") -> URI_ATTR_RE.replace(line) { m ->
                        val uri = m.groupValues[1]
                        if (uri.startsWith("data:", ignoreCase = true)) {
                            m.value
                        } else {
                            try {
                                val absolute = HttpUtil.resolveUrl(finalUrl, uri)
                                rememberHost(absolute, mode)
                                "URI=\"${segUrl(base, absolute)}\""
                            } catch (e: Exception) {
                                m.value
                            }
                        }
                    }

                    else -> try {
                        val absolute = HttpUtil.resolveUrl(finalUrl, trimmed)
                        rememberHost(absolute, mode)
                        segUrl(base, absolute)
                    } catch (e: Exception) {
                        line
                    }
                }
            }
        }
    }

    override val module: String = "csst"

    private data class CacheEntry(val body: ByteArray, val contentType: String, val exp: Long)

    private val segmentCache = ConcurrentHashMap<String, CacheEntry>()

    override fun getPlaylist(baseUrl: String, params: Map<String, String>): PlaylistResult {
        val id = params["vodId"]?.trim().orEmpty()
        if (id.isEmpty()) throw ApiError(403, "missing vodId")
        if (id.startsWith("r")) {
            val radioId = id.substring(1)
            if (!DIGITS_RE.matches(radioId)) throw ApiError(403, "invalid vodId")
            return PlaylistResult.M3u8(getRadioPlaylist(baseUrl, radioId))
        }
        if (!DIGITS_RE.matches(id)) throw ApiError(403, "invalid vodId")
        return PlaylistResult.M3u8(getTvPlaylist(baseUrl, id))
    }

    private fun getTvPlaylist(base: String, vodId: String): String {
        val payload = postCsstJson("/mediaasset/load", listOf("id" to vodId))
        if (hasCsstError(payload)) {
            throw RuntimeException("chinaaudiovisual mediaasset/load failed: ${csstErrorText(payload)}")
        }
        val rawUrl = objString(payload.optJSONObject("data"), "url")?.trim().orEmpty()
        if (rawUrl.isEmpty()) throw RuntimeException("chinaaudiovisual empty play url")

        var mode = "tv"
        var headers = tvHeaders()
        if (isGeHuaLiveUrl(rawUrl)) {
            val code = queryParam(rawUrl, "code")
            if (code.isEmpty()) throw RuntimeException("chinaaudiovisual geHuaLive missing code")
            mode = "gehua"
            headers = createLiveHeaders(code)
        } else {
            val parsed = try {
                URL(rawUrl)
            } catch (e: Exception) {
                throw RuntimeException("chinaaudiovisual invalid play url")
            }
            val protocol = parsed.protocol?.lowercase()
            if (protocol != "http" && protocol != "https") {
                throw RuntimeException("chinaaudiovisual unsupported play url")
            }
        }

        val res = if (mode == "tv") requestTvUpstream(rawUrl, headers) else csstHttpRequest(rawUrl, headers)
        if (res.status !in 200..299) throw RuntimeException("chinaaudiovisual playlist ${res.status}")
        val text = res.text()
        if (!text.trimStart().startsWith("#EXTM3U")) throw RuntimeException("chinaaudiovisual playlist invalid")
        return rewritePlaylist(text, res.finalUrl.ifEmpty { rawUrl }, base, mode)
    }

    private fun getRadioPlaylist(base: String, radioId: String): String {
        val payload = postCsstJson("/yunting/getYunTingRadioDetails", listOf("radioId" to radioId))
        if (hasCsstError(payload)) {
            throw RuntimeException("chinaaudiovisual radio details failed: ${csstErrorText(payload)}")
        }
        val data = payload.optJSONObject("data")
            ?: throw RuntimeException("chinaaudiovisual radio details empty")
        var lastError = "no radio hls url"
        for (field in listOf("playURLhighbrHLS", "playURLlowbrHLS")) {
            val encrypted = objString(data, field).orEmpty()
            if (encrypted.isEmpty()) continue
            val playUrl = try {
                decryptRadioUrl(encrypted)
            } catch (e: Exception) {
                lastError = e.message ?: "decrypt radio play url failed"
                continue
            }
            try {
                val res = csstHttpRequest(playUrl, emptyMap())
                if (res.status !in 200..299) {
                    lastError = "radio playlist ${res.status}"
                    continue
                }
                val text = res.text()
                if (!text.trimStart().startsWith("#EXTM3U")) {
                    lastError = "radio playlist invalid"
                    continue
                }
                return rewritePlaylist(text, res.finalUrl.ifEmpty { playUrl }, base, "radio")
            } catch (e: Exception) {
                lastError = e.message ?: "radio playlist failed"
            }
        }
        throw RuntimeException("chinaaudiovisual radio playlist failed: $lastError")
    }

    private fun sliceCached(cached: CacheEntry, range: String?): SegmentResult =
        SegmentRange.slice(cached.body, range).copy(contentType = cached.contentType)

    override fun getSegment(params: Map<String, String>, range: String?): SegmentResult {
        val encoded = params["u"]
        if (encoded.isNullOrEmpty()) throw ApiError(403, "missing url")
        val decoded = try {
            String(HttpUtil.b64UrlDecode(encoded), Charsets.UTF_8)
        } catch (e: Exception) {
            throw ApiError(403, "invalid url")
        }
        val target = try {
            URL(decoded)
        } catch (e: Exception) {
            throw ApiError(403, "invalid url")
        }
        val protocol = target.protocol?.lowercase()
        if (protocol != "http" && protocol != "https") throw ApiError(403, "invalid url")
        val host = target.host?.lowercase().orEmpty()
        val mode = hostPolicy[host]
        if (mode == null || isPrivateHostname(host)) throw ApiError(403, "host not allowed")

        val now = System.currentTimeMillis()
        segmentCache[decoded]?.let { if (it.exp > now) return sliceCached(it, range) }

        val headers = segmentHeaders(mode)
        val res = if (mode == "tv") requestTvUpstream(decoded, headers) else csstHttpRequest(decoded, headers)
        if (res.status !in 200..299) throw RuntimeException("chinaaudiovisual segment ${res.status}")

        val rawContentType = res.header("Content-Type").orEmpty()
            .substringBefore(';').trim().lowercase()
        val headLen = minOf(16, res.body.size)
        val head = String(res.body.copyOfRange(0, headLen), Charsets.ISO_8859_1).trimStart()
        if (rawContentType.contains("mpegurl") || head.startsWith("#EXTM3U")) {
            val base = params["b"]?.let {
                try {
                    String(HttpUtil.b64UrlDecode(it), Charsets.UTF_8)
                } catch (e: Exception) {
                    ""
                }
            }.orEmpty()
            val finalUrl = res.finalUrl.ifEmpty { decoded }
            val body = if (base.isNotEmpty()) {
                rewritePlaylist(res.text(), finalUrl, base, mode).toByteArray(Charsets.UTF_8)
            } else {
                res.body
            }
            return SegmentResult(200, body, null, "application/vnd.apple.mpegurl; charset=utf-8")
        }

        var contentType = if (rawContentType.isNotEmpty() && !rawContentType.contains("text/html")) {
            rawContentType
        } else {
            ""
        }
        if (contentType.isEmpty() || contentType == "application/octet-stream") {
            val path = target.path.orEmpty()
            val ext = if (path.contains('.')) path.substringAfterLast('.').lowercase() else ""
            when (ext) {
                "ts" -> contentType = "video/mp2t"
                "aac" -> contentType = "audio/aac"
                "m4s" -> contentType = "video/iso.segment"
                "mp4" -> contentType = "video/mp4"
                else -> if (contentType.isEmpty()) contentType = "video/mp2t"
            }
        }
        segmentCache[decoded] = CacheEntry(res.body, contentType, now + SEGMENT_TTL_MS)
        if (segmentCache.size > MAX_SEGMENT_CACHE) {
            for ((k, v) in segmentCache) {
                if (v.exp <= now || segmentCache.size > MAX_SEGMENT_CACHE) {
                    segmentCache.remove(k, v)
                }
            }
        }
        return SegmentRange.slice(res.body, range).copy(contentType = contentType)
    }
}
