package com.clearotttv.tv.provider

import org.json.JSONObject
import java.net.URL
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** 湖南广电，对应 NestJS src/hn/hn.service.ts */
class HnProvider : TvProvider {
    companion object {
        private val CHANNEL_IDS = linkedMapOf(
            "hngj" to Pair("229", "湖南国际"),
            "hnjs" to Pair("280", "湖南经视"),
            "hnds" to Pair("346", "湖南都市"),
            "hnaw" to Pair("261", "湖南爱晚"),
            "hnyl" to Pair("344", "湖南娱乐"),
            "hndy" to Pair("221", "湖南电影"),
            "hndsj" to Pair("484", "湖南电视剧"),
            "jyjs" to Pair("316", "金鹰纪实"),
            "jykt" to Pair("287", "金鹰卡通"),
            "klcd" to Pair("218", "快乐垂钓"),
            "csxw" to Pair("269", "长沙新闻"),
            "cszf" to Pair("254", "长沙政法"),
            "klg" to Pair("267", "快乐购"),
        )

        val CHANNELS = CHANNEL_IDS.map { (vodId, v) ->
            TvChannel("hn", vodId, v.second, "湖南广电")
        }

        private const val SIGN_SALT = "LMFwh1k1m@pvt#Pt"
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/159.0.0.0 Safari/537.36"
        private val API_HEADERS = mapOf(
            "User-Agent" to UA,
            "Referer" to "https://www.mgtv.com/",
            "Origin" to "https://www.mgtv.com",
        )
        private val CDN_HEADERS = mapOf(
            "User-Agent" to UA,
            "Referer" to "https://www.mgtv.com/",
            "Origin" to "https://www.mgtv.com",
        )
        private val ALLOWED_HOSTS = listOf("mgtv.com", "hitv.com")
        private const val SEGMENT_CACHE_TTL_MS = 120 * 1000L
    }

    override val module: String = "hn"

    private data class CacheEntry(val buf: ByteArray, val exp: Long)
    private val segmentCache = ConcurrentHashMap<String, CacheEntry>()

    private fun resolveCameraId(channelId: String?, vodId: String?): String {
        if (!channelId.isNullOrEmpty()) return channelId
        val id = if (!vodId.isNullOrEmpty() && CHANNEL_IDS.containsKey(vodId)) vodId else "hnjs"
        return CHANNEL_IDS.getValue(id).first
    }

    private fun signParams(params: Map<String, String>): String {
        val sb = StringBuilder(SIGN_SALT)
        for (key in params.keys.sorted()) {
            sb.append(key).append(params.getValue(key))
        }
        sb.append(SIGN_SALT)
        return HttpUtil.md5Hex(sb.toString()).toUpperCase(Locale.US)
    }

    private fun buildSourceUrl(cameraId: String): String {
        val did = UUID.randomUUID().toString()
        val params = linkedMapOf(
            "cameraId" to cameraId,
            "activityId" to "",
            "platform" to "4",
            "appVersion" to "imgotv-pch5-1.2.3",
            "clientKey" to "pcweb",
            "auth_mode" to "1",
            "local_definition" to "",
            "init_definition" to "2",
            "did" to did,
            "uid" to "",
            "token" to "",
            "_t" to System.currentTimeMillis().toString(),
            "deviceId" to did,
            "hdts" to "h265,h264",
            "lls" to "1",
            "supportFlv" to "1",
        )
        val query = params.entries.joinToString("&") {
            "${it.key}=${HttpUtil.urlEncode(it.value)}"
        } + "&_support=10000000&sign=" + signParams(params)
        return "https://pwlp.bz.mgtv.com/v1/live/source?$query"
    }

