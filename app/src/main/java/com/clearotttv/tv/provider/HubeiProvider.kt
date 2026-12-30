package com.clearotttv.tv.provider

import org.json.JSONObject
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** 湖北广电「长江云」，对应 NestJS src/hubei/hubei.service.ts */
class HubeiProvider : TvProvider {

    companion object {
        val CHANNELS = listOf(
            TvChannel("hubei", "4491992", "湖北卫视", "湖北广电"),
            TvChannel("hubei", "4491993", "湖北经视", "湖北广电"),
            TvChannel("hubei", "4491994", "湖北综合", "湖北广电"),
            TvChannel("hubei", "4491996", "湖北影视", "湖北广电"),
            TvChannel("hubei", "4491998", "湖北教育", "湖北广电"),
            TvChannel("hubei", "4491999", "湖北垄上", "湖北广电"),
        )

        private const val PAGE_URL = "https://m.hbtv.com.cn/2025_live_audio?type=live"
        private const val LEECH_URL = "https://m.hbtv.com.cn/ajax/get_cdn_leech"
        private const val LIVEWEB_HOST = "remote-wa.cjyun.org.cn"
        private const val LIVEWEB_PATH = "/liveweb"
        private const val UA = HlsProxy.BROWSER_UA
        private const val PAGE_REFERER = "https://m.hbtv.com.cn/2025_live_audio?type=live"
        private const val PAGE_TTL_MS = 300000L
        private const val SIGNED_TTL_MS = 120000L
        private const val DIRECT_CHANNEL_ID = "4491992"
        private val ALLOWED_HOSTS = setOf(
            "live21-cjy.hbtv.com.cn",
            "live21.hbtv.com.cn",
            "limit-live24.cjyun.org.cn",
        )
        private val ALLOWED_QUERY = setOf("auth_key", "extrakey", "aalook", "_cjyun_stream")
        private val STREAM_LIST_RE = Regex("""id=["']live-stream-urls["'][^>]*>([\s\S]*?)</script>""", RegexOption.IGNORE_CASE)
        private val DIRECT_SOURCE_RE = Regex("directSource:\\s*\"([^\"]+)\"")

        fun validateUrl(raw: String): String {
            val u = try {
                URL(raw.trim())
            } catch (e: Exception) {
                throw ApiError(403, "湖北广电返回了无效媒体地址")
            }
            if (u.protocol != "https" ||
                !ALLOWED_HOSTS.contains(u.host.lowercase()) ||
                !u.userInfo.isNullOrEmpty() ||
                (u.port != -1 && u.port != 443) ||
                u.ref != null ||
                (!u.path.endsWith(".m3u8") && !u.path.endsWith(".ts"))
            ) {
                throw ApiError(403, "湖北广电返回了非官方媒体地址")
            }
            if (!u.query.isNullOrEmpty()) {
                for (pair in u.query.split('&')) {
                    if (!ALLOWED_QUERY.contains(pair.substringBefore('='))) {
                        throw ApiError(403, "湖北广电返回了非官方媒体地址")
                    }
                }
            }
            return u.toString()
        }

        private fun parseCookies(raw: String): Map<String, String> {
            val out = LinkedHashMap<String, String>()
            for (block in raw.split(Regex(",\\s*(?=[A-Za-z0-9_-]+=)"))) {
                val pair = block.substringBefore(';')
                val idx = pair.indexOf('=')
                if (idx > 0) out[pair.substring(0, idx).trim()] = pair.substring(idx + 1).trim()
            }
            return out
        }
    }

    override val module: String = "hubei"

    private class PageSession(
        val expires: Long,
        val cookies: Map<String, String>,
        val cookieHeader: String,
        val streams: Map<String, String>,
        val directSource: String,
    )

