package com.clearotttv.tv.provider

import org.json.JSONObject
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** 山东广电「闪电新闻 / 飞鹰」，对应 NestJS src/shandong/shandong.service.ts */
class ShandongProvider : TvProvider {

    companion object {
        val CHANNELS = listOf(
            TvChannel("shandong", "24581", "山东卫视", "山东广电"),
            TvChannel("shandong", "24584", "山东齐鲁", "山东广电"),
            TvChannel("shandong", "24602", "山东新闻", "山东广电"),
            TvChannel("shandong", "24587", "山东体育休闲", "山东广电"),
            TvChannel("shandong", "24596", "山东生活", "山东广电"),
            TvChannel("shandong", "24593", "山东综艺", "山东广电"),
            TvChannel("shandong", "24599", "山东农科", "山东广电"),
            TvChannel("shandong", "24590", "山东文旅", "山东广电"),
            TvChannel("shandong", "24605", "山东少儿", "山东广电"),
        )

        private const val PULSE = "https://feiying.litenews.cn/api/v1/auth/pulse"
        private const val EXCHANGE = "https://feiying.litenews.cn/api/v1/auth/exchange"
        private const val RESOLVED_TTL_MS = 300000L
        private const val BACKOFF_MS = 120000L
        private const val MIN_EXCHANGE_INTERVAL_MS = 500L
        private val IV = "0000000000000000".toByteArray(Charsets.UTF_8)
        private val FEIYING_HEADERS = mapOf(
            "User-Agent" to HlsProxy.BROWSER_UA,
            "Referer" to "https://v.iqilu.com/",
            "Origin" to "https://v.iqilu.com",
            "Accept" to "*/*",
            "Accept-Language" to "zh-CN,zh;q=0.9",
            "Sec-CH-UA-Platform" to "\"Windows\"",
            "Sec-CH-UA" to "\"Google Chrome\";v=\"159\", \"Not/A)Brand\";v=\"8\", \"Chromium\";v=\"159\"",
            "Sec-CH-UA-Mobile" to "?0",
            "Sec-Fetch-Dest" to "empty",
            "Sec-Fetch-Mode" to "cors",
            "Sec-Fetch-Site" to "cross-site",
        )
        private val MEDIA_PATH =
            Regex("^/[0-9]+/[A-Za-z0-9_-]+/(playlist\\.m3u8|(?:[A-Za-z0-9_-]+-)?[0-9]+\\.ts)$")
        private val CDN_PATH =
            Regex("^/streamlive302\\.iqilu\\.com/[0-9]+/[A-Za-z0-9_-]+/(playlist\\.m3u8|[0-9]+\\.ts)$")
        private val QUERY_KEYS = setOf(
            "k", "t", "txspiseq", "n", "m", "wsSession", "wsIPSercert",
            "wsBindIP", "wsserid", "wsApp",
        )
        private val CDN_HOST_RE = Regex("^[a-z0-9]+-streamlive302iqilucom\\.100ycdn\\.com$", RegexOption.IGNORE_CASE)

        fun validateUrl(raw: String): String {
            val u = try {
                URL(raw.trim())
            } catch (e: Exception) {
                throw ApiError(403, "山东广电返回了无效媒体地址")
            }
            val host = u.host.lowercase()
            val isDirect = host == "tstreamlive302.iqilu.com"
            val isCdn = CDN_HOST_RE.matches(host)
            val allowedHost = isDirect || isCdn || host == "streamlive302.iqilu.com"
            if (u.protocol != "https" ||
                !allowedHost ||
                !u.userInfo.isNullOrEmpty() ||
                u.port != -1 ||
                u.ref != null ||
                !(if (isCdn) CDN_PATH.matches(u.path) else MEDIA_PATH.matches(u.path))
            ) {
                throw ApiError(403, "山东广电返回了非官方媒体地址")
            }
            if (!u.query.isNullOrEmpty()) {
                for (pair in u.query.split('&')) {
                    val key = pair.substringBefore('=')
                    if (!QUERY_KEYS.contains(key)) throw ApiError(403, "山东广电返回了非官方媒体地址")
                }
            }
            return u.toString()
        }

        private fun aesCrypt(mode: Int, text: String, key: ByteArray): String {
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(mode, SecretKeySpec(key, "AES"), IvParameterSpec(IV))
            val input = if (mode == Cipher.ENCRYPT_MODE) {
                text.toByteArray(Charsets.UTF_8)
            } else {
                HttpUtil.b64Decode(text.trim())
            }
            val out = cipher.doFinal(input)
            return if (mode == Cipher.ENCRYPT_MODE) HttpUtil.b64Encode(out) else String(out, Charsets.UTF_8)
        }
    }

