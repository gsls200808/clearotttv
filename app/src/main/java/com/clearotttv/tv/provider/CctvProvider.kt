package com.clearotttv.tv.provider

import org.json.JSONArray
import org.json.JSONObject
import java.net.URL
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

/** 央视频 CCTV，对应 NestJS src/cctv/cctv.service.ts */
class CctvProvider : TvProvider {
    companion object {
        private val SOURCE = listOf(
            arrayOf("cctv1", "CCTV-1 综合"),
            arrayOf("cctv2", "CCTV-2 财经"),
            arrayOf("cctv3", "CCTV-3 综艺"),
            arrayOf("cctv4", "CCTV-4 中文国际（亚）"),
            arrayOf("cctv5", "CCTV-5 体育"),
            arrayOf("cctv5plus", "CCTV-5+ 体育赛事"),
            arrayOf("cctv6", "CCTV-6 电影"),
            arrayOf("cctv7", "CCTV-7 国防军事"),
            arrayOf("cctv8", "CCTV-8 电视剧"),
            arrayOf("cctvjilu", "CCTV-9 纪录"),
            arrayOf("cctv10", "CCTV-10 科教"),
            arrayOf("cctv11", "CCTV-11 戏曲"),
            arrayOf("cctv12", "CCTV-12 社会与法"),
            arrayOf("cctv13", "CCTV-13 新闻"),
            arrayOf("cctvchild", "CCTV-14 少儿"),
            arrayOf("cctv15", "CCTV-15 音乐"),
            arrayOf("cctv16", "CCTV-16 奥林匹克"),
            arrayOf("cctv17", "CCTV-17 农业农村"),
            arrayOf("cctveurope", "CCTV-4 中文国际（欧）"),
            arrayOf("cctvamerica", "CCTV-4 中文国际（美）"),
        )

        val CHANNELS = SOURCE.map { TvChannel("cctv", it[0], it[1], "央视网") }
        private val VOD_MAP = SOURCE.associate { it[0] to it[0] }

        private const val AUTH_SECRET = "a4220a71b31746908fa3e7fdd7a6852a"
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/158.0.0.0 Safari/537.36"
        private val UPSTREAM_HEADERS = mapOf(
            "Referer" to "https://tv.cctv.com/",
            "Origin" to "https://tv.cctv.com",
            "User-Agent" to UA,
            "Accept" to "*/*",
        )
        private val ALLOWED_HOSTS = listOf(
            "kcdnvip.com",
            "myqcloud.com",
            "bdydns.com",
            "volcfcdn.com",
            "cntv.cn",
            "cctv.com",
            "cctv.cn",
        )
    }

    override val module: String = "cctv"

    private data class SegEntry(val buf: ByteArray, val exp: Long)
    private val manifestCache = ConcurrentHashMap<String, String>()
    private val segmentCache = ConcurrentHashMap<String, SegEntry>()
    private val random = SecureRandom()

    private fun resolveChannelId(channelId: String?, vodId: String?): String {
        if (!channelId.isNullOrEmpty()) return channelId
        val id = vodId?.takeIf { VOD_MAP.containsKey(it) } ?: "cctv1"
        return VOD_MAP.getValue(id)
    }

    private fun fetchManifestUrl(channelId: String): String {
        val timestamp = System.currentTimeMillis()
        var rand = random.nextInt(1000)
        if (rand - 100 < 0) rand += 100
        val sign = HttpUtil.md5Hex("$channelId$timestamp$rand$AUTH_SECRET")
        val authKey = "$timestamp-$rand-$sign"
        val url = "https://vdnx.live.cntv.cn/api/v3/vdn/live?channel=$channelId&vn=1&pdrm=1" +
            "&uid=&hbss=$timestamp"
        try {
            val res = HttpUtil.get(
                url,
                mapOf(
                    "auth-key" to authKey,
                    "Referer" to "https://tv.cctv.com/",
                    "Origin" to "https://tv.cctv.com",
                    "User-Agent" to UA,
                ),
                10000,
            )
            if (res.status !in 200..299) throw ApiError(403, "API not available")
            val manifestUrl = JSONObject(res.text())
                .optJSONObject("manifest")
                ?.optString("hls_cdrm")
                ?: ""
            if (manifestUrl.isEmpty()) throw ApiError(403, "API not available")
            return manifestUrl
        } catch (e: ApiError) {
            throw e
        } catch (e: Exception) {
            throw ApiError(403, "API not available")
        }
    }

