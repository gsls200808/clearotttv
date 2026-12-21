package com.clearotttv.tv.provider

import java.net.HttpURLConnection
import java.net.Socket
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

data class HndjChannel(val vodId: String, val channelId: String, val name: String)

class HndjForbiddenException(message: String) : RuntimeException(message)

/**
 * hndj（河南教育/河南广电）源移植示例，对应服务端 src/hndj/hndj.service.ts
 * 核心逻辑：
 * 1. 上游播放列表会把同一分片以不同文件名连续写入多次，按内容签名去重
 * 2. 上游多节点 MEDIA-SEQUENCE 不一致，本地维护单调递增序列号
 * 3. 分片走本地代理，规避 UA 限制并缓存
 */
class HndjProvider : TvProvider {

    companion object {
        val CHANNELS = listOf(
            HndjChannel("ycjy", "jz-b-ycjy", "全国远程教育"),
            HndjChannel("hnws", "jz-hnweishi", "河南卫视频道"),
            HndjChannel("hnds", "jz-henandushi", "河南都市频道"),
            HndjChannel("hnms", "jz-henanminsheng", "河南民生频道"),
            HndjChannel("hnxq", "jz-henanliyuan", "河南梨园频道"),
            HndjChannel("hnxc", "jz-hnxnc", "河南乡村频道"),
            HndjChannel("hnwsj", "jz-hnwssj", "河南武术世界"),
        )

        private const val MEDIA_HOST = "media.hndyjyfw.gov.cn"
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/136.0.0.0 Safari/537.36 Edg/136.0.0.0"
        private const val SIG_CACHE_TTL_MS = 5 * 60 * 1000L
        private const val SEGMENT_CACHE_TTL_MS = 120 * 1000L
        private const val SIG_RANGE = "bytes=0-65535"
    }

    override val module: String = "hndj"

    override fun getPlaylist(baseUrl: String, params: Map<String, String>): PlaylistResult {
        return PlaylistResult.M3u8(
            getPlaylist(baseUrl, params["channelId"], params["vodId"])
        )
    }

    override fun getSegment(params: Map<String, String>, range: String?): SegmentResult {
        val direct = params["tsurl"]
        val target = if (!direct.isNullOrEmpty()) {
            direct
        } else {
            val u = params["u"] ?: throw HndjForbiddenException("missing url")
            String(HttpUtil.b64UrlDecode(u), Charsets.UTF_8)
        }
        val r = getSegment(target, range)
        return SegmentResult(r.status, r.body, r.contentRange)
    }

    private data class UpstreamEntry(val duration: Double, var url: String)
    private data class UniqueSegment(
        val hash: String,
        var url: String,
        val duration: Double,
        var seq: Int = 0,
    )
    private class ChannelState {
        var nextSeq = 1
        val seqByHash = HashMap<String, Int>()
    }
    private class CacheEntry<T>(val value: T, val exp: Long)

    private val vodMap = CHANNELS.associate { it.vodId to it.channelId }
    private val states = ConcurrentHashMap<String, ChannelState>()
    private val sigCache = ConcurrentHashMap<String, CacheEntry<String>>()
    private val segmentCache = ConcurrentHashMap<String, CacheEntry<ByteArray>>()

    // mediaGet 不返回 header，这里记录 206 的 content-range（简化移植）
    @Volatile
    private var lastContentRange: String? = null

    /** 旧 Android（4.x）默认可能不启用 TLS 1.2，这里强制开启 */
    private val tlsSocketFactory: SSLSocketFactory by lazy {
        val base = SSLContext.getInstance("TLS").apply { init(null, null, null) }.socketFactory
        object : SSLSocketFactory() {
            private fun enableTls(s: SSLSocket): Socket {
                val supported = s.supportedProtocols.toSet()
                val desired = listOf("TLSv1.3", "TLSv1.2", "TLSv1.1", "TLSv1")
                    .filter { it in supported }
                if (desired.isNotEmpty()) s.enabledProtocols = desired.toTypedArray()
                return s
            }

            override fun createSocket(): Socket = enableTls(base.createSocket() as SSLSocket)
            override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket =
                enableTls(base.createSocket(s, host, port, autoClose) as SSLSocket)
            override fun createSocket(host: String, port: Int): Socket =
                enableTls(base.createSocket(host, port) as SSLSocket)
            override fun createSocket(host: String, port: Int, localHost: java.net.InetAddress, localPort: Int): Socket =
                enableTls(base.createSocket(host, port, localHost, localPort) as SSLSocket)
            override fun createSocket(host: java.net.InetAddress, port: Int): Socket =
                enableTls(base.createSocket(host, port) as SSLSocket)
            override fun createSocket(address: java.net.InetAddress, port: Int, localAddress: java.net.InetAddress, localPort: Int): Socket =
                enableTls(base.createSocket(address, port, localAddress, localPort) as SSLSocket)
            override fun getDefaultCipherSuites(): Array<String> = base.defaultCipherSuites
            override fun getSupportedCipherSuites(): Array<String> = base.supportedCipherSuites
        }
    }

