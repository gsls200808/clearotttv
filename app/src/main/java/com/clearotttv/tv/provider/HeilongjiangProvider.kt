package com.clearotttv.tv.provider

import org.json.JSONObject
import java.io.BufferedInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocket

data class HeilongjiangChannel(val stream: String, val name: String)

/**
 * 黑龙江广电（极光新闻官方入口），对应 NestJS src/heilongjiang/heilongjiang.service.ts。
 * 固定入口 https://idclive.hljtv.com:4430/live/<stream>.m3u8，无需登录；
 * 清单与分片统一由本地代理转发，规避播放器 fake-IP/代理路径连不上 4430 端口，
 * 并在本地 DNS 返回私网/fake-IP 时改用阿里公共 DNS(DoH) 获取公网 IPv4，
 * 连接时只替换 IP，URL、Host、TLS SNI 与证书校验始终使用官方域名。
 */
class HeilongjiangProvider : TvProvider {

    companion object {
        val SOURCE = listOf(
            HeilongjiangChannel("hljws_own.m3u8", "黑龙江卫视"),
            HeilongjiangChannel("dushi_hd.m3u8", "黑龙江都市"),
            HeilongjiangChannel("hljxw_hd.m3u8", "黑龙江新闻法治"),
            HeilongjiangChannel("hljwy_hd.m3u8", "黑龙江文体"),
            HeilongjiangChannel("hljse_hd.m3u8", "黑龙江少儿"),
            HeilongjiangChannel("hljys_hd.m3u8", "黑龙江影视"),
            HeilongjiangChannel("hljgg_hd.m3u8", "黑龙江农业科教"),
        )

        val CHANNELS = SOURCE.map { TvChannel("hlj", it.stream.removeSuffix(".m3u8"), it.name, "黑龙江广电") }

        private const val MEDIA_HOST = "idclive.hljtv.com"
        private const val MEDIA_PORT = 4430
        private const val MEDIA_ORIGIN = "https://$MEDIA_HOST:$MEDIA_PORT"
        private const val MEDIA_PATH_PREFIX = "/live/"
        private const val DNS_URL = "https://dns.alidns.com/resolve?name=$MEDIA_HOST&type=A"
        private const val DNS_LOOKUP_TIMEOUT_MS = 2000L
        private const val DNS_DOH_TIMEOUT_MS = 5000
        private const val DNS_TTL_CAP_MS = 600_000L
        private const val MAX_MANIFEST_BYTES = 256 * 1024
        private const val UPSTREAM_TIMEOUT_MS = 15000
        private const val SEGMENT_CACHE_TTL_MS = 120_000L

        private val BLOCKED_CIDRS = arrayOf(
            intArrayOf(0, 0, 0, 0, 8),
            intArrayOf(10, 0, 0, 0, 8),
            intArrayOf(100, 64, 0, 0, 10),
            intArrayOf(127, 0, 0, 0, 8),
            intArrayOf(169, 254, 0, 0, 16),
            intArrayOf(172, 16, 0, 0, 12),
            intArrayOf(192, 0, 0, 0, 24),
            intArrayOf(192, 0, 2, 0, 24),
            intArrayOf(192, 168, 0, 0, 16),
            intArrayOf(198, 18, 0, 0, 15),
            intArrayOf(198, 51, 100, 0, 24),
            intArrayOf(203, 0, 113, 0, 24),
            intArrayOf(224, 0, 0, 0, 3),
        )

        private fun ipv4ToInt(address: String): Int? {
            val parts = address.split('.')
            if (parts.size != 4) return null
            var value = 0
            for (part in parts) {
                val n = part.toIntOrNull() ?: return null
                if (n < 0 || n > 255) return null
                value = (value shl 8) or n
            }
            return value
        }

        private fun isPublicIPv4(address: String): Boolean {
            val ip = ipv4ToInt(address) ?: return false
            for (cidr in BLOCKED_CIDRS) {
                val net = (cidr[0] shl 24) or (cidr[1] shl 16) or (cidr[2] shl 8) or cidr[3]
                val mask = if (cidr[4] == 0) 0 else (-1 shl (32 - cidr[4]))
                if (ip and mask == net and mask) return false
            }
            return true
        }

        /** 只放行七路官方清单及当前序号分片，不开放任意 URL 代理 */
        private fun mediaUrl(raw: String): String {
            val u = try {
                URL(raw.trim())
            } catch (e: Exception) {
                throw ApiError(403, "invalid url")
            }
            val filename = if (u.path.startsWith(MEDIA_PATH_PREFIX)) {
                u.path.substring(MEDIA_PATH_PREFIX.length)
            } else {
                ""
            }
            val allowed = SOURCE.any { channel ->
                val base = channel.stream.removeSuffix(".m3u8")
                filename == channel.stream || Regex("^${Regex.escape(base)}-[0-9]+\\.ts$").matches(filename)
            }
            if (u.protocol != "https" ||
                !u.host.equals(MEDIA_HOST, ignoreCase = true) ||
                u.port != MEDIA_PORT ||
                !u.userInfo.isNullOrEmpty() ||
                !u.query.isNullOrEmpty() ||
                !u.ref.isNullOrEmpty() ||
                !allowed
            ) {
                throw ApiError(403, "非黑龙江官方媒体地址")
            }
            return u.toString()
        }

        private fun officialHlsUrl(vodId: String): String {
            val channel = SOURCE.firstOrNull { it.stream.removeSuffix(".m3u8") == vodId }
                ?: throw ApiError(403, "黑龙江频道不存在")
            return mediaUrl("$MEDIA_ORIGIN$MEDIA_PATH_PREFIX${channel.stream}")
        }

        private fun encodeB64Url(s: String): String =
            HttpUtil.b64UrlEncode(s.toByteArray(Charsets.UTF_8))

        private fun decodeB64Url(s: String): String =
            String(HttpUtil.b64UrlDecode(s), Charsets.UTF_8)

        /** 正常 DNS 优先；遇到 fake-IP、私网地址或解析失败时改查公共 DNS */
        private class AddressResolver {
            @Volatile
            private var cached: Pair<String, Long>? = null
            private val pendingLock = Any()
            private var pending: String? = null
            private val lookupExecutor = Executors.newSingleThreadExecutor { r ->
                Thread(r, "hlj-dns-lookup").apply { isDaemon = true }
            }

            fun address(): String {
                cached?.let { if (it.second > System.currentTimeMillis()) return it.first }
                return synchronized(pendingLock) {
                    cached?.let { if (it.second > System.currentTimeMillis()) return@synchronized it.first }
                    if (pending == null) {
                        pending = discover()
                    }
                    val result = pending!!
                    pending = null
                    result
                }
            }

            fun clear() {
                synchronized(pendingLock) {
                    cached = null
                    pending = null
                }
            }

            private fun discover(): String {
                cached?.let { if (it.second > System.currentTimeMillis()) return it.first }
                val local = try {
                    val future = lookupExecutor.submit<String?> {
                        try {
                            InetAddress.getAllByName(MEDIA_HOST)
                                .map { it.hostAddress.orEmpty() }
                                .firstOrNull { isPublicIPv4(it) }
                        } catch (e: Exception) {
                            null
                        }
                    }
                    future.get(DNS_LOOKUP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                } catch (e: Exception) {
                    null
                }
                if (local != null) {
                    cached = local to (System.currentTimeMillis() + 60_000L)
                    return local
                }

                val response = HttpUtil.get(DNS_URL, timeoutMs = DNS_DOH_TIMEOUT_MS)
                val data = try {
                    JSONObject(response.text())
                } catch (e: Exception) {
                    throw RuntimeException("黑龙江域名解析返回无效 JSON")
                }
                val answers = data.optJSONArray("Answer")
                if (data.optInt("Status") == 0 && answers != null) {
                    for (i in 0 until answers.length()) {
                        val item = answers.optJSONObject(i) ?: continue
                        val name = item.optString("name").removeSuffix(".")
                        val address = item.optString("data")
                        if (item.optInt("type") == 1 &&
                            name.equals(MEDIA_HOST, ignoreCase = true) &&
                            isPublicIPv4(address)
                        ) {
                            val ttl = item.optInt("TTL", 60)
                            val capped = Math.max(0, Math.min(ttl, (DNS_TTL_CAP_MS / 1000).toInt()))
                            cached = address to (System.currentTimeMillis() + capped * 1000L)
                            return address
                        }
                    }
                }
                throw RuntimeException("黑龙江官方域名没有可用的公网 IPv4 地址")
            }
        }
    }

    override val module: String = "hlj"

    private val addresses = AddressResolver()
    private val segmentCache = ConcurrentHashMap<String, Pair<ByteArray, Long>>()

    private data class HttpResult(val status: Int, val body: ByteArray)

    /** 只替换连接时的 DNS 结果；URL、Host、TLS SNI 和证书校验始终使用官方域名 */
    private fun upstreamRequest(url: String, maxBytes: Int = 0): HttpResult {
        val u = URL(url)
        var socket: SSLSocket? = null
        try {
            val address = addresses.address()
            val ip = ipv4ToInt(address) ?: throw RuntimeException("黑龙江无效解析地址 $address")
            val ipBytes = byteArrayOf(
                (ip ushr 24).toByte(),
                (ip ushr 16).toByte(),
                (ip ushr 8).toByte(),
                ip.toByte(),
            )
            val resolved = InetAddress.getByAddress(MEDIA_HOST, ipBytes)
            val ssl = HttpUtil.factoryFor(MEDIA_HOST).createSocket() as SSLSocket
            socket = ssl
            try {
                ssl.javaClass.getMethod("setHostname", String::class.java).invoke(ssl, MEDIA_HOST)
            } catch (ignored: Exception) {
                // 非 Conscrypt Socket 或新版本无隐藏方法，忽略
            }
            ssl.connect(InetSocketAddress(resolved, u.port), UPSTREAM_TIMEOUT_MS)
            ssl.soTimeout = UPSTREAM_TIMEOUT_MS
            ssl.startHandshake()
            HttpsURLConnection.getDefaultHostnameVerifier().verify(MEDIA_HOST, ssl.session)

            val target = if (u.file.isNullOrEmpty()) "/" else u.file
            val request = "GET $target HTTP/1.1\r\n" +
                "Host: $MEDIA_HOST:$MEDIA_PORT\r\n" +
                "Connection: close\r\n\r\n"
            ssl.outputStream.write(request.toByteArray(Charsets.US_ASCII))
            ssl.outputStream.flush()

            val input = BufferedInputStream(ssl.inputStream)
            val statusLine = readLine(input)
            val status = statusLine?.split(' ')?.getOrNull(1)?.toIntOrNull() ?: 0
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
            }
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (maxBytes > 0 && total > maxBytes) {
                    throw RuntimeException("官方直播响应过大")
                }
                out.write(buf, 0, n)
            }
            return HttpResult(status, out.toByteArray())
        } catch (e: Exception) {
            addresses.clear()
            throw e
        } finally {
            try {
                socket?.close()
            } catch (ignored: Exception) {
                // 忽略关闭异常
            }
        }
    }

    private fun readLine(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
        }
        return sb.toString()
    }

    private fun getBaseUrl(baseUrl: String): String = baseUrl.trimEnd('/')

    override fun getPlaylist(baseUrl: String, params: Map<String, String>): PlaylistResult {
        val vodId = params["vodId"].orEmpty()
        val url = officialHlsUrl(vodId)
        val res = upstreamRequest(url, MAX_MANIFEST_BYTES)
        if (res.status !in 200..299) throw RuntimeException("黑龙江直播清单 HTTP ${res.status}")
        val text = String(res.body, Charsets.UTF_8)
        if (!text.trimStart().startsWith("#EXTM3U") || !text.contains("#EXTINF:")) {
            throw RuntimeException("官方没有返回直播媒体清单")
        }
        val base = getBaseUrl(baseUrl)
        val rewritten = text.split(Regex("\r?\n")).joinToString("\n") { line ->
            val t = line.trim()
            if (t.isEmpty()) return@joinToString line
            if (t.startsWith("#")) {
                line.replace(Regex("URI=\"([^\"]+)\"")) { m ->
                    val uri = m.groupValues[1]
                    if (uri.startsWith("data:", ignoreCase = true)) return@replace m.value
                    try {
                        val abs = mediaUrl(HttpUtil.resolveUrl(url, uri))
                        "URI=\"$base/api/heilongjiang/seg?u=${encodeB64Url(abs)}\""
                    } catch (e: Exception) {
                        m.value
                    }
                }
            } else {
                try {
                    val abs = mediaUrl(HttpUtil.resolveUrl(url, t))
                    "$base/api/heilongjiang/seg?u=${encodeB64Url(abs)}"
                } catch (e: Exception) {
                    line
                }
            }
        }
        return PlaylistResult.M3u8(rewritten)
    }

    override fun getSegment(params: Map<String, String>, range: String?): SegmentResult {
        val encoded = params["u"] ?: throw ApiError(403, "missing url")
        val url = mediaUrl(decodeB64Url(encoded))
        val now = System.currentTimeMillis()
        segmentCache[url]?.let { if (it.second > now) return SegmentResult(200, it.first) }
        val res = upstreamRequest(url)
        if (res.status !in 200..299) throw RuntimeException("黑龙江直播分片 HTTP ${res.status}")
        segmentCache[url] = res.body to (System.currentTimeMillis() + SEGMENT_CACHE_TTL_MS)
        if (segmentCache.size > 40) {
            val current = System.currentTimeMillis()
            val it = segmentCache.entries.iterator()
            while (it.hasNext()) {
                if (it.next().value.second <= current) it.remove()
            }
            while (segmentCache.size > 40) {
                val oldest = segmentCache.entries.iterator()
                if (!oldest.hasNext()) break
                oldest.next()
                oldest.remove()
            }
        }
        return SegmentResult(200, res.body)
    }
}
