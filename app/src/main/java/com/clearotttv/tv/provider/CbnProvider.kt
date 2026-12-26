package com.clearotttv.tv.provider

import org.json.JSONObject
import java.net.URL
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** 中国广电（com.ai.obc.cbn.app），对应 NestJS src/cbn/cbn.service.ts */
class CbnProvider : TvProvider {
    companion object {
        private val SOURCE = listOf(
            Triple("cwjd", "30167", "重温经典"),
        )

        val CHANNELS = SOURCE.map { TvChannel("cbn", it.first, it.third, "中国广电") }

        private const val AUTH_API = "https://saleservice.5gtv.com.cn/v1/resourceProductRightsAuth"
        private const val AUTH_PATH = "/v1/resourceProductRightsAuth"
        private const val APP_UA = "okhttp/3.14.9"
        private val ALLOWED_SEGMENT_HOSTS = listOf("5gtv.com.cn")

        // App 内置 libsign 默认 appId=65463 派生出的 HMAC 密钥与签名常量
        private const val SIGN_KEY = "5975dcA1%6ADE4F\$A163670ed54F!2A46"
        private const val SIGN_CONST =
            "784c31c29f5888975442cfda784a95a5933e9c443807bb351183ff6757829a23"
        private const val NONCE_ALPHABET =
            "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
        private const val SEGMENT_CACHE_TTL_MS = 120 * 1000L
        private const val SEGMENT_CACHE_MAX = 40
        private const val MAX_PLAYLIST_BYTES = 512 * 1024
        private val RANDOM = SecureRandom()
        private val URI_ATTR_RE = Regex("URI=\"([^\"]+)\"")
    }

    override val module: String = "cbn"

    private data class CacheEntry(val buf: ByteArray, val exp: Long)

    private val segmentCache = ConcurrentHashMap<String, CacheEntry>()

    private fun resolveResId(vodId: String?): String {
        val key = (if (vodId.isNullOrEmpty()) "cwjd" else vodId).trim()
        SOURCE.firstOrNull { it.first == key || it.second == key }?.let { return it.second }
        if (Regex("^\\d+$").matches(key)) return key
        throw ApiError(403, "channel not supported")
    }

    private fun createNonce(): String {
        val length = 4 + RANDOM.nextInt(4)
        val sb = StringBuilder(length)
        for (i in 0 until length) sb.append(NONCE_ALPHABET[RANDOM.nextInt(NONCE_ALPHABET.length)])
        return sb.toString()
    }