    private fun getManifestUrl(channelId: String): String {
        manifestCache[channelId]?.let { return it }
        val url = fetchManifestUrl(channelId)
        manifestCache[channelId] = url
        return url
    }

    override fun getPlaylist(baseUrl: String, params: Map<String, String>): PlaylistResult {
        val resolved = resolveChannelId(params["channelId"], params["vodId"])
        var text = ""
        var playlistUrl = ""
        var lastErr: Throwable? = null
        for (attempt in 0..1) {
            val manifestUrl = getManifestUrl(resolved)
            try {
                val res = HttpUtil.get(manifestUrl, UPSTREAM_HEADERS, 10000)
                if (res.status !in 200..299) {
                    manifestCache.remove(resolved)
                    throw RuntimeException("upstream playlist ${res.status}")
                }
                var curText = res.text()
                var curUrl = res.finalUrl.ifEmpty { manifestUrl }
                if (curText.contains("#EXT-X-STREAM-INF")) {
                    val lines = curText.split(Regex("\r?\n"))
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
                        manifestCache.remove(resolved)
                        throw RuntimeException("upstream playlist missing variant")
                    }
                    val variantUrl = HttpUtil.resolveUrl(curUrl, variant)
                    val vr = HttpUtil.get(variantUrl, UPSTREAM_HEADERS, 10000)
                    if (vr.status !in 200..299) {
                        manifestCache.remove(resolved)
                        throw RuntimeException("upstream variant ${vr.status}")
                    }
                    curText = vr.text()
                    curUrl = vr.finalUrl.ifEmpty { variantUrl }
                }
                text = curText
                playlistUrl = curUrl
                lastErr = null
                break
            } catch (e: Exception) {
                manifestCache.remove(resolved)
                lastErr = e
                if (attempt == 1) throw e
            }
        }
        if (lastErr != null) throw lastErr
        val segBase = "$baseUrl/api/cctv/seg?u="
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
                            val abs = HttpUtil.resolveUrl(playlistUrl, uri)
                            "URI=\"$segBase${HttpUtil.b64UrlEncode(abs.toByteArray(Charsets.UTF_8))}\""
                        } catch (e: Exception) {
                            m.value
                        }
                    }
                }
            } else {
                try {
                    val abs = HttpUtil.resolveUrl(playlistUrl, t)
                    "$segBase${HttpUtil.b64UrlEncode(abs.toByteArray(Charsets.UTF_8))}"
                } catch (e: Exception) {
                    line
                }
            }
        }
        return PlaylistResult.M3u8(out)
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

    override fun getSegment(params: Map<String, String>, range: String?): SegmentResult {
        val encoded = params["u"]
        if (encoded.isNullOrEmpty()) throw ApiError(403, "missing url")
        val url = validateSegmentUrl(String(HttpUtil.b64UrlDecode(encoded), Charsets.UTF_8))

        val now = System.currentTimeMillis()
        val cached = segmentCache[url]?.takeIf { it.exp > now }?.buf
        val full: ByteArray = if (cached != null) {
            cached
        } else {
            val res = HttpUtil.get(url, UPSTREAM_HEADERS, 15000)
            if (res.status !in 200..299) throw RuntimeException("upstream segment ${res.status}")
            var out = res.body
            if (out.size >= 188 && out[0].toInt() == 0x47) {
                val b64 = HttpUtil.b64Encode(out)
                val decryptedB64 = JsRuntime.call(
                    "cctv_decrypt",
                    JSONArray(listOf(b64)).toString(),
                    120000L,
                )
                out = HttpUtil.b64Decode(decryptedB64)
            }
            segmentCache[url] = SegEntry(out, now + 120000L)
            if (segmentCache.size > 40) {
                val it = segmentCache.entries.iterator()
                while (it.hasNext() && segmentCache.size > 40) {
                    val e = it.next()
                    if (e.value.exp <= now || segmentCache.size > 40) it.remove()
                }
            }
            out
        }
        return SegmentRange.slice(full, range)
    }
}
