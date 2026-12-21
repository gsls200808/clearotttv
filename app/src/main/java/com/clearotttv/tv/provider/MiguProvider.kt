package com.clearotttv.tv.provider

import org.json.JSONArray
import org.json.JSONObject
import java.net.URL
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** 咪咕视频，对应 NestJS src/migu/migu.service.ts（wasm 加解密由 JsRuntime 执行） */
class MiguProvider : TvProvider {
    companion object {
        private val CCTV_CHANNELS = listOf(
            arrayOf("cctv1", "608807420", "CCTV-1 综合"),
            arrayOf("cctv2", "631780532", "CCTV-2 财经"),
            arrayOf("cctv3", "624878271", "CCTV-3 综艺"),
            arrayOf("cctv4", "631780421", "CCTV-4 中文国际(亚)"),
            arrayOf("cctv6", "624878396", "CCTV-6 电影"),
            arrayOf("cctv7", "673168121", "CCTV-7 国防军事"),
            arrayOf("cctv8", "624878356", "CCTV-8 电视剧"),
            arrayOf("cctv9", "673168140", "CCTV-9 纪录"),
            arrayOf("cctv10", "624878405", "CCTV-10 科教"),
            arrayOf("cctv11", "667987558", "CCTV-11 戏曲"),
            arrayOf("cctv12", "673168185", "CCTV-12 社会与法"),
            arrayOf("cctv13", "608807423", "CCTV-13 新闻"),
            arrayOf("cctv14", "624878440", "CCTV-14 少儿"),
            arrayOf("cctv15", "673168223", "CCTV-15 音乐"),
            arrayOf("cctv17", "673168256", "CCTV-17 农业农村"),
            arrayOf("cctv4a", "608807416", "CCTV-4 中文国际(美)"),
            arrayOf("cctv4e", "608807419", "CCTV-4 中文国际(欧)"),
            arrayOf("cgtndoc", "609006487", "CGTN 外语纪录"),
            arrayOf("cgtnar", "609154345", "CGTN 阿拉伯语"),
            arrayOf("cgtnes", "609006450", "CGTN 西班牙语"),
            arrayOf("cgtnfr", "609006476", "CGTN 法语"),
            arrayOf("cgtnru", "609006446", "CGTN 俄语"),
            arrayOf("cgtn", "609017205", "CGTN"),
            arrayOf("laogushi", "884121956", "老故事"),
            arrayOf("faxianzhilv", "624878970", "发现之旅"),
        )
        private val WEISHI_CHANNELS = listOf(
            arrayOf("651632648", "651632648", "东方卫视"),
            arrayOf("623899368", "623899368", "江苏卫视"),
            arrayOf("630287636", "630287636", "北京卫视"),
            arrayOf("630291707", "630291707", "辽宁卫视"),
            arrayOf("962042070", "962042070", "河北卫视"),
            arrayOf("783847495", "783847495", "江西卫视"),
            arrayOf("790187291", "790187291", "河南卫视"),
            arrayOf("738910838", "738910838", "陕西卫视"),
            arrayOf("608917627", "608917627", "大湾区卫视"),
            arrayOf("947472496", "947472496", "湖北卫视"),
            arrayOf("947472500", "947472500", "吉林卫视"),
            arrayOf("947472506", "947472506", "青海卫视"),
            arrayOf("849116810", "849116810", "东南卫视"),
            arrayOf("947472502", "947472502", "海南卫视"),
            arrayOf("849119120", "849119120", "海峡卫视"),
            arrayOf("956904896", "956904896", "中国农林卫视"),
            arrayOf("956923145", "956923145", "兵团卫视"),
            arrayOf("738910535", "738910535", "宁夏卫视"),
            arrayOf("738910914", "738910914", "重庆卫视"),
            arrayOf("961023778", "961023778", "三沙卫视"),
            arrayOf("738906901", "738906901", "黑龙江卫视"),
        )
        private val LOCAL_CHANNELS = listOf(
            arrayOf("651632657", "651632657", "上视新闻综合"),
            arrayOf("617290047", "617290047", "上视东方影视"),
            arrayOf("608780988", "608780988", "上海第一财经"),
            arrayOf("838109047", "838109047", "南京新闻综合频道"),
            arrayOf("838153729", "838153729", "南京教科频道"),
            arrayOf("838151753", "838151753", "南京十八频道"),
            arrayOf("626064707", "626064707", "体育休闲频道"),
            arrayOf("626064714", "626064714", "江苏城市频道"),
            arrayOf("626064674", "626064674", "江苏国际"),
            arrayOf("628008321", "628008321", "江苏教育"),
            arrayOf("626064697", "626064697", "江苏影视频道"),
            arrayOf("626065193", "626065193", "江苏综艺频道"),
            arrayOf("626064693", "626064693", "公共新闻频道"),
            arrayOf("639731825", "639731825", "盐城新闻综合"),
            arrayOf("639731826", "639731826", "淮安新闻综合"),
            arrayOf("639731818", "639731818", "泰州新闻综合"),
            arrayOf("639731715", "639731715", "连云港新闻综合"),
            arrayOf("639731832", "639731832", "宿迁新闻综合"),
            arrayOf("639731747", "639731747", "徐州新闻综合"),
            arrayOf("626064703", "626064703", "优漫卡通频道"),
            arrayOf("955227985", "955227985", "南通新闻综合"),
            arrayOf("955227996", "955227996", "宜兴新闻综合"),
            arrayOf("639737327", "639737327", "溧水新闻综合"),
            arrayOf("956909362", "956909362", "陕西银龄频道"),
            arrayOf("956909358", "956909358", "陕西都市青春频道"),
            arrayOf("956909356", "956909356", "陕西体育休闲频道"),
            arrayOf("956909303", "956909303", "陕西秦腔频道"),
            arrayOf("956909289", "956909289", "陕西新闻资讯频道"),
            arrayOf("956923159", "956923159", "财富天下"),
            arrayOf("639731783", "639731783", "镇江新闻综合"),
            arrayOf("962067517", "962067517", "海南广播电视总台新闻频道"),
            arrayOf("962045226", "962045226", "海南广播电视总台自贸频道"),
            arrayOf("962045223", "962045223", "海南广播电视总台社会与法频道"),
            arrayOf("962067526", "962067526", "海南广播电视总台文旅频道"),
            arrayOf("962067523", "962067523", "海南广播电视总台少儿频道"),
            arrayOf("639731952", "639731952", "广东珠江频道"),
            arrayOf("968553133", "968553133", "吉林生活频道"),
            arrayOf("968553163", "968553163", "吉林综艺文化频道"),
            arrayOf("968553176", "968553176", "吉林乡村频道"),
            arrayOf("968553184", "968553184", "吉林影视频道"),
            arrayOf("968553190", "968553190", "吉林都市频道"),
        )
        private val OTHER_CHANNELS = listOf(
            arrayOf("646596895", "646596895", "赛事最经典"),
            arrayOf("629943305", "629943305", "体坛名栏汇"),
            arrayOf("637444975", "637444975", "四海钓鱼"),
            arrayOf("915512915", "915512915", "24小时城市联赛轮播台"),
            arrayOf("958475359", "958475359", "武术世界"),
            arrayOf("961930263", "961930263", "快乐垂钓"),
            arrayOf("713600957", "713600957", "建党105周年巡礼"),
            arrayOf("625703337", "625703337", "经典香港电影"),
            arrayOf("619495952", "619495952", "新片放映厅"),
            arrayOf("952383261", "952383261", "CHC影迷电影"),
            arrayOf("614961829", "614961829", "南方影视"),
            arrayOf("923287154", "923287154", "CETV1"),
            arrayOf("923287211", "923287211", "CETV2"),
            arrayOf("923287339", "923287339", "CETV4"),
            arrayOf("609154353", "609154353", "山东教育"),
            arrayOf("968663920", "968663920", "书画频道"),
            arrayOf("609158151", "609158151", "熊猫频道01高清"),
            arrayOf("608933610", "608933610", "熊猫频道1"),
            arrayOf("608933640", "608933640", "熊猫频道2"),
            arrayOf("608934619", "608934619", "熊猫频道3"),
            arrayOf("608934721", "608934721", "熊猫频道4"),
            arrayOf("608935104", "608935104", "熊猫频道5"),
            arrayOf("608935797", "608935797", "熊猫频道6"),
            arrayOf("609169286", "609169286", "熊猫频道7"),
            arrayOf("609169287", "609169287", "熊猫频道8"),
            arrayOf("609169226", "609169226", "熊猫频道9"),
            arrayOf("609169285", "609169285", "熊猫频道10"),
            arrayOf("629942228", "629942228", "最强综艺趴"),
            arrayOf("614952364", "614952364", "嘉佳卡通"),
            arrayOf("629942219", "629942219", "经典动画大集合"),
            arrayOf("713589837", "713589837", "新动力量创一流"),
            arrayOf("959986618", "959986618", "中华特产"),
            arrayOf("958475356", "958475356", "环球旅游"),
            arrayOf("961930369", "961930369", "梨园频道"),
        )

        val CHANNELS: List<TvChannel> =
            CCTV_CHANNELS.map { TvChannel("migu", it[0], it[2], "咪咕央视") } +
                WEISHI_CHANNELS.map { TvChannel("migu", it[0], it[2], "咪咕卫视") } +
                LOCAL_CHANNELS.map { TvChannel("migu", it[0], it[2], "咪咕地方") } +
                OTHER_CHANNELS.map { TvChannel("migu", it[0], it[2], "咪咕其他") }

        private val VOD_MAP: Map<String, String> =
            (CCTV_CHANNELS + WEISHI_CHANNELS + LOCAL_CHANNELS + OTHER_CHANNELS)
                .associate { it[0] to it[1] }

        private const val CHANNEL_ID = "0131_10010001005"
        private const val UA =
            "Mozilla/5.0 (iPhone; CPU iPhone OS 16_6 like Mac OS X) AppleWebKit/605.1.15 " +
                "(KHTML, like Gecko) Version/16.6 Mobile/15E148 Safari/604.1"
        private val COMMON_HEADERS = mapOf(
            "appid" to "miguvideo",
            "channel" to "H5",
            "appcode" to "miguvideo_default_h5",
            "terminalid" to "h5",
            "Origin" to "https://m.miguvideo.com",
            "Referer" to "https://m.miguvideo.com/",
            "User-Agent" to UA,
        )
        private val CDN_HEADERS = mapOf(
            "User-Agent" to UA,
            "Accept" to "application/json, text/plain, */*",
            "Referer" to "https://m.miguvideo.com/",
            "Origin" to "https://m.miguvideo.com",
        )
        private val ALLOWED_HOSTS = listOf("miguvideo.com", "cmvideo.cn")
        private const val FACTOR_URL =
            "https://webapi.miguvideo.com/gateway/app-management/videox/staticcache/v2/factor/miguvideo/h5"
    }

