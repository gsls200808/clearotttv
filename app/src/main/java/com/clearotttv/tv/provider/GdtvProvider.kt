package com.clearotttv.tv.provider

import org.json.JSONArray
import org.json.JSONObject
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** 广东广电，对应 NestJS src/gdtv/gdtv.service.ts */
class GdtvProvider : TvProvider {
    companion object {
        private val SOURCE = listOf(
            arrayOf("gdws", "43", "广东卫视"),
            arrayOf("gdzj", "44", "广东珠江"),
            arrayOf("xwpd", "45", "广东新闻"),
            arrayOf("gdgg", "48", "广东民生"),
            arrayOf("gdty", "47", "广东体育"),
            arrayOf("nfws", "51", "大湾区卫视"),
            arrayOf("gdgj", "46", "大湾区卫视（海外版）"),
            arrayOf("gdys", "53", "广东影视"),
            arrayOf("gdzy", "16", "4K超高清"),
            arrayOf("gdse", "54", "广东少儿"),
            arrayOf("jjkt", "66", "嘉佳卡通"),
            arrayOf("nfgw", "42", "南方购物"),
            arrayOf("lnxq", "15", "岭南戏曲"),
            arrayOf("ydpd", "74", "广东移动"),
            arrayOf("lizhi", "100", "广东台经典剧"),
            arrayOf("jilupian", "94", "纪录片"),
            arrayOf("health", "99", "健康"),
            arrayOf("life", "102", "GRTN生活"),
        )

        val CHANNELS = SOURCE.map { TvChannel("gdtv", it[0], it[2], "广东广电") }
        private val VOD_MAP = SOURCE.associate { it[0] to it[1] }

        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/158.0.0.0 Safari/537.36"
        private const val DEVICE_ID = "WEB_90bc1ef0-fb96-11f1-b33a-332cab26e54c"
        private val API_HEADERS = mapOf(
            "user-agent" to UA,
            "referer" to "https://gdtv.cn/",
            "origin" to "https://gdtv.cn",
            "accept" to "application/json, text/plain, */*",
            "content-type" to "application/json",
        )
        private val CDN_HEADERS = mapOf(
            "user-agent" to UA,
            "referer" to "https://gdtv.cn/",
            "origin" to "https://gdtv.cn",
            "accept" to "*/*",
        )
        private val PREFLIGHT_HEADERS = mapOf(
            "Accept" to "*/*",
            "Access-Control-Request-Method" to "GET",
            "Access-Control-Request-Headers" to
                "content-type,x-itouchtv-ca-key,x-itouchtv-ca-signature,x-itouchtv-ca-timestamp," +
                "x-itouchtv-client,x-itouchtv-device-id",
            "Origin" to "https://gdtv.cn",
            "User-Agent" to UA,
            "Sec-Fetch-Mode" to "cors",
            "Sec-Fetch-Site" to "same-site",
            "Sec-Fetch-Dest" to "empty",
            "Referer" to "https://gdtv.cn/",
            "Accept-Language" to "zh-CN,zh;q=0.9",
        )
        private val ALLOWED_HOSTS = listOf("gdtv.cn", "grtn.cn", "itouchtv.cn")
        private const val WSNODE_TTL_MS = 90 * 1000L
    }

    override val module: String = "gdtv"

    private data class WsCache(val node: String, val exp: Long)
    private data class ManifestCache(val url: String, val exp: Long)
    private data class SegEntry(val buf: ByteArray, val exp: Long)
    private val nodeLock = Any()
    @Volatile
    private var wsnodeCache: WsCache? = null
    private val manifestCache = ConcurrentHashMap<String, ManifestCache>()
    private val segmentCache = ConcurrentHashMap<String, SegEntry>()

    private fun resolvePk(input: String?): String {
        if (input.isNullOrEmpty()) return VOD_MAP.getValue("gdws")
        VOD_MAP[input]?.let { return it }
        if (Regex("^\\d+$").matches(input)) return input
        return VOD_MAP.getValue("gdws")
    }