    private fun fetchSourceUrl(cameraId: String): String {
        val res = HttpUtil.get(buildSourceUrl(cameraId), API_HEADERS, 10000)
        if (res.status !in 200..299) throw RuntimeException("source api ${res.status}")
        val json = try {
            JSONObject(res.text())
        } catch (e: Exception) {
            throw RuntimeException("source api invalid json")
        }
        val sources = json.optJSONObject("data")?.optJSONArray("sources")
        val code = json.opt("code")?.toString()?.toIntOrNull() ?: -1
        if (code != 0 || sources == null) {
            throw RuntimeException(json.optString("msg", "").ifEmpty { "source api failed" })
        }
        val candidates = ArrayList<Pair<Double, String>>()
        for (i in 0 until sources.length()) {
            val source = sources.optJSONObject(i) ?: continue
            val definition = source.opt("definition")?.toString()?.toDoubleOrNull() ?: 0.0
            val url = source.optString("url", "")
            if (url.isNotEmpty()) candidates.add(definition to url)
        }
        candidates.sortByDescending { it.first }
        return candidates.firstOrNull()?.second ?: throw RuntimeException("source api missing url")
    }

    private fun validateSegmentUrl(url: String): String {
        val u = try {
            URL(url)
        } catch (e: Exception) {
            throw ApiError(403, "invalid url")
        }
        if (u.protocol != "https" && u.protocol != "http") throw ApiError(403, "invalid url")
        val host = u.host?.lowercase() ?: throw ApiError(403, "invalid url")
        if (!ALLOWED_HOSTS.any { host == it || host.endsWith(".$it") }) {
            throw ApiError(403, "host not allowed")
        }
        return u.toString()
    }

    override fun getPlaylist(baseUrl: String, params: Map<String, String>): PlaylistResult {
        val cameraId = resolveCameraId(params["channelId"], params["vodId"])
        try {
            val sourceUrl = fetchSourceUrl(cameraId)
            val res = HttpUtil.get(sourceUrl, CDN_HEADERS, 10000)
            if (res.status !in 200..299) throw RuntimeException("upstream playlist ${res.status}")
            var text = res.text()
            var playlistUrl = res.finalUrl.ifEmpty { sourceUrl }
            if (!text.startsWith("#EXTM3U")) throw RuntimeException("upstream playlist invalid")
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
                if (variant.isEmpty()) throw RuntimeException("upstream playlist missing variant")
                val variantUrl = HttpUtil.resolveUrl(playlistUrl, variant)
                val vr = HttpUtil.get(variantUrl, CDN_HEADERS, 10000)
                if (vr.status !in 200..299) throw RuntimeException("upstream variant ${vr.status}")
                text = vr.text()
                playlistUrl = vr.finalUrl.ifEmpty { variantUrl }
            }

            val segBase = "$baseUrl/api/hn/seg?u="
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
                            try {
                                val abs = URL(URL(playlistUrl), uri).toString()
                                "URI=\"$segBase${HttpUtil.b64UrlEncode(abs.toByteArray(Charsets.UTF_8))}\""
                            } catch (e: Exception) {
                                m.value
                            }
                        }
                    }
                } else {
                    try {
                        val abs = URL(URL(playlistUrl), t).toString()
                        "$segBase${HttpUtil.b64UrlEncode(abs.toByteArray(Charsets.UTF_8))}"
                    } catch (e: Exception) {
                        line
                    }
                }
            }
            return PlaylistResult.M3u8(out)
        } catch (e: ApiError) {
            throw e
        } catch (e: Exception) {
            throw ApiError(403, e.message ?: "API not available")
        }
    }

    override fun getSegment(params: Map<String, String>, range: String?): SegmentResult {
        val encoded = params["u"]
        if (encoded.isNullOrEmpty()) throw ApiError(403, "missing url")
        val url = validateSegmentUrl(String(HttpUtil.b64UrlDecode(encoded), Charsets.UTF_8))
        val now = System.currentTimeMillis()
        val cached = segmentCache[url]?.takeIf { it.exp > now }?.buf
        val body = if (cached != null) {
            cached
        } else {
            val res = HttpUtil.get(url, CDN_HEADERS, 15000)
            if (res.status !in 200..299) throw RuntimeException("upstream segment ${res.status}")
            segmentCache[url] = CacheEntry(res.body, now + SEGMENT_CACHE_TTL_MS)
            if (segmentCache.size > 40) {
                val it = segmentCache.entries.iterator()
                while (it.hasNext()) {
                    val e = it.next()
                    if (e.value.exp <= now || segmentCache.size > 40) it.remove()
                }
            }
            res.body
        }
        return SegmentRange.slice(body, range)
    }
}