    override val module: String = "migu"

    private data class FactorInfo(val factor: String, val sv: String, val exp: Long)
    private data class PlaylistData(val text: String, val playlistUrl: String, val exp: Long)
    private data class SegEntry(val buf: ByteArray, val exp: Long)

    @Volatile
    private var factorCache: FactorInfo? = null
    private val playlistCache = ConcurrentHashMap<String, PlaylistData>()
    private val segmentCache = ConcurrentHashMap<String, SegEntry>()

    private fun p83(vararg args: String): String {
        return JsRuntime.call("migu_p83", JSONArray(args.toList()).toString())
    }

    private fun resolvePid(input: String?): String {
        if (input.isNullOrEmpty()) return VOD_MAP.getValue("cctv1")
        VOD_MAP[input]?.let { return it }
        if (Regex("^\\d+$").matches(input)) return input
        return VOD_MAP.getValue("cctv1")
    }

    /** 对应 NestJS GET /api/migu/info?vodId= */
    fun getInfo(vodId: String?): String {
        val pid = resolvePid(vodId)
        val url = "https://v2-sc.miguvideo.com/program/v3/cont/playing-info/$pid"
        val res = HttpUtil.get(url, COMMON_HEADERS, 10000)
        if (res.status !in 200..299) throw RuntimeException("info ${res.status}")
        val body = try {
            JSONObject(res.text()).optJSONObject("body")
        } catch (e: Exception) {
            null
        }
        val out = JSONObject()
        out.put("pid", pid)
        out.put("name", body?.opt("name") ?: JSONObject.NULL)
        out.put("detail", body?.opt("detail") ?: JSONObject.NULL)
        out.put("assetID", body?.opt("assetID") ?: JSONObject.NULL)
        return out.toString()
    }

