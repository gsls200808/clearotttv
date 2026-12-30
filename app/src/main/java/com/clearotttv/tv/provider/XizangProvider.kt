package com.clearotttv.tv.provider

import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/** 西藏广电「珠峰云」，对应 NestJS src/xizang/xizang.service.ts */
class XizangProvider : TvProvider {

    data class XizangChannel(val vodId: String, val name: String, val manifest: String? = null)

    companion object {
        val CHANNELS = listOf(
            TvChannel("xizang", "satellite", "西藏卫视", "西藏广电"),
            TvChannel("xizang", "tibetan", "西藏藏语卫视", "西藏广电"),
            TvChannel("xizang", "film-culture", "西藏影视文化", "西藏广电"),
            TvChannel("xizang", "north-scenery", "西藏藏北风光", "西藏广电"),
        )

        private const val ANCHOR_MANIFEST = "https://live.vtibet.cn/live/ZYWS20261016.stream.m3u8"
        private const val ZBW_MANIFEST = "https://pili-live-hls-zdzz-tv.zzxwcm.cn/zdzz-tv/nqzh.m3u8"
        private const val ANCHOR_TTL_MS = 1500L
        private const val UPSTREAM_TTL_MS = 1200L
        private const val STALE_TOLERANCE_MS = 30000L
        private const val SEGMENT_CACHE_TTL_MS = 120000L
        private const val SEGMENT_CACHE_MAX = 40
        private const val MAX_WINDOW = 4
        private const val MAX_RESPONSE_SIZE = 8 * 1024 * 1024
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36"
        private val DEFAULT_HEADERS = mapOf("User-Agent" to UA, "Accept" to "*/*")

        private val MEDIA_HOSTS = mapOf(
            "live.vtibet.cn" to Regex("^/live/[A-Za-z0-9._-]{1,96}\\.(?:m3u8|ts)$"),
            "tv.vtibet.cn" to Regex("^/live/[A-Za-z0-9._-]{1,96}\\.(?:m3u8|ts)$"),
            "pili-live-hls-zdzz-tv.zzxwcm.cn" to Regex("^/zdzz-tv/nqzh/[A-Za-z0-9._-]{1,128}\\.(?:m3u8|ts)$"),
        )
        private val STREAM_IDS = mapOf(
            "satellite" to "h701F9MpxzPDyE",
            "tibetan" to "r31M7Qa5hm7wrP",
            "film-culture" to "HcKTakNfcF6BBi",
        )
        private val CHANNEL_BY_REF = mapOf(
            "satellite" to XizangChannel("satellite", "西藏卫视"),
            "tibetan" to XizangChannel("tibetan", "西藏藏语卫视"),
            "film-culture" to XizangChannel("film-culture", "西藏影视文化"),
            "north-scenery" to XizangChannel("north-scenery", "西藏藏北风光", ZBW_MANIFEST),
        )
        private val ANCHOR_SEQ_RE = Regex("-(\\d+)\\.ts$", RegexOption.IGNORE_CASE)
        private val EXTINF_RE = Regex("^#EXTINF:([0-9]+(?:\\.[0-9]+)?)")

        fun officialAssetUrl(raw: String): String {
            val u = try {
                URL(raw.trim())
            } catch (e: Exception) {
                throw ApiError(403, "西藏广电返回了无效媒体地址")
            }
            val pathRe = MEDIA_HOSTS[u.host.lowercase()]
                ?: throw ApiError(403, "西藏广电返回了非官方媒体地址")
            if (u.protocol != "https" ||
                !u.userInfo.isNullOrEmpty() ||
                (u.port != -1 && u.port != 443) ||
                u.ref != null ||
                !pathRe.matches(u.path)
            ) {
                throw ApiError(403, "西藏广电返回了非官方媒体地址")
            }
            return u.toString()
        }

        private fun vtibetSegmentUrl(streamId: String, seq: Long): String =
            "https://tv.vtibet.cn/live/$streamId-$seq.ts?ctyun_app=live&ctyun_stream=$streamId&ctyun_rate=2564.000"

        private fun encodeB64Url(s: String): String =
            HttpUtil.b64UrlEncode(s.toByteArray(Charsets.UTF_8))

        private fun decodeB64Url(s: String): String =
            String(HttpUtil.b64UrlDecode(s), Charsets.UTF_8)

        private fun segUrl(base: String, absolute: String): String =
            "$base/api/xizang/seg?u=${encodeB64Url(absolute)}&b=${encodeB64Url(base)}"

        private data class ManifestItem(val key: String, val duration: Double, val url: String)
        private data class ParsedManifest(val items: List<ManifestItem>, val targetDuration: Int)

        private fun parseManifest(text: String, baseUrl: String, anchorSeq: Boolean = false): ParsedManifest {
            val body = text.removePrefix(0xFEFF.toChar().toString())
            if (!body.trim().startsWith("#EXTM3U")) throw RuntimeException("西藏广电上游不是 HLS 清单")
            val items = ArrayList<ManifestItem>()
            var duration = 0.0
            var targetDuration = 0
            for (rawLine in body.split(Regex("\r?\n"))) {
                val line = rawLine.trim()
                if (line.isEmpty()) continue
                if (line.startsWith("#EXTINF:")) {
                    duration = EXTINF_RE.find(line)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0
                    continue
                }
                if (line.startsWith("#EXT-X-TARGETDURATION:")) {
                    targetDuration = line.substring("#EXT-X-TARGETDURATION:".length).trim().toIntOrNull() ?: 0
                    continue
                }
                if (line.startsWith("#")) continue
                val abs = officialAssetUrl(HttpUtil.resolveUrl(baseUrl, line))
                var key = abs
                if (anchorSeq) {
                    val m = ANCHOR_SEQ_RE.find(URL(abs).path) ?: throw RuntimeException("锚点清单分片序号格式变化")
                    key = m.groupValues[1]
                }
                items.add(ManifestItem(key, if (duration > 0) duration else 3.0, abs))
                duration = 0.0
            }
            if (items.isEmpty()) throw RuntimeException("西藏广电上游清单没有分片")
            return ParsedManifest(items, targetDuration)
        }

        private fun upstreamGet(url: String, throwOnBadStatus: Boolean = true): HttpUtil.Response {
            val res = HttpUtil.request(url, "GET", DEFAULT_HEADERS, null, 12000, false)
            if (res.status in 300..399) {
                throw RuntimeException("西藏广电上游重定向到 ${res.header("Location").orEmpty()}")
            }
            if (res.body.size > MAX_RESPONSE_SIZE) throw RuntimeException("西藏广电响应过大")
            if (throwOnBadStatus && res.status !in 200..299) {
                throw RuntimeException("西藏广电直播 HTTP ${res.status}")
            }
            return res
        }
    }

