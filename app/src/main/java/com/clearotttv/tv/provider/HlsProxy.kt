package com.clearotttv.tv.provider

import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/** 对应 NestJS src/common/hls-proxy.ts：HLS 清单/分片代理、缓存、重试与 Range */
class HlsProxy(
    private val moduleName: String,
    private val validateUrl: (String) -> String,
    private val upstreamHeaders: ((String) -> Map<String, String>)? = null,
    private val insecureHosts: ((String) -> Boolean)? = null,
    private val maxWindow: Int = 4,
    private val manifestTtlMs: Long = 1200L,
    private val staleToleranceMs: Long = 30000L,
    private val segmentCacheMs: Long = 120000L,
) {
    companion object {
        const val BROWSER_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/159.0.0.0 Safari/537.36"
        private const val MAX_RESPONSE_BYTES = 12 * 1024 * 1024
        private const val SEGMENT_CACHE_MAX = 40

        fun encodeB64Url(s: String): String = HttpUtil.b64UrlEncode(s.toByteArray(Charsets.UTF_8))
        fun decodeB64Url(s: String): String = String(HttpUtil.b64UrlDecode(s), Charsets.UTF_8)
    }

    data class HlsResponse(val status: Int, val body: ByteArray, val headers: Map<String, String>) {
        fun header(name: String): String? =
            headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
    }

    data class ManifestItem(
        val key: String,
        val url: String,
        val duration: Double,
        val programDateTime: String? = null,
    )
    data class ParsedManifest(
        val items: List<ManifestItem>,
        val targetDuration: Int,
        val variantUrl: String? = null,
        val mediaSequence: Int? = null,
    )

    private class PlaylistState {
        var seq: Int = 0
        var keys: List<String> = emptyList()
        var nextFetch: Long = 0L
        var manifest: String = ""
        var targetDuration: Int = 2
        var staleAt: Long = 0L
    }

    private val states = ConcurrentHashMap<String, PlaylistState>()
    private val mediaCache = ConcurrentHashMap<String, Pair<ByteArray, Long>>()

    fun fetch(
        url: String,
        method: String = "GET",
        headers: Map<String, String> = emptyMap(),
        body: ByteArray? = null,
        timeoutMs: Int = 10000,
    ): HlsResponse {
        val host = try { URL(url).host.lowercase() } catch (e: Exception) { "" }
        val hs = mapOf("User-Agent" to BROWSER_UA) + (upstreamHeaders?.invoke(url) ?: emptyMap()) + headers
        val res = HttpUtil.request(
            url, method, hs, body, timeoutMs, false, insecureHosts?.invoke(host) == true,
        )
        if (res.body.size > MAX_RESPONSE_BYTES) throw RuntimeException("上游响应过大")
        return HlsResponse(res.status, res.body, res.headers)
    }

    fun parseManifest(
        text: String,
        baseUrl: String,
        keyOf: ((String) -> String?)? = null,
    ): ParsedManifest {
        val items = ArrayList<ManifestItem>()
        var duration = 0.0
        var targetDuration = 0
        var expectVariant = false
        var variantUrl: String? = null
        var mediaSequence: Int? = null
        var pendingPdt: String? = null
        for (rawLine in text.split(Regex("\r?\n"))) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#EXT-X-TARGETDURATION:")) {
                targetDuration = line.substringAfter(':').trim().toDoubleOrNull()?.toInt() ?: targetDuration
                continue
            }
            if (line.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                mediaSequence = line.substringAfter(':').trim().toIntOrNull() ?: mediaSequence
                continue
            }
            if (line.startsWith("#EXT-X-PROGRAM-DATE-TIME:")) {
                pendingPdt = line.substringAfter(':').trim()
                continue
            }
            if (line.startsWith("#EXTINF:")) {
                duration = line.substringAfter(':').substringBefore(',').trim().toDoubleOrNull() ?: 0.0
                continue
            }
            if (line.startsWith("#EXT-X-STREAM-INF")) {
                expectVariant = true
                continue
            }
            if (line.startsWith("#")) continue
            val abs = try {
                HttpUtil.resolveUrl(baseUrl, line)
            } catch (e: Exception) {
                continue
            }
            if (expectVariant) {
                expectVariant = false
                variantUrl = validateUrl(abs)
                continue
            }
            val key = keyOf?.invoke(abs) ?: abs
            items.add(ManifestItem(key, validateUrl(abs), duration, pendingPdt))
            pendingPdt = null
            duration = 0.0
        }
        return ParsedManifest(items, targetDuration, variantUrl, mediaSequence)
    }

    private fun segUrl(base: String, absolute: String): String =
        "$base/api/$moduleName/seg?u=${encodeB64Url(absolute)}&b=${encodeB64Url(base)}"

    private fun rewritePlaylist(text: String, baseUrl: String, base: String): String {
        val sb = StringBuilder()
        for (rawLine in text.split(Regex("\r?\n"))) {
            val line = rawLine.trim()
            if (line.isEmpty()) {
                sb.append('\n')
                continue
            }
            if (line.startsWith("#")) {
                val rewritten = Regex("URI=\"([^\"]+)\"").replace(line) { m ->
                    val uri = m.groupValues[1]
                    if (uri.startsWith("data:", ignoreCase = true)) m.value
                    else try {
                        "URI=\"${segUrl(base, validateUrl(HttpUtil.resolveUrl(baseUrl, uri)))}\""
                    } catch (e: Exception) {
                        m.value
                    }
                }
                sb.append(rewritten).append('\n')
                continue
            }
            try {
                sb.append(segUrl(base, validateUrl(HttpUtil.resolveUrl(baseUrl, line)))).append('\n')
            } catch (e: Exception) {
                sb.append(line).append('\n')
            }
        }
        return sb.toString()
    }

    private fun fetchManifestText(startUrl: String): Pair<String, String> {
        var current = validateUrl(startUrl)
        for (depth in 0..1) {
            var res: HlsResponse? = null
            for (attempt in 0..2) {
                if (attempt > 0) Thread.sleep(300L * attempt)
                res = try { fetch(current) } catch (e: Exception) { null }
                if (res?.status == 200) break
            }
            if (res?.status != 200) throw RuntimeException("上游清单 HTTP ${res?.status ?: 502}")
            val text = String(res.body, Charsets.UTF_8)
            val parsed = parseManifest(text, current)
            if (parsed.variantUrl == null) return text to current
            current = parsed.variantUrl
        }
        throw RuntimeException("上游清单重定向过多")
    }

    fun getPlaylist(
        baseUrl: String,
        vodId: String,
        resolve: () -> String,
        keyOf: ((String) -> String?)? = null,
    ): PlaylistResult {
        val base = baseUrl.trimEnd('/')
        val now = System.currentTimeMillis()
        val state = states[vodId]
        if (state != null && state.manifest.isNotEmpty() && now < state.nextFetch) {
            return PlaylistResult.M3u8(state.manifest)
        }
        return try {
            val url = resolve()
            val (text, finalUrl) = fetchManifestText(url)
            val parsed = parseManifest(text, finalUrl, keyOf)
            if (parsed.items.isEmpty()) throw RuntimeException("上游播放列表为空")
            val items = parsed.items.takeLast(maxWindow)
            val keys = items.map { it.key }
            // 求「新清单前缀 = 旧清单后缀」的最大重叠数，上游缺失 MEDIA-SEQUENCE 时用于推算
            var overlap = 0
            if (state != null && state.keys.isNotEmpty()) {
                val oldLen = state.keys.size
                val maxOverlap = Math.min(keys.size, oldLen)
                for (k in maxOverlap downTo 1) {
                    if (keys.take(k) == state.keys.subList(oldLen - k, oldLen)) {
                        overlap = k
                        break
                    }
                }
            }
            val startSeq = parsed.mediaSequence
                ?: if (state != null) Math.max(1, state.seq - overlap + 1) else Math.max(1, items.size)
            val endSeq = startSeq + items.size - 1
            val maxDuration = items.maxOfOrNull { it.duration } ?: 0.0
            val targetDuration = maxOf(2, Math.ceil(parsed.targetDuration.toDouble()).toInt(),
                Math.ceil(maxDuration).toInt())
            val sb = StringBuilder()
            sb.append("#EXTM3U\n#EXT-X-VERSION:3\n")
            sb.append("#EXT-X-MEDIA-SEQUENCE:").append(startSeq).append('\n')
            sb.append("#EXT-X-TARGETDURATION:").append(targetDuration).append('\n')
            for (item in items) {
                if (!item.programDateTime.isNullOrEmpty()) {
                    sb.append("#EXT-X-PROGRAM-DATE-TIME:").append(item.programDateTime).append('\n')
                }
                sb.append("#EXTINF:").append(String.format(java.util.Locale.US, "%.3f", item.duration)).append(",\n")
                sb.append(segUrl(base, item.url)).append('\n')
            }
            val manifest = sb.toString()
            val next = PlaylistState().apply {
                seq = endSeq
                this.keys = keys
                this.nextFetch = now + manifestTtlMs
                this.manifest = manifest
                this.targetDuration = targetDuration
                this.staleAt = now + staleToleranceMs
            }
            states[vodId] = next
            PlaylistResult.M3u8(manifest)
        } catch (e: Exception) {
            if (state != null && state.manifest.isNotEmpty() && now < state.staleAt) {
                PlaylistResult.M3u8(state.manifest)
            } else {
                throw e
            }
        }
    }

    fun getSegment(params: Map<String, String>, range: String?): SegmentResult {
        val encoded = params["u"] ?: throw ApiError(403, "missing url")
        val url = validateUrl(decodeB64Url(encoded))
        val base = params["b"]?.let {
            try { decodeB64Url(it).trimEnd('/') } catch (e: Exception) { "" }
        }.orEmpty()
        val now = System.currentTimeMillis()
        mediaCache[url]?.let { if (it.second > now) return SegmentRange.slice(it.first, range) }

        var res: HlsResponse? = null
        for (attempt in 0..2) {
            if (attempt > 0) Thread.sleep(300L * attempt)
            val headers = if (range.isNullOrEmpty()) emptyMap() else mapOf("Range" to range)
            res = try { fetch(url, "GET", headers) } catch (e: Exception) { null }
            if (res == null) continue
            if (res.status in 200..299) break
            if (res.status != 403 && res.status != 404 && res.status < 500) break
        }
        val r = res ?: throw RuntimeException("上游分片失败")
        if (r.status !in 200..299) throw RuntimeException("上游分片 HTTP ${r.status}")
        val isManifest = r.header("Content-Type").orEmpty().contains("mpegurl", true) ||
            URL(url).path.lowercase().endsWith(".m3u8")
        val manifestType = if (isManifest) "application/vnd.apple.mpegurl; charset=utf-8" else "video/mp2t"
        if (r.status == 206 && !range.isNullOrEmpty()) {
            return SegmentResult(206, r.body, r.header("Content-Range"), manifestType)
        }
        val body = r.body
        mediaCache[url] = body to (System.currentTimeMillis() + segmentCacheMs)
        if (mediaCache.size > SEGMENT_CACHE_MAX) {
            val t = System.currentTimeMillis()
            val it = mediaCache.entries.iterator()
            while (it.hasNext()) {
                if (it.next().value.second <= t) it.remove()
            }
            while (mediaCache.size > SEGMENT_CACHE_MAX) {
                val oldest = mediaCache.entries.iterator()
                if (!oldest.hasNext()) break
                oldest.next()
                oldest.remove()
            }
        }
        if (isManifest) {
            val text = String(body, Charsets.UTF_8)
            val rewritten = if (base.isNotEmpty()) rewritePlaylist(text, url, base) else text
            return SegmentResult(200, rewritten.toByteArray(Charsets.UTF_8), contentType = manifestType)
        }
        return SegmentRange.slice(body, range)
    }
}