    private fun signedHeaders(method: String, url: String): Map<String, String> {
        val args = JSONArray(listOf(method, url, DEVICE_ID, "WEB_PC", ""))
        val signedJson = JsRuntime.call("gdtv_sign", args.toString())
        val obj = JSONObject(signedJson)
        val headers = HashMap<String, String>(API_HEADERS)
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            headers[k.lowercase()] = obj.optString(k)
        }
        return headers
    }

    private fun getWsnodeFromWs(node: String): String {
        val latch = CountDownLatch(1)
        val result = java.util.concurrent.atomic.AtomicReference<String?>(null)
        val error = java.util.concurrent.atomic.AtomicReference<String?>(null)
        val ws = RawWebSocket(
            host = "tcdn-ws.itouchtv.cn",
            port = 3800,
            path = "/connect",
            subprotocol = null,
            onOpen = { s ->
                try {
                    s.sendText(JSONObject().put("route", "getwsparam").put("message", node).toString())
                } catch (e: Exception) {
                    error.set(e.message ?: "send failed")
                    latch.countDown()
                }
            },
            onBinary = { _, _ -> },
            onText = { s, text ->
                try {
                    val j = JSONObject(text)
                    if (j.optInt("status", 0) == 201 && j.optString("wsnode").isNotEmpty()) {
                        result.set(j.optString("wsnode"))
                        latch.countDown()
                        Thread {
                            Thread.sleep(200)
                            s.close()
                        }.start()
                    }
                } catch (e: Exception) {
                    // ignore invalid frame
                }
            },
            onClose = {
                if (result.get() == null && error.get() == null) {
                    error.set("ws closed")
                    latch.countDown()
                }
            },
            extraHeaders = mapOf("Origin" to "https://gdtv.cn", "User-Agent" to UA),
        )
        Thread {
            try {
                ws.connect()
            } catch (e: Exception) {
                if (result.get() == null) {
                    error.set(e.message ?: "ws error")
                    latch.countDown()
                }
            }
        }.apply { isDaemon = true }.start()
        if (!latch.await(10, TimeUnit.SECONDS)) {
            try {
                ws.close()
            } catch (e: Exception) {
                // ignore
            }
            throw RuntimeException("ws timeout")
        }
        val r = result.get()
        if (r == null) {
            try {
                ws.close()
            } catch (e: Exception) {
                // ignore
            }
            throw RuntimeException(error.get() ?: "ws error")
        }
        return r
    }

    private fun getWsnode(force: Boolean): String {
        synchronized(nodeLock) {
            val now = System.currentTimeMillis()
            if (!force) {
                val cached = wsnodeCache
                if (cached != null && cached.exp > now) return cached.node
            }
            val url = "https://tcdn-api.itouchtv.cn/getParam"
            val res = HttpUtil.get(url, signedHeaders("GET", url), 10000)
            if (res.status !in 200..299) throw RuntimeException("getParam ${res.status}")
            val node = try {
                JSONObject(res.text()).optString("node")
            } catch (e: Exception) {
                ""
            }
            if (node.isEmpty()) throw RuntimeException("getParam missing node")
            val wsnode = getWsnodeFromWs(node)
            wsnodeCache = WsCache(wsnode, System.currentTimeMillis() + WSNODE_TTL_MS)
            return wsnode
        }
    }

    private fun preflight(url: String) {
        val res = HttpUtil.request(
            url,
            method = "OPTIONS",
            headers = PREFLIGHT_HEADERS,
            timeoutMs = 8000,
            followRedirects = false,
        )
        if (res.status !in 200..299) throw RuntimeException("preflight ${res.status}")
    }

    private fun requestDetail(pk: String, wsnode: String): String {
        val node = HttpUtil.b64Encode(wsnode.toByteArray(Charsets.UTF_8))
        val url = "https://gdtv-api.gdtv.cn/api/tv/v2/tvChannel/$pk?tvChannelPk=$pk&node=$node"
        preflight(url)
        val res = HttpUtil.get(url, signedHeaders("GET", url), 10000)
        if (res.status !in 200..299) throw RuntimeException("detail ${res.status}")
        val json = JSONObject(res.text())
        val playUrlStr = json.optString("playUrl").ifEmpty { "{}" }
        val playUrl = try {
            JSONObject(playUrlStr)
        } catch (e: Exception) {
            JSONObject()
        }
        val hd = playUrl.optString("hd")
        if (hd.isEmpty()) throw RuntimeException("playUrl missing hd")
        return hd
    }

    private fun fetchManifestUrl(pk: String, forceWsnode: Boolean): String {
        var lastErr: Throwable? = null
        for (attempt in 0..1) {
            try {
                val wsnode = getWsnode(forceWsnode || attempt > 0)
                return requestDetail(pk, wsnode)
            } catch (e: Exception) {
                lastErr = e
            }
        }
        throw RuntimeException(lastErr?.message ?: "detail failed")
    }

    private fun getManifestUrl(pk: String, force: Boolean): String {
        val now = System.currentTimeMillis()
        if (!force) {
            val cached = manifestCache[pk]
            if (cached != null && cached.exp > now) return cached.url
        }
        val url = fetchManifestUrl(pk, force)
        manifestCache[pk] = ManifestCache(url, System.currentTimeMillis() + 5 * 60 * 1000L)
        return url
    }

    override fun getPlaylist(baseUrl: String, params: Map<String, String>): PlaylistResult {
        val pk = resolvePk(
            params["pk"]?.takeIf { it.isNotEmpty() }
                ?: params["vodId"]?.takeIf { it.isNotEmpty() }
                ?: params["channelId"]
        )
        var text = ""
        var playlistUrl = ""
        var lastErr: Throwable? = null
        for (attempt in 0..1) {
            val manifestUrl = getManifestUrl(pk, attempt > 0)
            try {
                val res = HttpUtil.get(manifestUrl, CDN_HEADERS, 10000)
                if (res.status !in 200..299) {
                    manifestCache.remove(pk)
                    throw RuntimeException("upstream playlist ${res.status}")
                }
                var curText = res.text()
                var curUrl = res.finalUrl.ifEmpty { manifestUrl }
                if (!curText.startsWith("#EXTM3U")) {
                    manifestCache.remove(pk)
                    throw RuntimeException("upstream playlist invalid")
                }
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
                        manifestCache.remove(pk)
                        throw RuntimeException("upstream playlist missing variant")
                    }
                    val variantUrl = HttpUtil.resolveUrl(curUrl, variant)
                    val vr = HttpUtil.get(variantUrl, CDN_HEADERS, 10000)
                    if (vr.status !in 200..299) {
                        manifestCache.remove(pk)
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
                manifestCache.remove(pk)
                lastErr = e
                if (attempt == 1) throw e
            }
        }
        if (lastErr != null) throw lastErr
        val segBase = "$baseUrl/api/gdtv/seg?u="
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
            val res = HttpUtil.get(url, CDN_HEADERS, 15000)
            if (res.status !in 200..299) throw RuntimeException("upstream segment ${res.status}")
            val body = res.body
            segmentCache[url] = SegEntry(body, now + 120000L)
            if (segmentCache.size > 40) {
                val it = segmentCache.entries.iterator()
                while (it.hasNext() && segmentCache.size > 40) {
                    val e = it.next()
                    if (e.value.exp <= now || segmentCache.size > 40) it.remove()
                }
            }
            body
        }
        return SegmentRange.slice(full, range)
    }
}