    private fun createSign(pathAndQuery: String): String {
        val timestamp = System.currentTimeMillis() / 1000
        val nonce = createNonce()
        val message = "$pathAndQuery-$timestamp-$nonce-$SIGN_CONST"
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(SIGN_KEY.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val digest = HttpUtil.hex(mac.doFinal(message.toByteArray(Charsets.UTF_8)))
        return "$timestamp-$nonce-$digest"
    }

    private fun appHeaders(pathAndQuery: String): Map<String, String> = linkedMapOf(
        "locInfo" to "{\"country\":\"\",\"province\":\"\",\"city\":\"\"}",
        "Content-Type" to "application/json; charset=UTF-8",
        "Accept" to "application/json",
        "channelId" to "cbn",
        "deviceType" to "2048",
        "releaseVersion" to "2.3.4",
        "releaseVersionCode" to "234",
        "sign" to createSign(pathAndQuery),
        "uId" to "",
        "os" to "Android",
        "deviceId" to "110c1873b6584ccc",
        "API-VERSION" to "2",
        "orgCode" to "",
        "token" to "",
        "isGd" to "",
        "uisdk" to "1.8.4_1.3.7",
        "unionDeviceType" to "20481",
        "User-Agent" to APP_UA,
    )

    private fun parseJson(body: ByteArray, stage: String): JSONObject =
        try {
            JSONObject(String(body, Charsets.UTF_8))
        } catch (e: Exception) {
            throw RuntimeException("upstream $stage invalid json")
        }

    private fun getFinalPlayUrl(resId: String): String {
        val body = JSONObject().apply {
            put("resId", resId)
            put("resourceStreamId", resId)
        }.toString().toByteArray(Charsets.UTF_8)
        val authRes = HttpUtil.request(AUTH_API, "POST", appHeaders(AUTH_PATH), body, 15000)
        if (authRes.status !in 200..299) throw RuntimeException("upstream auth ${authRes.status}")
        val auth = parseJson(authRes.body, "auth")
        val authUrl = auth.optJSONObject("data")?.optString("url").orEmpty()
        if (auth.opt("code")?.toString() != "0" || authUrl.isEmpty()) {
            val reason = auth.optString("tip").ifEmpty { auth.optString("msg") }
                .ifEmpty { auth.opt("code")?.toString() ?: "empty url" }
            throw RuntimeException("upstream auth failed: $reason")
        }

        val dispatchedUrl = "$authUrl${if (authUrl.contains('?')) "&" else "?"}t=1&v=234"
        val dispatched = URL(dispatchedUrl)
        val signPath = dispatched.path + if (dispatched.query != null) "?${dispatched.query}" else ""
        val dispatchRes = HttpUtil.get(dispatchedUrl, appHeaders(signPath), 15000)
        if (dispatchRes.status !in 200..299) {
            throw RuntimeException("upstream dispatch ${dispatchRes.status}")
        }
        val dispatch = parseJson(dispatchRes.body, "dispatch")
        val finalUrl = dispatch.optJSONObject("data")?.optString("url").orEmpty()
        if (dispatch.opt("code")?.toString() != "0" || finalUrl.isEmpty()) {
            val reason = dispatch.optString("message")
                .ifEmpty { dispatch.opt("code")?.toString() ?: "empty url" }
            throw RuntimeException("upstream dispatch failed: $reason")
        }
        return finalUrl
    }

    override fun getPlaylist(baseUrl: String, params: Map<String, String>): PlaylistResult {
        val resId = resolveResId(params["vodId"])
        val finalUrl = getFinalPlayUrl(resId)
        val res = HttpUtil.get(
            finalUrl,
            mapOf("User-Agent" to APP_UA, "Accept" to "*/*"),
            15000,
        )
        if (res.status !in 200..299) throw RuntimeException("upstream playlist ${res.status}")
        if (res.body.size > MAX_PLAYLIST_BYTES) throw RuntimeException("upstream playlist too large")
        val text = res.text()
        if (!text.trimStart().startsWith("#EXTM3U")) throw RuntimeException("upstream playlist invalid")

        val origin = res.finalUrl.ifEmpty { finalUrl }
        val out = text.split(Regex("\\r?\\n")).joinToString("\n") { line ->
            val t = line.trim()
            when {
                t.isEmpty() -> line
                t.startsWith("#") -> line.replace(URI_ATTR_RE) { m ->
                    val uri = m.groupValues[1]
                    if (uri.startsWith("data:", ignoreCase = true)) {
                        m.value
                    } else {
                        "URI=\"$baseUrl/api/cbn/seg?u=${HttpUtil.b64UrlEncode(HttpUtil.resolveUrl(origin, uri).toByteArray(Charsets.UTF_8))}\""
                    }
                }
                else -> {
                    val abs = HttpUtil.resolveUrl(origin, t)
                    "$baseUrl/api/cbn/seg?u=${HttpUtil.b64UrlEncode(abs.toByteArray(Charsets.UTF_8))}"
                }
            }
        }
        return PlaylistResult.M3u8(out)
    }

    private fun validateSegmentUrl(url: String): URL {
        val u = try {
            URL(url)
        } catch (e: Exception) {
            throw ApiError(403, "invalid url")
        }
        val protocol = u.protocol?.lowercase()
        if (protocol != "https" && protocol != "http") throw ApiError(403, "invalid url")
        val host = u.host?.lowercase() ?: throw ApiError(403, "invalid url")
        if (!ALLOWED_SEGMENT_HOSTS.any { host == it || host.endsWith(".$it") }) {
            throw ApiError(403, "host not allowed")
        }
        return u
    }

    private fun fetchSegment(url: String): ByteArray {
        val now = System.currentTimeMillis()
        segmentCache[url]?.let { if (it.exp > now) return it.buf }

        val res = HttpUtil.get(
            url,
            mapOf("User-Agent" to APP_UA, "Accept" to "*/*"),
            20000,
        )
        if (res.status !in 200..299) throw RuntimeException("upstream segment ${res.status}")
        segmentCache[url] = CacheEntry(res.body, System.currentTimeMillis() + SEGMENT_CACHE_TTL_MS)
        if (segmentCache.size > SEGMENT_CACHE_MAX) {
            val expNow = System.currentTimeMillis()
            for ((k, v) in segmentCache) if (v.exp <= expNow) segmentCache.remove(k, v)
            while (segmentCache.size > SEGMENT_CACHE_MAX) {
                val it = segmentCache.keys.iterator()
                if (!it.hasNext()) break
                val k = it.next()
                segmentCache.remove(k)
            }
        }
        return res.body
    }

    override fun getSegment(params: Map<String, String>, range: String?): SegmentResult {
        val encoded = params["u"]
        if (encoded.isNullOrEmpty()) throw ApiError(403, "missing url")
        val url = try {
            String(HttpUtil.b64UrlDecode(encoded), Charsets.UTF_8)
        } catch (e: Exception) {
            throw ApiError(403, "invalid url")
        }
        validateSegmentUrl(url)
        return SegmentRange.slice(fetchSegment(url), range)
    }
}