    @Volatile
    private var cookieHeader = ""
    private val proxy = HlsProxy(module, { validateUrl(it) }, upstreamHeaders = {
        mapOf("User-Agent" to UA, "Referer" to "https://m.hbtv.com.cn/") +
            (if (cookieHeader.isNotEmpty()) mapOf("Cookie" to cookieHeader) else emptyMap())
    })

    @Volatile
    private var session: PageSession? = null
    private val sessionLock = Any()
    @Volatile
    private var ws: RawWebSocket? = null
    private var heartbeat: Thread? = null
    private val wsLock = Any()
    private val signedCache = ConcurrentHashMap<String, Pair<Long, String>>()

    private fun getPageSession(force: Boolean = false): PageSession {
        val cur = session
        if (!force && cur != null && cur.expires > System.currentTimeMillis()) return cur
        return synchronized(sessionLock) {
            val now = session
            if (!force && now != null && now.expires > System.currentTimeMillis()) {
                now
            } else {
                val res = HttpUtil.request(
                    "$PAGE_URL&_cjyun_stream=${System.currentTimeMillis()}",
                    "GET", mapOf("User-Agent" to UA), null, 10000, false,
                )
                if (res.status != 200) throw RuntimeException("Hubei page ${res.status}")
                val cookies = parseCookies(res.header("Set-Cookie").orEmpty())
                val html = res.text()
                val matched = STREAM_LIST_RE.find(html) ?: throw RuntimeException("Hubei stream list missing")
                val streams = try {
                    val obj = JSONObject(matched.groupValues[1])
                    val map = HashMap<String, String>()
                    for (key in obj.keys()) map[key] = obj.optString(key)
                    map
                } catch (e: Exception) {
                    throw RuntimeException("Hubei stream list invalid")
                }
                val direct = DIRECT_SOURCE_RE.find(html)?.groupValues?.get(1).orEmpty()
                val ch = cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
                val s = PageSession(
                    System.currentTimeMillis() + PAGE_TTL_MS, cookies, ch, streams, direct,
                )
                session = s
                cookieHeader = ch
                s
            }
        }
    }

    private fun stopHeartbeat() {
        heartbeat?.interrupt()
        heartbeat = null
    }

    private fun dropLivewebLocked() {
        stopHeartbeat()
        ws?.close()
        ws = null
    }

    private fun dropLivewebSocketIf(sock: RawWebSocket) {
        synchronized(wsLock) {
            if (ws === sock) dropLivewebLocked()
        }
    }

    private fun dropLiveweb() {
        synchronized(wsLock) { dropLivewebLocked() }
    }

    /** 签名频道必须先在 liveweb 登记观看会话，否则 CDN 拒绝拉流（Referer ACL 403） */
    private fun ensureLiveweb() {
        synchronized(wsLock) {
            val current = ws
            if (current != null && current.isOpen()) return
            val s = getPageSession()
            dropLivewebLocked()
            val payload = JSONObject()
                .put("client_id", s.cookies["client-id"] ?: "")
                .put("aa_look", s.cookies["aa-look"] ?: "")
                .put("client_token", s.cookies["client-token"] ?: "")
                .toString()
            val ready = CountDownLatch(1)
            val error = arrayOf<Throwable?>(null)
            val sock = RawWebSocket(
                LIVEWEB_HOST, 443, LIVEWEB_PATH, null,
                onOpen = { openSock ->
                    openSock.sendText(payload)
                    val hb = Thread({
                        while (!openSock.isOpen()) {
                            try { Thread.sleep(10000L) } catch (e: InterruptedException) { return@Thread }
                            if (!openSock.isOpen()) {
                                dropLivewebSocketIf(openSock)
                                return@Thread
                            }
                            openSock.sendText(payload)
                        }
                    }, "hubei-liveweb-heartbeat")
                    hb.isDaemon = true
                    heartbeat = hb
                    hb.start()
                    ready.countDown()
                },
                onBinary = { _, _ -> },
                onText = { _, _ -> },
                onClose = { closedSock ->
                    if (ws === closedSock) {
                        stopHeartbeat()
                        ws = null
                    }
                    ready.countDown()
                },
                extraHeaders = mapOf(
                    "Cookie" to s.cookieHeader,
                    "Origin" to "https://m.hbtv.com.cn",
                    "User-Agent" to UA,
                ),
            )
            ws = sock
            val thread = Thread({
                try {
                    sock.connect()
                } catch (e: Exception) {
                    error[0] = e
                    ready.countDown()
                    dropLivewebSocketIf(sock)
                }
            }, "hubei-liveweb")
            thread.isDaemon = true
            thread.start()
            if (!ready.await(10, TimeUnit.SECONDS)) {
                dropLivewebSocketIf(sock)
                throw RuntimeException("Hubei liveweb timeout")
            }
            error[0]?.let { throw RuntimeException("Hubei liveweb error") }
            if (ws !== sock || !sock.isOpen()) throw RuntimeException("Hubei liveweb closed")
        }
    }

