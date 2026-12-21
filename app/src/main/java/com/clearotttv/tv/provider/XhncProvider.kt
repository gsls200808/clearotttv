package com.clearotttv.tv.provider

import org.json.JSONObject
import java.net.URL

/** 新湖南，对应 NestJS src/xhnc/xhnc.service.ts */
class XhncProvider : TvProvider {
    companion object {
        private val CHANNEL_IDS = linkedMapOf(
            "gyxw" to Pair("7", "桂阳新闻综合"),
            "sdds" to Pair("13", "邵东电视台"),
            "zfxdst" to Pair("18", "中方县电视台"),
            "zjdst" to Pair("20", "芷江电视台"),
            "xhdst" to Pair("170", "新化电视台"),
            "lsdst" to Pair("26", "蓝山电视台"),
            "lydst" to Pair("27", "耒阳电视台"),
            "hszh" to Pair("31", "汉寿综合频道"),
            "jzzh" to Pair("34", "靖州综合频道"),
            "mydst" to Pair("38", "麻阳电视台"),
            "yxdst" to Pair("158", "攸县电视台"),
            "hyzh" to Pair("134", "花垣综合"),
            "jszh" to Pair("143", "吉首综合"),
            "gzds" to Pair("144", "古丈电视"),
            "lszh" to Pair("146", "龙山综合"),
            "lwzh" to Pair("148", "临武综合"),
            "rcdst" to Pair("149", "汝城电视台"),
            "yjzh" to Pair("163", "沅江综合"),
            "xyxw" to Pair("165", "湘阴新闻"),
            "mlzh" to Pair("166", "汨罗综合"),
            "cctv1" to Pair("168", "CCTV1综合"),
            "cbds" to Pair("169", "城步电视"),
            "gdrm" to Pair("174", "桂东融媒"),
            "hdxdst" to Pair("180", "衡东县电视台"),
            "sndst" to Pair("182", "绥宁电视台"),
            "hyxdst" to Pair("183", "衡阳县电视台"),
            "jhxwzh" to Pair("184", "嘉禾新闻综合"),
            "ahzh" to Pair("204", "安化综合"),
        )

        val CHANNELS = CHANNEL_IDS.map { (vodId, v) ->
            TvChannel("xhnc", vodId, v.second, "新湖南")
        }

        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/158.0.0.0 Safari/537.36"
        private val UPSTREAM_HEADERS = mapOf(
            "User-Agent" to UA,
            "Accept" to "*/*",
            "Referer" to "https://xhncloud.voc.com.cn/",
            "Origin" to "https://xhncloud.voc.com.cn",
        )
        private val ALLOWED_HOSTS = listOf("voc.com.cn")
    }

    override val module: String = "xhnc"

    private fun resolveOrgId(orgId: String?, vodId: String?): String {
        if (!orgId.isNullOrEmpty()) return orgId
        val id = vodId?.takeIf { CHANNEL_IDS.containsKey(it) } ?: "xyxw"
        return CHANNEL_IDS.getValue(id).first
    }

    private fun validateStreamUrl(url: String): String {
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

    private fun fetchPlayUrl(orgId: String): String {
        val body = JSONObject()
            .put("org_id", orgId)
            .put("channel_type", 1)
            .toString()
        val headers = mapOf(
            "Content-Type" to "application/json;charset=UTF-8",
            "Accept" to "application/json, text/plain, */*",
            "User-Agent" to UA,
            "Referer" to "https://xhncloud.voc.com.cn/portal/live/tvdetail/",
            "Origin" to "https://xhncloud.voc.com.cn",
            "rmt-request-time" to System.currentTimeMillis().toString(),
        )
        val res = HttpUtil.request(
            "https://xhncloud.voc.com.cn/api/television/channel",
            method = "POST",
            headers = headers,
            body = body.toByteArray(Charsets.UTF_8),
            timeoutMs = 12000,
        )
        if (res.status !in 200..299) throw ApiError(403, "No play URL found")
        val playUrl = try {
            JSONObject(res.text()).optJSONArray("data")
                ?.optJSONObject(0)
                ?.optString("play_url")
                ?: ""
        } catch (e: Exception) {
            ""
        }
        if (playUrl.isEmpty()) throw ApiError(403, "No play URL found")
        return validateStreamUrl(playUrl)
    }

    override fun getPlaylist(baseUrl: String, params: Map<String, String>): PlaylistResult {
        val orgId = resolveOrgId(params["orgId"], params["vodId"])
        var lastError: Throwable? = null
        for (attempt in 0..1) {
            try {
                val playUrl = fetchPlayUrl(orgId)
                val res = HttpUtil.get(playUrl, UPSTREAM_HEADERS, 10000)
                if (res.status !in 200..299) throw RuntimeException("upstream playlist ${res.status}")
                var text = res.text()
                var playlistUrl = res.finalUrl.ifEmpty { playUrl }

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
                    val variantUrl = validateStreamUrl(HttpUtil.resolveUrl(playlistUrl, variant))
                    val vr = HttpUtil.get(variantUrl, UPSTREAM_HEADERS, 10000)
                    if (vr.status !in 200..299) throw RuntimeException("upstream variant ${vr.status}")
                    text = vr.text()
                    playlistUrl = vr.finalUrl.ifEmpty { variantUrl }
                }

                val segBase = "$baseUrl/api/xhnc/seg?u="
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
                                    val abs = validateStreamUrl(HttpUtil.resolveUrl(playlistUrl, uri))
                                    "URI=\"$segBase${HttpUtil.b64UrlEncode(abs.toByteArray(Charsets.UTF_8))}\""
                                } catch (e: Exception) {
                                    m.value
                                }
                            }
                        }
                    } else {
                        try {
                            val abs = validateStreamUrl(HttpUtil.resolveUrl(playlistUrl, t))
                            "$segBase${HttpUtil.b64UrlEncode(abs.toByteArray(Charsets.UTF_8))}"
                        } catch (e: Exception) {
                            line
                        }
                    }
                }
                return PlaylistResult.M3u8(out)
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw ApiError(403, lastError?.message ?: "API not available")
    }

    override fun getSegment(params: Map<String, String>, range: String?): SegmentResult {
        val encoded = params["u"]
        if (encoded.isNullOrEmpty()) throw ApiError(403, "missing url")
        val url = validateStreamUrl(String(HttpUtil.b64UrlDecode(encoded), Charsets.UTF_8))
        val res = HttpUtil.get(url, UPSTREAM_HEADERS, 15000)
        if (res.status !in 200..299) throw RuntimeException("upstream segment ${res.status}")
        return SegmentRange.slice(res.body, range)
    }
}