    private fun getFactor(force: Boolean): FactorInfo {
        val cached = factorCache
        if (!force && cached != null && cached.exp > System.currentTimeMillis()) return cached
        val res = HttpUtil.get(FACTOR_URL, COMMON_HEADERS, 10000)
        if (res.status !in 200..299) throw RuntimeException("factor http ${res.status}")
        val raw = res.text()
        var jsErr: String? = null
        val decrypted = try {
            JsRuntime.call("migu_gateway_decrypt", JSONArray(listOf(raw)).toString())
        } catch (e: Exception) {
            jsErr = e.message ?: e.javaClass.simpleName
            raw
        }
        val json = try {
            JSONObject(decrypted)
        } catch (e: Exception) {
            try {
                JSONObject(raw)
            } catch (e2: Exception) {
                throw RuntimeException(
                    "factor decrypt failed: js=${jsErr ?: "none"} rawLen=${raw.length} " +
                        "rawHead=${raw.take(24)} decHead=${decrypted.take(80)}",
                )
            }
        }
        val body = json.optJSONObject("body")
        val factor = body?.optString("factor") ?: ""
        val sv = body?.optString("sv") ?: ""
        if (factor.isEmpty() || sv.isEmpty()) throw RuntimeException("factor missing")
        val dv = json.optLong("x-amz-meta-dv", System.currentTimeMillis())
        val info = FactorInfo(factor, sv, dv + 60 * 60 * 1000L)
        factorCache = info
        return info
    }