    private fun resolveChannel(channelId: String?, vodId: String?): String {
        if (!channelId.isNullOrEmpty()) return channelId
        val id = if (!vodId.isNullOrEmpty() && vodMap.containsKey(vodId)) vodId else "hnds"
        return vodMap.getValue(id)
    }

    private fun getState(channelId: String): ChannelState =
        states.getOrPut(channelId) { ChannelState() }

    /** 仅允许 hndyjyfw.gov.cn 及其子域，防止被当作开放代理 */
    private fun validateMediaUrl(url: String): String {
        val u = try {
            URL(url)
        } catch (e: Exception) {
            throw HndjForbiddenException("invalid url")
        }
        if (u.protocol != "https" && u.protocol != "http") {
            throw HndjForbiddenException("invalid url")
        }
        val host = u.host?.lowercase() ?: throw HndjForbiddenException("invalid url")
        if (host != "hndyjyfw.gov.cn" && !host.endsWith(".hndyjyfw.gov.cn")) {
            throw HndjForbiddenException("host not allowed")
        }
        return u.toString()
    }

    private fun mediaGet(url: String, range: String? = null, timeoutMs: Int = 12000): Pair<Int, ByteArray> {
        var conn: HttpURLConnection? = null
        try {
            conn = URL(url).openConnection() as HttpURLConnection
            if (conn is HttpsURLConnection) {
                conn.sslSocketFactory = tlsSocketFactory
            }
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.instanceFollowRedirects = true
            conn.requestMethod = "GET"
            conn.setRequestProperty("Origin", "https://www.hndyjyfw.gov.cn")
            conn.setRequestProperty("Referer", "https://www.hndyjyfw.gov.cn/")
            conn.setRequestProperty("User-Agent", UA)
            conn.setRequestProperty("Accept", "*/*")
            if (range != null) conn.setRequestProperty("Range", range)
            val status = conn.responseCode
            lastContentRange = conn.getHeaderField("Content-Range")
            val stream = if (status in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.use { it.readBytes() } ?: ByteArray(0)
            return Pair(status, body)
        } finally {
            conn?.disconnect()
        }
    }

    private fun parsePlaylist(text: String, playlistUrl: String): List<UpstreamEntry> {
        val entries = ArrayList<UpstreamEntry>()
        val base = URL(playlistUrl)
        var duration: Double? = null
        for (raw in text.split(Regex("\r?\n"))) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#EXTINF:")) {
                val m = Regex("^#EXTINF:([\\d.]+)").find(line)
                if (m != null) duration = m.groupValues[1].toDoubleOrNull()
                continue
            }
            if (line.startsWith("#")) continue
            if (duration == null) continue
            try {
                val abs = URL(base, line).toString()
                val safe = validateMediaUrl(abs)
                entries.add(UpstreamEntry(duration, safe))
            } catch (e: Exception) {
                // 忽略非法分片地址
            }
            duration = null
        }
        return entries
    }

    private fun md5(bytes: ByteArray): String =
        MessageDigest.getInstance("MD5").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun getSegmentSignature(url: String): String {
        sigCache[url]?.let { if (it.exp > System.currentTimeMillis()) return it.value }
        val (status, body) = mediaGet(url, SIG_RANGE)
        if (status != 200 && status != 206) {
            throw RuntimeException("upstream segment $status")
        }
        var total = body.size
        if (status == 206) {
            val m = Regex("/(\\d+)$").find(lastContentRange ?: "")
            if (m != null) total = m.groupValues[1].toInt()
        }
        val sig = md5(body) + ":" + total
        sigCache[url] = CacheEntry(sig, System.currentTimeMillis() + SIG_CACHE_TTL_MS)
        if (sigCache.size > 200) pruneCache(sigCache)
        return sig
    }

    private fun getSegmentBuffer(url: String): ByteArray {
        segmentCache[url]?.let {
            if (it.exp > System.currentTimeMillis()) return it.value
        }
        val (status, body) = mediaGet(url, timeoutMs = 20000)
        if (status !in 200..299) {
            throw RuntimeException("upstream segment $status")
        }
        segmentCache[url] = CacheEntry(body, System.currentTimeMillis() + SEGMENT_CACHE_TTL_MS)
        if (segmentCache.size > 40) pruneCache(segmentCache)
        return body
    }

    private fun <T> pruneCache(map: ConcurrentHashMap<String, CacheEntry<T>>) {
        val now = System.currentTimeMillis()
        val it = map.entries.iterator()
        while (it.hasNext() && map.size > 0) {
            val e = it.next()
            if (e.value.exp <= now) it.remove()
        }
    }

    data class SegResult(val status: Int, val body: ByteArray, val contentRange: String?)

    /** 生成去重后的本地播放列表；baseUrl 形如 http://127.0.0.1:18080 */
    fun getPlaylist(baseUrl: String, channelId: String?, vodId: String?): String {
        val cid = resolveChannel(channelId, vodId)
        val playlistUrl = "https://$MEDIA_HOST/live/$cid/live.m3u8"
        val (status, bytes) = mediaGet(playlistUrl, timeoutMs = 10000)
        if (status !in 200..299) throw RuntimeException("upstream playlist $status")
        val text = String(bytes, Charsets.UTF_8)
        if (!text.startsWith("#EXTM3U")) throw RuntimeException("upstream playlist invalid")
        val rawEntries = parsePlaylist(text, playlistUrl)
        if (rawEntries.isEmpty()) throw RuntimeException("upstream playlist empty")

        // 按内容签名去重
        val signatures = rawEntries.map { getSegmentSignature(it.url) }
        val deduped = ArrayList<UniqueSegment>()
        for (i in rawEntries.indices) {
            val entry = rawEntries[i]
            val hash = signatures[i]
            val last = deduped.lastOrNull()
            if (last != null && last.hash == hash) {
                // 使用分组中最新的文件名，存活时间更长
                last.url = entry.url
            } else {
                deduped.add(UniqueSegment(hash, entry.url, entry.duration))
            }
        }

        // 本地单调递增序列号
        val state = getState(cid)
        for (seg in deduped) {
            var seq = state.seqByHash[seg.hash]
            if (seq == null) {
                seq = state.nextSeq++
                state.seqByHash[seg.hash] = seq
            }
            seg.seq = seq
        }
        if (state.seqByHash.size > 2000) {
            val keep = deduped.map { it.hash }.toSet()
            state.seqByHash.keys.retainAll(keep)
        }
        deduped.sortBy { it.seq }

        val maxDuration = (deduped.maxOf { it.duration }.coerceAtLeast(10.0))
        val sb = StringBuilder()
        sb.append("#EXTM3U\n")
        sb.append("#EXT-X-VERSION:3\n")
        sb.append("#EXT-X-TARGETDURATION:").append(Math.ceil(maxDuration).toInt()).append('\n')
        sb.append("#EXT-X-MEDIA-SEQUENCE:").append(deduped[0].seq).append('\n')
        for (seg in deduped) {
            sb.append("#EXTINF:").append(seg.duration).append(",\n")
            sb.append(baseUrl)
                .append("/api/hndj/ts?tsurl=")
                .append(java.net.URLEncoder.encode(seg.url, "UTF-8"))
                .append('\n')
        }
        return sb.toString()
    }

    fun getSegment(tsurl: String?, rangeHeader: String?): SegResult {
        if (tsurl.isNullOrEmpty()) throw HndjForbiddenException("missing url")
        var decoded: String = tsurl
        if (Regex("^https?%3A", RegexOption.IGNORE_CASE).containsMatchIn(decoded)) {
            try {
                decoded = java.net.URLDecoder.decode(decoded, "UTF-8") ?: decoded
            } catch (e: Exception) {
                // 保持原值由校验处理
            }
        }
        val url = validateMediaUrl(decoded)
        val full = getSegmentBuffer(url)
        val range = parseRange(rangeHeader, full.size)
        if (range == null) return SegResult(200, full, null)
        val slice = full.copyOfRange(range.first, range.second + 1)
        return SegResult(
            206,
            slice,
            "bytes ${range.first}-${range.second}/${full.size}",
        )
    }

    private fun parseRange(header: String?, total: Int): Pair<Int, Int>? {
        if (header.isNullOrEmpty() || total <= 0) return null
        val m = Regex("^bytes=(\\d*)-(\\d*)$").find(header.trim()) ?: return null
        val s = m.groupValues[1]
        val e = m.groupValues[2]
        if (s.isEmpty() && e.isEmpty()) return null
        val start: Int
        val end: Int
        if (s.isEmpty()) {
            val suffix = e.toIntOrNull() ?: return null
            if (suffix <= 0) return null
            start = maxOf(0, total - suffix)
            end = total - 1
        } else {
            start = s.toIntOrNull() ?: return null
            if (start < 0 || start >= total) return null
            end = if (e.isEmpty()) total - 1 else minOf(e.toIntOrNull() ?: (total - 1), total - 1)
        }
        if (start > end) return null
        return Pair(start, end)
    }
}
