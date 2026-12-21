package com.clearotttv.tv.provider

import org.json.JSONObject
import java.math.BigInteger
import java.security.KeyFactory
import java.security.SecureRandom
import java.security.spec.X509EncodedKeySpec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap

/** 看看新闻，对应 NestJS src/kankan/kankan.service.ts */
class KankanProvider : TvProvider {
    companion object {
        private val CHANNEL_IDS = linkedMapOf(
            "1" to "东方卫视",
            "2" to "新闻综合",
            "11" to "魔都眼",
            "5" to "第一财经",
            "12" to "新纪实",
            "10" to "五星体育",
            "4" to "都市频道",
            "9" to "哈哈炫动",
        )

        val CHANNELS = CHANNEL_IDS.map { (vodId, name) ->
            TvChannel("kankan", vodId, name, "看看新闻")
        }

        private const val API_BASE = "https://kapi.kankanews.com"
        private const val API_VERSION = "2.48.1"
        private const val API_VERSION_HEADER = "v1"
        private const val SIGN_SALT = "28c8edde3d61a0411511d3b1866f0636"
        private const val RSA_PUBLIC_KEY =
            "MIGfMA0GCSqGSIb3DQEBAQUAA4GNADCBiQKBgQDP5hzPUW5RFeE2xBT1ERB3hHZI" +
                "Votn/qatWhgc1eZof09qKjElFN6Nma461ZAwGpX4aezKP8Adh4WJj4u2O54xCXDt" +
                "wzKRqZO2oNZkuNmF2Va8kLgiEQAAcxYc8JgTN+uQQNpsep4n/o1sArTJooZIF17E" +
                "tSqSgXDcJ7yDj5rc7wIDAQAB"
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/158.0.0.0 Safari/537.36"
        private const val BASE62 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
        private const val NONCE_CHARS = "abcdefghijklmnopqrstuvwxyz0123456789"
        private val CDN_HEADERS = mapOf(
            "User-Agent" to UA,
            "Referer" to "https://live.kankanews.com/",
            "Origin" to "https://live.kankanews.com",
            "Accept" to "*/*",
        )
        private val random = SecureRandom()
        private val M_UUID: String = String(CharArray(21) {
            BASE62[random.nextInt(BASE62.length)]
        })
    }

    override val module: String = "kankan"

    private data class CacheEntry(val url: String, val exp: Long)
    private val liveCache = ConcurrentHashMap<String, CacheEntry>()
    @Volatile
    private var timeOffset = 0L
    @Volatile
    private var timeOffsetExp = 0L

    private val rsaN: BigInteger by lazy {
        val der = HttpUtil.b64Decode(RSA_PUBLIC_KEY)
        val key = KeyFactory.getInstance("RSA")
            .generatePublic(X509EncodedKeySpec(der)) as java.security.interfaces.RSAPublicKey
        key.modulus
    }
    private val rsaE: BigInteger by lazy {
        val der = HttpUtil.b64Decode(RSA_PUBLIC_KEY)
        val key = KeyFactory.getInstance("RSA")
            .generatePublic(X509EncodedKeySpec(der)) as java.security.interfaces.RSAPublicKey
        key.publicExponent
    }

    private fun resolveChannelId(vodId: String?): String {
        if (vodId.isNullOrEmpty()) return CHANNELS[0].vodId
        if (CHANNEL_IDS.containsKey(vodId)) return vodId
        CHANNELS.firstOrNull { it.name == vodId }?.let { return it.vodId }
        if (Regex("^\\d+$").matches(vodId)) return vodId
        return CHANNELS[0].vodId
    }