    private fun requestPlayUrl(pid: String): String {
        val clientId = UUID.randomUUID().toString()
        val timestamp = System.currentTimeMillis().toString()
        val devId = p83("a91f", clientId, "", "h5", "prd")
        val signN = p83("d8q3", timestamp + pid + clientId, "", "h5", "prd")
        val params = JSONObject()
            .put("contId", pid)
            .put("rateType", "3")
            .put("clientId", clientId)
            .put("timestamp", timestamp)
            .put("startPlay", true)
            .put("devId", devId)
            .put("ums", "1")
            .put("signN", signN)
            .put("xh265", false)
            .put("channelId", CHANNEL_ID)
        val request = p83("u5m0", params.toString(), "", "h5", "prd")
        val headers = COMMON_HEADERS + mapOf(
            "x-up-client-channel-id" to CHANNEL_ID,
            "support-pendant" to "1",
            "clientid" to clientId,
            "accept" to "application/json, text/plain, */*",
        )
        val url = "https://webapi.miguvideo.com/gateway/playurl/secret/v2/play/playurl?request=$request"
        val res = HttpUtil.get(url, headers, 10000)
        val text = res.text()
        val json = try {
            JSONObject(text)
        } catch (e: Exception) {
            throw RuntimeException("playurl invalid response ${res.status}")
        }
        if (json.isNull("body")) {
            throw RuntimeException("playurl failed: ${text.take(200)}")
        }
        val bodyStr = json.opt("body")?.toString() ?: ""
        val plain = p83("p7y4", bodyStr, "", "h5", "prd")
        val data = try {
            JSONObject(plain)
        } catch (e: Exception) {
            throw RuntimeException("playurl no urlInfo: ${plain.take(200)}")
        }
        val playUrl = data.optJSONObject("urlInfo")?.optString("url") ?: ""
        if (playUrl.isEmpty()) throw RuntimeException("playurl no urlInfo: ${plain.take(200)}")
        return playUrl
    }

    private fun parseQuery(url: String): Map<String, String> {
        val idx = url.indexOf('?')
        if (idx < 0) return emptyMap()
        val query = url.substring(idx + 1).substringBefore('#')
        val out = LinkedHashMap<String, String>()
        for (part in query.split("&")) {
            if (part.isEmpty()) continue
            val eq = part.indexOf('=')
            val k = if (eq >= 0) part.substring(0, eq) else part
            val v = if (eq >= 0) part.substring(eq + 1) else ""
            out[decodeUrlComponent(k)] = decodeUrlComponent(v)
        }
        return out
    }