    override val module: String = "xizang"

    private data class ManifestHit(val data: ParsedManifest, val at: Long, val expiresAt: Long)
    private data class LocalEntry(val key: String, val seq: Int, val duration: Double, val url: String)
    private class ChannelState {
        var nextSeq = 1
        val entries = ArrayList<LocalEntry>()
        val seqByKey = HashSet<String>()
    }

    private val manifestCache = ConcurrentHashMap<String, ManifestHit>()
    private val manifestLocks = ConcurrentHashMap<String, Any>()
    private val states = ConcurrentHashMap<String, ChannelState>()
    private val segmentCache = ConcurrentHashMap<String, Pair<ByteArray, Long>>()

    private fun getManifest(url: String, anchorSeq: Boolean): ParsedManifest {
        val now = System.currentTimeMillis()
        val hit = manifestCache[url]
        if (hit != null && hit.expiresAt > now) return hit.data
        return synchronized(HttpUtil.lockFor(manifestLocks, url)) {
            val t = System.currentTimeMillis()
            val current = manifestCache[url]
            if (current != null && current.expiresAt > t) {
                current.data
            } else {
                try {
                    val data = parseManifest(upstreamGet(url).text(), url, anchorSeq)
                    val at = System.currentTimeMillis()
                    manifestCache[url] = ManifestHit(
                        data, at, at + if (anchorSeq) ANCHOR_TTL_MS else UPSTREAM_TTL_MS,
                    )
                    data
                } catch (e: Exception) {
                    if (current != null && current.at + STALE_TOLERANCE_MS > t) {
                        current.data
                    } else {
                        throw e
                    }
                }
            }
        }
    }

    /** 按上游分片 key 去重，维护本地单调递增 MEDIA-SEQUENCE */
    private fun renderPlaylist(
        ref: String, items: List<ManifestItem>, targetDuration: Int, base: String,
    ): String {
        val state = states.getOrPut(ref) { ChannelState() }
        return synchronized(state) {
            for (item in items) {
                if (!state.seqByKey.add(item.key)) continue
                val seq = state.nextSeq++
                state.entries.add(LocalEntry(item.key, seq, item.duration, item.url))
            }
            if (state.entries.size > MAX_WINDOW) {
                val keep = state.entries.takeLast(MAX_WINDOW)
                state.entries.clear()
                state.entries.addAll(keep)
                state.seqByKey.retainAll(keep.map { it.key }.toSet())
            }
            val maxDuration = maxOf(targetDuration.toDouble(), state.entries.maxOf { it.duration }, 3.0)
            val sb = StringBuilder()
            sb.append("#EXTM3U\n#EXT-X-VERSION:3\n")
            sb.append("#EXT-X-TARGETDURATION:").append(Math.ceil(maxDuration).toInt()).append('\n')
            sb.append("#EXT-X-MEDIA-SEQUENCE:").append(state.entries[0].seq).append('\n')
            for (entry in state.entries) {
                sb.append("#EXTINF:").append(entry.duration).append(",\n")
                sb.append(segUrl(base, entry.url)).append('\n')
            }
            sb.toString()
        }
    }