    override val module: String = "shandong"

    private val proxy = HlsProxy(
        module,
        { validateUrl(it) },
        insecureHosts = {
            it == "tstreamlive302.iqilu.com" ||
                it == "streamlive302.iqilu.com" ||
                CDN_HOST_RE.matches(it)
        },
        upstreamHeaders = { FEIYING_HEADERS + ("Sec-Fetch-Site" to "same-site") },
    )

    private val resolved = ConcurrentHashMap<String, Pair<String, Long>>()
    private val exchangeLock = Any()
    @Volatile
    private var backoffUntil = 0L
    @Volatile
    private var lastExchangeAt = 0L

    private fun getPulse(): Pair<String, String> {
        val res = HttpUtil.request(PULSE, "GET", FEIYING_HEADERS, null, 10000, false)
        if (res.status != 200) throw RuntimeException("山东广电 pulse HTTP ${res.status}")
        val data = try {
            JSONObject(res.text()).optJSONObject("data")
        } catch (e: Exception) {
            throw RuntimeException("山东广电 pulse 没有返回有效 JSON")
        }
        val a = data?.optString("a").orEmpty()
        val b = data?.optString("b").orEmpty()
        if (a.isEmpty() || b.isEmpty()) throw RuntimeException("山东广电 pulse 参数缺失")
        return a to b
    }

    private fun exchange(cid: String): String {
        val (a, b) = getPulse()
        val key = a.toByteArray(Charsets.UTF_8)
        val t = System.currentTimeMillis().toString()
        val s = HttpUtil.md5Hex("$cid$t$b")
        val body = aesCrypt(Cipher.ENCRYPT_MODE, "{\"channelMark\":\"$cid\"}", key)
        val res = HttpUtil.request(
            "$EXCHANGE?t=$t&s=$s",
            "POST",
            FEIYING_HEADERS + ("Content-Type" to "text/plain"),
            body.toByteArray(Charsets.UTF_8),
            10000,
            false,
        )
        if (res.status == 403) backoffUntil = System.currentTimeMillis() + BACKOFF_MS
        if (res.status != 200) throw RuntimeException("山东广电换取接口 HTTP ${res.status}")
        val plain = aesCrypt(Cipher.DECRYPT_MODE, res.text(), key)
        val data = try {
            JSONObject(plain).optString("data")
        } catch (e: Exception) {
            throw RuntimeException("山东广电换取接口没有返回有效 JSON")
        }
        if (data.isEmpty()) throw RuntimeException("山东广电换取接口没有返回播放地址")
        return validateUrl(data)
    }

    private fun throttledExchange(cid: String): String = synchronized(exchangeLock) {
        val wait = MIN_EXCHANGE_INTERVAL_MS - (System.currentTimeMillis() - lastExchangeAt)
        if (wait > 0) Thread.sleep(wait)
        lastExchangeAt = System.currentTimeMillis()
        exchange(cid)
    }

    private fun resolve(vodId: String): String {
        val now = System.currentTimeMillis()
        val cached = resolved[vodId]
        if (cached != null && cached.second > now) return cached.first
        if (now < backoffUntil) {
            if (cached != null) return cached.first
            throw RuntimeException("山东广电换取接口触发限流")
        }
        val url = try {
            throttledExchange(vodId)
        } catch (e: Exception) {
            if (cached != null) return cached.first
            if (backoffUntil > System.currentTimeMillis()) throw e
            throttledExchange(vodId)
        }
        resolved[vodId] = url to (System.currentTimeMillis() + RESOLVED_TTL_MS)
        return url
    }

    override fun getPlaylist(baseUrl: String, params: Map<String, String>): PlaylistResult {
        val vodId = params["vodId"].orEmpty()
        if (CHANNELS.none { it.vodId == vodId }) throw ApiError(403, "山东频道不存在")
        return proxy.getPlaylist(baseUrl, vodId, resolve = { resolve(vodId) })
    }

    override fun getSegment(params: Map<String, String>, range: String?): SegmentResult =
        proxy.getSegment(params, range)
}