    private fun decodeUrlComponent(s: String): String {
        return try {
            java.net.URLDecoder.decode(s, "UTF-8")
        } catch (e: Exception) {
            s
        }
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

    private fun resolvePlaylist(pid: String): PlaylistData {
        val now = System.currentTimeMillis()
        playlistCache[pid]?.let { if (it.exp > now) return it }

        var factor = getFactor(false)
        var playUrl = ""
        var lastErr: Throwable? = null
        for (attempt in 0..1) {
            try {
                playUrl = requestPlayUrl(pid)
                lastErr = null
                break
            } catch (e: Exception) {
                lastErr = e
                factor = getFactor(true)
            }
        }
        if (lastErr != null) throw lastErr

        val q = parseQuery(playUrl)
        val replayParams = JSONObject()
            .put("ProgramID", q["ProgramID"] ?: pid)
            .put("timestamp", q["timestamp"] ?: System.currentTimeMillis().toString())
            .put("puData", q["puData"] ?: "")
            .put("Channel_ID", q["Channel_ID"] ?: CHANNEL_ID)
            .put("factor", factor.factor)
            .put("mode", "s005")
        val dd = JsRuntime.call("migu_mg_replay", JSONArray().put(replayParams).toString())
        val finalUrl = "$playUrl&ddCalcu=$dd&sv=${factor.sv}"

        val gslbRes = HttpUtil.get("$finalUrl&crossdomain=www", CDN_HEADERS, 10000)
        if (gslbRes.status !in 200..299) throw RuntimeException("upstream gslb ${gslbRes.status}")
        val gslbText = gslbRes.text().trim()
        var masterUrl = finalUrl
        var masterText = gslbText
        if (!gslbText.startsWith("#EXTM3U")) {
            masterUrl = validateSegmentUrl(gslbText.replace(Regex("&?crossdomain=www"), ""))
            val masterRes = HttpUtil.get(masterUrl, CDN_HEADERS, 10000)
            if (masterRes.status !in 200..299) throw RuntimeException("upstream master ${masterRes.status}")
            masterText = masterRes.text()
        }

        var mediaText = masterText
        var playlistUrl = masterUrl
        if (masterText.contains("#EXT-X-STREAM-INF")) {
            val lines = masterText.split(Regex("\r?\n"))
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
            val variantUrl = HttpUtil.resolveUrl(masterUrl, variant)
            val vr = HttpUtil.get(variantUrl, CDN_HEADERS + mapOf("Accept" to "*/*"), 10000)
            val vt = vr.text()
            if (!vt.startsWith("#EXTM3U")) throw RuntimeException("upstream variant ${vr.status}")
            mediaText = vt
            playlistUrl = variantUrl
        }
        if (!mediaText.startsWith("#EXTM3U")) {
            throw RuntimeException("upstream playlist invalid: ${mediaText.take(100)}")
        }
        val result = PlaylistData(mediaText, playlistUrl, System.currentTimeMillis() + 5000L)
        playlistCache[pid] = result
        if (playlistCache.size > 40) {
            val t = System.currentTimeMillis()
            val it = playlistCache.entries.iterator()
            while (it.hasNext()) {
                if (it.next().value.exp <= t) it.remove()
            }
        }
        return result
    }

    override fun getPlaylist(baseUrl: String, params: Map<String, String>): PlaylistResult {
        val pid = resolvePid(params["vodId"]?.ifEmpty { params["channelId"] })
        val playlist = resolvePlaylist(pid)
        val segBase = "$baseUrl/api/migu/seg?u="
        val out = playlist.text.split(Regex("\r?\n")).joinToString("\n") { line ->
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
                            val abs = HttpUtil.resolveUrl(playlist.playlistUrl, uri)
                            "URI=\"$segBase${HttpUtil.b64UrlEncode(abs.toByteArray(Charsets.UTF_8))}\""
                        } catch (e: Exception) {
                            m.value
                        }
                    }
                }
            } else {
                try {
                    val abs = HttpUtil.resolveUrl(playlist.playlistUrl, t)
                    "$segBase${HttpUtil.b64UrlEncode(abs.toByteArray(Charsets.UTF_8))}"
                } catch (e: Exception) {
                    line
                }
            }
        }
        return PlaylistResult.M3u8(out)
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
            val res = HttpUtil.get(url, CDN_HEADERS + mapOf("Accept" to "*/*"), 15000)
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