    private fun rewritePlaylist(manifest: ParsedManifest, base: String): String {
        val maxDuration = Math.ceil(maxOf(manifest.targetDuration.toDouble(), 3.0)).toInt()
        val sb = StringBuilder()
        sb.append("#EXTM3U\n#EXT-X-VERSION:3\n")
        sb.append("#EXT-X-TARGETDURATION:").append(maxDuration).append('\n')
        for (item in manifest.items) {
            sb.append("#EXTINF:").append(item.duration).append(",\n")
            sb.append(segUrl(base, item.url)).append('\n')
        }
        return sb.toString()
    }

    override fun getPlaylist(baseUrl: String, params: Map<String, String>): PlaylistResult {
        val ref = params["vodId"].orEmpty()
        val channel = CHANNEL_BY_REF[ref] ?: throw ApiError(403, "西藏频道不存在")
        val base = baseUrl.trimEnd('/')
        val streamId = STREAM_IDS[ref]
        if (streamId != null) {
            val anchor = getManifest(ANCHOR_MANIFEST, true)
            val firstSeq = anchor.items[0].key.toLongOrNull()
                ?: throw RuntimeException("锚点清单分片序号格式变化")
            // 锚点最新分片可能早于各频道 CDN 上线，回退 2 片并补 2 片刚滚出的旧分片
            val safeItems = if (anchor.items.size > 2) {
                anchor.items.subList(0, anchor.items.size - 2)
            } else {
                anchor.items.subList(0, 1)
            }
            val window = ArrayList<ManifestItem>()
            for (delta in longArrayOf(-2L, -1L)) {
                val seq = firstSeq + delta
                window.add(
                    ManifestItem(seq.toString(), anchor.items[0].duration, vtibetSegmentUrl(streamId, seq)),
                )
            }
            for (it in safeItems) {
                val seq = it.key.toLongOrNull() ?: continue
                window.add(ManifestItem(it.key, it.duration, vtibetSegmentUrl(streamId, seq)))
            }
            return PlaylistResult.M3u8(renderPlaylist(ref, window, anchor.targetDuration, base))
        }
        val upstream = getManifest(channel.manifest!!, false)
        return PlaylistResult.M3u8(renderPlaylist(ref, upstream.items, upstream.targetDuration, base))
    }

    private fun fetchSegmentBytes(url: String): ByteArray {
        var res = upstreamGet(url, false)
        if (res.status == 404 || res.status >= 500) {
            Thread.sleep(250)
            res = upstreamGet(url, false)
        }
        if (res.status !in 200..299) throw RuntimeException("西藏广播放送分片 HTTP ${res.status}")
        return res.body
    }

    override fun getSegment(params: Map<String, String>, range: String?): SegmentResult {
        val encoded = params["u"] ?: throw ApiError(403, "missing url")
        val url = officialAssetUrl(decodeB64Url(encoded))
        val base = params["b"]?.let {
            try {
                decodeB64Url(it).trimEnd('/')
            } catch (e: Exception) {
                ""
            }
        }.orEmpty()
        if (URL(url).path.lowercase().endsWith(".m3u8")) {
            val text = String(upstreamGet(url).body, Charsets.UTF_8)
            val data = parseManifest(text, url)
            return SegmentResult(
                200,
                rewritePlaylist(data, base).toByteArray(Charsets.UTF_8),
                contentType = "application/vnd.apple.mpegurl; charset=utf-8",
            )
        }
        val now = System.currentTimeMillis()
        segmentCache[url]?.let { if (it.second > now) return SegmentRange.slice(it.first, range) }
        val body = fetchSegmentBytes(url)
        segmentCache[url] = body to (System.currentTimeMillis() + SEGMENT_CACHE_TTL_MS)
        if (segmentCache.size > SEGMENT_CACHE_MAX) {
            val t = System.currentTimeMillis()
            val it = segmentCache.entries.iterator()
            while (it.hasNext()) {
                if (it.next().value.second <= t) it.remove()
            }
            while (segmentCache.size > SEGMENT_CACHE_MAX) {
                val oldest = segmentCache.entries.iterator()
                if (!oldest.hasNext()) break
                oldest.next()
                oldest.remove()
            }
        }
        return SegmentRange.slice(body, range)
    }
}