    private fun beijingDate(ms: Long): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("GMT+8")
        return fmt.format(Date(ms))
    }

    private fun randomNonce(): String = String(CharArray(8) {
        NONCE_CHARS[random.nextInt(NONCE_CHARS.length)]
    })

    private fun isHttpUrl(s: String): Boolean {
        return try {
            val u = java.net.URL(s)
            u.protocol == "http" || u.protocol == "https"
        } catch (e: Exception) {
            false
        }
    }

    private fun decryptLiveAddress(value: String): String {
        if (value.isEmpty()) return ""
        val buf = try {
            HttpUtil.b64Decode(value)
        } catch (e: Exception) {
            return ""
        }
        if (buf.isEmpty()) return ""
        val out = StringBuilder()
        val keyBytes = (rsaN.bitLength() + 7) / 8
        var off = 0
        while (off < buf.size) {
            val end = minOf(off + 128, buf.size)
            val block = buf.copyOfRange(off, end)
            if (block.size != 128) break
            val dec = try {
                val c = BigInteger(1, block)
                val m = c.modPow(rsaE, rsaN)
                val raw = m.toByteArray()
                val outBytes = ByteArray(keyBytes)
                val copyLen = minOf(raw.size, keyBytes)
                System.arraycopy(raw, raw.size - copyLen, outBytes, keyBytes - copyLen, copyLen)
                outBytes
            } catch (e: Exception) {
                return ""
            }
            var i = 0
            if (dec.size > 2 && dec[0].toInt() == 0 && dec[1].toInt() == 1) {
                i = 2
                while (i < dec.size && (dec[i].toInt() and 0xFF) == 0xFF) i++
                if (i < dec.size && dec[i].toInt() == 0) i++
            }
            out.append(String(dec, i, dec.size - i, Charsets.UTF_8))
            off += 128
        }
        return out.toString()
    }

    private fun getServerNowMs(force: Boolean = false): Long {
        val now = System.currentTimeMillis()
        if (!force && timeOffsetExp > now) return now + timeOffset
        try {
            val res = HttpUtil.get(
                "$API_BASE/timestamp",
                mapOf(
                    "User-Agent" to UA,
                    "Referer" to "https://live.kankanews.com/",
                    "Accept" to "application/json, text/plain, */*",
                ),
                5000,
            )
            if (res.status in 200..299) {
                val ts = try {
                    JSONObject(res.text()).optLong("timestamp", 0L)
                } catch (e: Exception) {
                    0L
                }
                if (ts > 0) {
                    timeOffset = ts - System.currentTimeMillis()
                    timeOffsetExp = System.currentTimeMillis() + 5 * 60 * 1000L
                    return ts
                }
            }
        } catch (e: Exception) {
            // 接口时间获取失败时退回本机时间
        }
        timeOffsetExp = System.currentTimeMillis() + 30 * 1000L
        return System.currentTimeMillis() + timeOffset
    }

    private fun signedHeaders(params: Map<String, String>, timestampSec: Long): Map<String, String> {
        val nonce = randomNonce()
        val merged = HashMap<String, String>()
        merged.putAll(params)
        merged["platform"] = "pc"
        merged["version"] = API_VERSION
        merged["nonce"] = nonce
        merged["timestamp"] = timestampSec.toString()
        merged["Api-Version"] = API_VERSION_HEADER
        val str = StringBuilder()
        for (k in merged.keys.sorted()) {
            str.append(k).append('=').append(merged[k]).append('&')
        }
        val sign = HttpUtil.md5Hex(HttpUtil.md5Hex(str.toString() + SIGN_SALT))
        return mapOf(
            "platform" to "pc",
            "version" to API_VERSION,
            "nonce" to nonce,
            "timestamp" to timestampSec.toString(),
            "Api-Version" to API_VERSION_HEADER,
            "sign" to sign,
            "m-uuid" to M_UUID,
            "User-Agent" to UA,
            "Referer" to "https://live.kankanews.com/",
            "Origin" to "https://live.kankanews.com",
            "Accept" to "application/json, text/plain, */*",
        )
    }

    private fun apiGet(pathname: String, params: Map<String, String> = emptyMap()): JSONObject {
        val nowMs = getServerNowMs()
        val headers = signedHeaders(params, nowMs / 1000)
        val qs = params.entries.joinToString("&") {
            "${HttpUtil.urlEncode(it.key)}=${HttpUtil.urlEncode(it.value)}"
        }
        val url = "$API_BASE$pathname" + if (qs.isNotEmpty()) "?$qs" else ""
        val res = HttpUtil.get(url, headers, 10000)
        if (res.status !in 200..299) throw RuntimeException("upstream api ${res.status}")
        val json = try {
            JSONObject(res.text())
        } catch (e: Exception) {
            throw RuntimeException("upstream api invalid json")
        }
        if (json.optString("code") != "1000") {
            throw RuntimeException("upstream api code ${json.optString("code")}")
        }
        return json
    }

    private fun fetchLiveUrl(channelId: String): String {
        val detail = apiGet(
            "/content/pc/tv/channel/detail",
            mapOf("channel_id" to channelId),
        ).optJSONObject("result") ?: JSONObject()
        val fromDetail = decryptLiveAddress(detail.optString("live_address"))
        if (isHttpUrl(fromDetail)) return fromDetail

        if (detail.optString("is_exist_program") != "1") {
            throw RuntimeException("live address missing")
        }

        val nowMs = getServerNowMs()
        val nowSec = nowMs / 1000.0
        val programs = apiGet(
            "/content/pc/tv/programs",
            mapOf("channel_id" to channelId, "date" to beijingDate(nowMs)),
        ).optJSONObject("result")?.optJSONArray("programs")
        var currentId: String? = null
        if (programs != null) {
            for (i in 0 until programs.length()) {
                val p = programs.optJSONObject(i) ?: continue
                val start = p.optString("start_time").toDoubleOrNull() ?: continue
                val end = p.optString("end_time").toDoubleOrNull() ?: continue
                if (start <= nowSec && nowSec < end) {
                    currentId = p.opt("id")?.toString()
                    break
                }
            }
        }
        if (currentId.isNullOrEmpty()) throw RuntimeException("current program not found")

        val program = apiGet(
            "/content/pc/tv/program/detail",
            mapOf("channel_program_id" to currentId),
        ).optJSONObject("result") ?: JSONObject()
        val live = program.optJSONObject("channel_info")?.optString("live_address") ?: ""
        val fromProgram = decryptLiveAddress(live)
        if (isHttpUrl(fromProgram)) return fromProgram

        if (program.optString("is_shield") == "1") {
            throw RuntimeException("current program is shielded")
        }
        throw RuntimeException("live address missing")
    }

    private fun getLiveUrl(channelId: String, force: Boolean): String {
        val now = System.currentTimeMillis()
        if (force) {
            liveCache.remove(channelId)
        } else {
            liveCache[channelId]?.let { if (it.exp > now) return it.url }
        }
        val url = fetchLiveUrl(channelId)
        liveCache[channelId] = CacheEntry(url, now + 60 * 1000L)
        return url
    }

    override fun getPlaylist(baseUrl: String, params: Map<String, String>): PlaylistResult {
        val channelId = resolveChannelId(params["channelId"]?.takeIf { it.isNotEmpty() } ?: params["vodId"])
        var lastErr: Throwable? = null
        for (attempt in 0..1) {
            try {
                val liveUrl = getLiveUrl(channelId, attempt > 0)
                val res = HttpUtil.get(liveUrl, CDN_HEADERS, 10000)
                if (res.status !in 200..299) {
                    liveCache.remove(channelId)
                    throw RuntimeException("upstream playlist ${res.status}")
                }
                var text = res.text()
                var playlistUrl = res.finalUrl.ifEmpty { liveUrl }
                if (!text.startsWith("#EXTM3U")) {
                    liveCache.remove(channelId)
                    throw RuntimeException("upstream playlist invalid")
                }

                if (text.contains("#EXT-X-STREAM-INF")) {
                    val lines = text.split(Regex("\r?\n"))
                    var variant = ""
                    var i = 0
                    while (i < lines.size && variant.isEmpty()) {
                        if (Regex("^#EXT-X-STREAM-INF").containsMatchIn(lines[i])) {
                            var j = i + 1
                            while (j < lines.size) {
                                val t = lines[j].trim()
                                if (t.isNotEmpty() && !t.startsWith("#")) {
                                    variant = t
                                    break
                                }
                                j++
                            }
                        }
                        i++
                    }
                    if (variant.isEmpty()) {
                        liveCache.remove(channelId)
                        throw RuntimeException("upstream playlist missing variant")
                    }
                    val variantUrl = HttpUtil.resolveUrl(playlistUrl, variant)
                    val vr = HttpUtil.get(variantUrl, CDN_HEADERS, 10000)
                    if (vr.status !in 200..299) {
                        liveCache.remove(channelId)
                        throw RuntimeException("upstream variant ${vr.status}")
                    }
                    text = vr.text()
                    playlistUrl = vr.finalUrl.ifEmpty { variantUrl }
                    if (!text.startsWith("#EXTM3U")) {
                        liveCache.remove(channelId)
                        throw RuntimeException("upstream variant invalid")
                    }
                }

                val out = text.split(Regex("\r?\n")).joinToString("\n") { line ->
                    val t = line.trim()
                    if (t.isEmpty()) {
                        line
                    } else if (t.startsWith("#")) {
                        Regex("URI=\"([^\"]+)\"").replace(line) { m ->
                            val uri = m.groupValues[1]
                            if (Regex("^data:", RegexOption.IGNORE_CASE).containsMatchIn(uri)) {
                                m.value
                            } else {
                                "URI=\"${HttpUtil.resolveUrl(playlistUrl, uri)}\""
                            }
                        }
                    } else {
                        HttpUtil.resolveUrl(playlistUrl, t)
                    }
                }
                return PlaylistResult.M3u8(out)
            } catch (e: Exception) {
                lastErr = e
                liveCache.remove(channelId)
            }
        }
        throw RuntimeException(lastErr?.message ?: "playlist failed")
    }
}