    private fun leech(template: String, s: PageSession): String {
        val query = "url=${URLEncoder.encode(template, "UTF-8")}" +
            "&client-id=${URLEncoder.encode(s.cookies["client-id"] ?: "", "UTF-8")}" +
            "&_=${System.currentTimeMillis()}"
        val res = HttpUtil.request(
            "$LEECH_URL?$query",
            "GET",
            mapOf(
                "User-Agent" to UA,
                "X-Requested-With" to "XMLHttpRequest",
                "Referer" to PAGE_REFERER,
                "Cookie" to s.cookieHeader,
            ),
            null, 10000, false,
        )
        if (res.status != 200) throw RuntimeException("Hubei leech ${res.status}")
        val data = try {
            JSONObject(res.text()).optString("data")
        } catch (e: Exception) {
            throw RuntimeException("Hubei leech invalid")
        }
        if (data.isEmpty()) throw RuntimeException("Hubei leech empty")
        return validateUrl(data)
    }

    private fun templateFor(s: PageSession, vodId: String): String? =
        s.streams[vodId] ?: if (vodId == DIRECT_CHANNEL_ID) s.directSource else null

    private fun resolve(vodId: String): String {
        val cached = signedCache[vodId]
        val now = System.currentTimeMillis()
        if (cached != null && cached.first > now) return cached.second

        var s: PageSession
        var template: String?
        try {
            s = getPageSession()
            template = templateFor(s, vodId)
        } catch (e: Exception) {
            session = null
            s = getPageSession(true)
            template = templateFor(s, vodId)
        }
        if (template.isNullOrEmpty()) throw RuntimeException("Hubei channel not found")

        if (template.contains("limit-live24")) {
            val url = validateUrl(template)
            signedCache[vodId] = (System.currentTimeMillis() + SIGNED_TTL_MS) to url
            return url
        }
        try {
            ensureLiveweb()
            val url = leech(template, s)
            signedCache[vodId] = (System.currentTimeMillis() + SIGNED_TTL_MS) to url
            return url
        } catch (err: Exception) {
            // 会话可能已过期：作废页面会话与 wss 后重试一次
            signedCache.remove(vodId)
            session = null
            dropLiveweb()
            val freshSession = getPageSession(true)
            val fresh = templateFor(freshSession, vodId) ?: throw err
            ensureLiveweb()
            val url = leech(fresh, freshSession)
            signedCache[vodId] = (System.currentTimeMillis() + SIGNED_TTL_MS) to url
            return url
        }
    }

    override fun getPlaylist(baseUrl: String, params: Map<String, String>): PlaylistResult {
        val vodId = params["vodId"].orEmpty()
        if (CHANNELS.none { it.vodId == vodId }) throw ApiError(403, "湖北频道不存在")
        return proxy.getPlaylist(baseUrl, vodId, resolve = { resolve(vodId) })
    }

    override fun getSegment(params: Map<String, String>, range: String?): SegmentResult =
        proxy.getSegment(params, range)
}
