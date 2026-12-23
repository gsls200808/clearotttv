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
        private const val SOURCE_REFRESH_MS = 5 * 60 * 1000L
        private const val SOURCE_RETRY_MS = 10 * 1000L
        private const val SOURCE_HARD_TTL_MS = 7 * 60 * 1000L
        private const val FAILURE_COOLDOWN_MS = 5 * 1000L
        private const val FORCE_RESIGN_GAP_MS = 15 * 1000L
        private val ENTRY_EXPIRE_RE = Regex("(?:^|&)es=(\\d+)(?:&|$)")
        private val PATH_PART_RE = Regex("^[A-Za-z0-9_-]+$")
    }

    override val module: String = "hn"

    private data class CacheEntry(val buf: ByteArray, val exp: Long)
    private data class SourceEntry(
        val url: String,
        val did: String,
        val refreshAt: Long,
        val hardExpiresAt: Long,
        var retryAt: Long,
    )
    private data class FailureEntry(val error: Exception, val until: Long)

    private val segmentCache = ConcurrentHashMap<String, CacheEntry>()
    private val sourceEntries = ConcurrentHashMap<String, SourceEntry>()
    private val sourceFailures = ConcurrentHashMap<String, FailureEntry>()
    private val forcedAt = ConcurrentHashMap<String, Long>()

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

    private fun buildSourceUrl(cameraId: String, did: String): String {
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

    private fun fetchSourceUrl(cameraId: String, did: String): String {
        var lastErr: Exception? = null
        for (attempt in 0 until 2) {
            try {
                val res = HttpUtil.get(buildSourceUrl(cameraId, did), API_HEADERS, 10000)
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
            } catch (e: Exception) {
                lastErr = e
                if (attempt == 0) {
                    try {
                        Thread.sleep(200)
                    } catch (ignored: InterruptedException) {
                        Thread.currentThread().interrupt()
                    }
                }
            }
        }
        throw lastErr ?: RuntimeException("source api failed")
    }

    /** 从入口 URL 的 base64 路径段解析 es（过期 epoch 秒），返回毫秒时间戳 */
    private fun parseEntryExpire(url: String): Long? {
        return try {
            val path = URL(url).path ?: return null
            for (part in path.split("/").filter { it.isNotEmpty() }) {
                if (!PATH_PART_RE.matches(part)) continue
                val decoded = try {
                    String(HttpUtil.b64UrlDecode(part), Charsets.UTF_8)
                } catch (e: Exception) {
                    continue
                }
                val m = ENTRY_EXPIRE_RE.find(decoded) ?: continue
                val seconds = m.groupValues[1].toLongOrNull() ?: continue
                return seconds * 1000L
            }
            null
        } catch (e: Exception) {
            null
        }
    }

    @Synchronized
    private fun getSourceEntry(cameraId: String, force: Boolean = false): SourceEntry {
        val now = System.currentTimeMillis()
        val hit = sourceEntries[cameraId]
        val usable = hit != null && hit.hardExpiresAt > now
        if (!force && hit != null && (hit.refreshAt > now || (usable && hit.retryAt > now))) return hit
        val failure = sourceFailures[cameraId]
        if (failure != null && failure.until > now && (force || !usable)) throw failure.error
        val did = hit?.did ?: UUID.randomUUID().toString()
        return try {
            val url = fetchSourceUrl(cameraId, did)
            val signedAt = System.currentTimeMillis()
            val esExpire = parseEntryExpire(url)
            val esCap = if (esExpire != null) {
                maxOf(0L, esExpire - signedAt - 60_000L)
            } else {
                SOURCE_HARD_TTL_MS
            }
            val hardExpiresAt = signedAt + minOf(SOURCE_HARD_TTL_MS, esCap)
            var refreshAt = signedAt + SOURCE_REFRESH_MS
            if (refreshAt > hardExpiresAt) refreshAt = hardExpiresAt
            val entry = SourceEntry(url, did, refreshAt, hardExpiresAt, 0L)
            sourceEntries[cameraId] = entry
            sourceFailures.remove(cameraId)
            entry
        } catch (e: Exception) {
            sourceFailures[cameraId] = FailureEntry(e, System.currentTimeMillis() + FAILURE_COOLDOWN_MS)
            if (force || hit == null || hit.hardExpiresAt <= System.currentTimeMillis()) throw e
            hit.retryAt = System.currentTimeMillis() + SOURCE_RETRY_MS
            hit
        }
    }

    @Synchronized
    private fun mayForceResign(cameraId: String): Boolean {
        val now = System.currentTimeMillis()
        val last = forcedAt[cameraId]
        if (last != null && now - last < FORCE_RESIGN_GAP_MS) return false
        forcedAt[cameraId] = now
        return true
    }

    private fun fetchPlaylist(sourceUrl: String): HttpUtil.Response {
        val res = HttpUtil.get(sourceUrl, CDN_HEADERS, 10000)
        if (res.status !in 200..299) throw RuntimeException("upstream playlist ${res.status}")
        return res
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
            var entry = getSourceEntry(cameraId)
            var res: HttpUtil.Response
            try {
                res = fetchPlaylist(entry.url)
            } catch (e: Exception) {
                if (!mayForceResign(cameraId)) throw e
                entry = getSourceEntry(cameraId, force = true)
                res = fetchPlaylist(entry.url)
            }
            var text = res.text()
            var playlistUrl = res.finalUrl.ifEmpty { entry.url }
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
