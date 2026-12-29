package com.clearotttv.tv.provider

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

data class SichuanChannel(
    val id: String,
    val city: String,
    val name: String,
    val kind: String,
    val page: String,
    val media: String,
    val contentId: String? = null,
    val liveId: Int? = null,
    val apiBase: String? = null,
    val sourceField: String? = null,
    val nodeId: String? = null,
    val siteId: String? = null,
    val tenant: String? = null,
    val signed: Boolean = false,
    val dispatch: Boolean = false,
)

/** 四川市州 24 路频道，对应 NestJS src/sichuan-cities/protocol.ts 与 sichuan-cities.service.ts */
class SichuanCitiesProvider : TvProvider {

    companion object {
        private const val CLOUD_API = "https://cms.sctvcloud.com:37443/api/"
        private const val ABA_TENANT = "YzMyMDA="
        private const val ABA_NODE = "1504641996442759169"
        private const val BAZHONG_CATALOG = "https://www.bzgd.com/sctv/tv/index/tv.json"
        private const val MAX_TEXT_BYTES = 1024 * 1024
        private const val MAX_SEGMENT_BYTES = 8 * 1024 * 1024
        private val CDN_HOST_RE = Regex("^[a-z0-9-]+\\.100ycdn\\.com$", RegexOption.IGNORE_CASE)
        private val IPV4_RE = Regex("^(\\d+)\\.(\\d+)\\.(\\d+)\\.(\\d+)$")

        private fun nmip(host: String, id: Int): String =
            "https://$host/nmip-media/channellive/channel$id/playlist.m3u8"

        val CHANNELS: List<SichuanChannel> = listOf(
            SichuanChannel(
                "mytv1", "绵阳", "绵阳新闻综合", "html",
                "http://www.myntv.cn/html/zb/mytv1.asp",
                "http://fjgcl.myxwcm.cn/live/9ff5a9b001971000b986a10c00000000/playlist.m3u8",
            ),
            SichuanChannel(
                "lztv1", "泸州", "泸州新闻综合", "html",
                "https://www.luzhoubs.com/lztv1/index.html", nmip("m3u8channel.luzhoubs.com", 106011),
            ),
            SichuanChannel(
                "lztv3", "泸州", "泸州科教生活", "html",
                "https://www.luzhoubs.com/lztv3/index.html", nmip("m3u8channel.luzhoubs.com", 103074),
            ),
            SichuanChannel(
                "sntv1", "遂宁", "遂宁综合", "html",
                "https://www.snxw.com/", "https://szyplaytv.snxw.com/live/xwzh/playlist.m3u8",
            ),
            SichuanChannel(
                "njtv1", "内江", "内江综合", "neijiang",
                "https://xmt.njrbs.cn/bencandy.php?fid=43&id=972",
                "https://stream.njrbs.cn/hls_njtv_direct/1.m3u8",
            ),
            SichuanChannel(
                "dztv1", "达州", "达州新闻综合", "nmip",
                "https://www.dzrm.cn/cms/tv/13560916", nmip("m3u8channel.dzrm.cn", 104234),
                contentId = "13560916",
            ),
            SichuanChannel(
                "dztv2", "达州", "达州文化生活", "nmip",
                "https://www.dzrm.cn/cms/tv/13560089", nmip("m3u8channel.dzrm.cn", 104727),
                contentId = "13560089",
            ),
            SichuanChannel(
                "tctv", "达州", "达州通川", "nmip",
                "https://www.dzrm.cn/cms/tv/13559838", nmip("m3u8channel.dzrm.cn", 105011),
                contentId = "13559838",
            ),
            SichuanChannel(
                "bztv1", "巴中", "巴中综合", "bazhong",
                "https://www.bzgd.com/1902/index",
                "https://livetv.bzitv.cn/live/260315BZTVlive1001/hls.m3u8",
                contentId = "6725",
            ),
            SichuanChannel(
                "bztv2", "巴中", "巴中文旅生活", "bazhong",
                "https://www.bzgd.com/1902/index",
                "https://livetv.bzitv.cn/live/260613BZTVlive1002/hls.m3u8",
                contentId = "6726",
            ),
            SichuanChannel(
                "gztv1", "甘孜", "甘孜综合", "nmip",
                "https://www.ganzitv.com/cms/tv/1027139", nmip("m3u8channel.ganzitv.com", 1),
                contentId = "1027139",
            ),
            SichuanChannel(
                "abtv1", "阿坝", "阿坝新闻综合", "aba",
                "https://www.aba-news.com.cn/",
                "https://apppull.aba-news.com.cn/live/be5325350190100009f6751d00000000/playlist.m3u8",
                contentId = "1523946498072231937",
            ),
            SichuanChannel(
                "abtv2", "阿坝", "阿坝藏语综合", "aba",
                "https://www.aba-news.com.cn/",
                "https://apppull.aba-news.com.cn/live/be57fb5401901000b611a82100000000/playlist.m3u8",
                contentId = "1504727504570355714",
            ),
            SichuanChannel(
                "gytv1", "广元", "广元新闻综合", "dfsx",
                "https://m.dzsm.com/cms/a/1006352/content",
                "https://m3u8.channel.dzsm.com/nmip-media/channellive/channel100999/playlist.m3u8",
                contentId = "1006352", liveId = 100999, apiBase = "https://api.dzsm.com/cms/public",
                sourceField = "component",
            ),
            SichuanChannel(
                "ybtv1", "宜宾", "宜宾新闻综合", "dfsx",
                "https://m.yibinrm.cn/cms/a/43174882/content",
                "https://aliplay.yibinrm.cn/yryb/tv1.m3u8",
                contentId = "43174882", liveId = 100134, apiBase = "https://m.yibinrm.cn/v2/cms/public",
                sourceField = "link",
            ),
            SichuanChannel(
                "ybtv2", "宜宾", "宜宾科教文旅", "dfsx",
                "https://m.yibinrm.cn/cms/a/43174964/content",
                "https://aliplay.yibinrm.cn/yryb/tv2.m3u8",
                contentId = "43174964", liveId = 100989, apiBase = "https://m.yibinrm.cn/v2/cms/public",
                sourceField = "link",
            ),
            SichuanChannel(
                "lstv1", "凉山", "凉山新闻综合", "dfsx",
                "https://m.i0834.cn/cms/a/1052185/content",
                "https://tvlive.i0834.cn/nmip-media/channellive/channel114103/playlist.m3u8",
                contentId = "1052185", liveId = 114103, apiBase = "https://m.i0834.cn/v2/cms/public",
                sourceField = "component",
            ),
            SichuanChannel(
                "lstv2", "凉山", "凉山彝语综合", "dfsx",
                "https://m.i0834.cn/cms/a/1056318/content",
                "https://tvlive.i0834.cn/nmip-media/channellive/channel115044/playlist.m3u8",
                contentId = "1056318", liveId = 115044, apiBase = "https://m.i0834.cn/v2/cms/public",
                sourceField = "component",
            ),
            SichuanChannel(
                "yatv1", "雅安", "雅安新闻综合", "dfsx",
                "https://m.yunxya.com/cms/a/1030244/content",
                "http://m3u8channel.yunxya.com/nmip-media/channellive/channel100966/playlist.m3u8",
                contentId = "1030244", liveId = 100028, apiBase = "https://m.yunxya.com/v2/cms/public",
                sourceField = "link",
            ),
            SichuanChannel(
                "lshantv1", "乐山", "乐山新闻综合", "cloud",
                "https://rmt.leshan.cn/",
                "http://pwpull.leshan.cn/live/21609091019110008654ed1a00000000/playlist.m3u8",
                contentId = "1742401486903521281", nodeId = "1817400274017325058",
                tenant = "YTExMDA=", dispatch = true,
            ),
            SichuanChannel(
                "mstv1", "眉山", "眉山综合", "cloud",
                "https://mszy.mseke.cn/",
                "http://mspull.mseke.cn/live/4027d88f01a2100006369e9900000000/playlist.m3u8",
                contentId = "1867078614933381121", nodeId = "1867459318922403842",
                tenant = "bTE0MDA=", signed = true, dispatch = true,
            ),
            SichuanChannel(
                "zytv1", "资阳", "资阳新闻综合", "ziyang",
                "https://www.zyrb.com.cn/tvradio_dvw/tv_detail_dvw.html?domain=https://appmgr.zyrb.com.cn&tv_id=1",
                "https://zytvpull.zyrb.com.cn/live/sobeystream_1752554871.m3u8",
                contentId = "1",
            ),
            SichuanChannel(
                "dytv1", "德阳", "德阳新闻综合", "deyang",
                "https://download.deyangnews.cn/", "https://zb.dywang.cn/live/xwpd.m3u8",
                contentId = "1",
            ),
            SichuanChannel(
                "pzhtv1", "攀枝花", "攀枝花新闻综合", "panzhihua",
                "https://www.pzhxinwen.cn/html/rft/live.html?channelId=d1f8066886ea4ed1a4f55acea5ef42bc&type=1&siteId=4399a78804af48b285f25614750a77fe",
                "https://pzhlive.pzhxinwen.cn/pzhxw/pzh_xw.m3u8",
                contentId = "d1f8066886ea4ed1a4f55acea5ef42bc",
                siteId = "4399a78804af48b285f25614750a77fe",
            ),
            SichuanChannel(
                "nctv1", "南充", "南充综合", "cloud",
                "https://rmt.cnncw.cn/",
                "https://ncpull.cnncw.cn/live/2be69226019c10009bf1323e00000000/playlist.m3u8",
                contentId = "1962907990741680130", nodeId = "1835203958696394753",
                tenant = "TjEzMDA=", signed = true, dispatch = true,
            ),
        )

        val TV_CHANNELS = CHANNELS.map { TvChannel("sichuan-cities", it.id, it.name, "四川市州") }

        private val CHANNEL_BY_ID = CHANNELS.associateBy { it.id }
        private const val SEGMENT_CACHE_TTL_MS = 120_000L
        private const val SEGMENT_CACHE_MAX = 40

        private fun publicIPv4(host: String): Boolean {
            val m = IPV4_RE.find(host) ?: return false
            val a = m.groupValues[1].toIntOrNull() ?: return false
            val b = m.groupValues[2].toIntOrNull() ?: return false
            return !(a == 0 || a == 10 || a == 127 || a >= 224 ||
                (a == 100 && b in 64..127) ||
                (a == 169 && b == 254) ||
                (a == 172 && b in 16..31) ||
                (a == 192 && (b == 0 || b == 168)) ||
                (a == 198 && (b == 18 || b == 19)))
        }

        private fun mediaHeaders(raw: String, channel: SichuanChannel): Map<String, String> {
            officialMedia(raw, channel, true)
            val page = URL(channel.page)
            return mapOf(
                "User-Agent" to "Mozilla/5.0",
                "Referer" to channel.page,
                "Origin" to "${page.protocol}://${page.host}",
            )
        }

        /** 初始清单须和已验证的官方频道匹配；分片只允许同台的官方目录 */
        private fun officialMedia(raw: String, channel: SichuanChannel, asset: Boolean = false): String {
            val u = try {
                URL(raw.trim())
            } catch (e: Exception) {
                throw RuntimeException("官方媒体地址无效")
            }
            val expected = URL(channel.media)
            val dir = expected.path.substring(0, expected.path.lastIndexOf('/') + 1)
            val dispatched = asset &&
                (channel.id == "mytv1" || channel.kind == "aba" || channel.dispatch) &&
                (CDN_HOST_RE.matches(u.host) ||
                    ((channel.id == "mytv1" || channel.dispatch) && publicIPv4(u.host))) &&
                u.path.startsWith("/${expected.host}$dir")
            if (u.protocol != "http" && u.protocol != "https" ||
                !u.userInfo.isNullOrEmpty() ||
                u.port != -1 ||
                !u.ref.isNullOrEmpty() ||
                (expected.protocol == "https" && u.protocol != "https") ||
                (!dispatched && (u.host != expected.host ||
                    (if (asset) !u.path.startsWith(dir) else u.path != expected.path)))
            ) {
                throw RuntimeException("官方媒体地址与频道不符")
            }
            if (!asset && channel.id == "mytv1") {
                val query = u.query.orEmpty().split('&').associate { pair ->
                    val idx = pair.indexOf('=')
                    if (idx < 0) pair to "" else pair.substring(0, idx) to pair.substring(idx + 1)
                }
                if (query["wsSecret"].isNullOrEmpty() || query["wsTime"].isNullOrEmpty()) {
                    throw RuntimeException("绵阳官网未提供当前播放签名")
                }
            }
            return u.toString()
        }

        /** 不从注释里的旧播放器或已下线的频道取地址 */
        private fun playUrlFromHtml(html: String, channel: SichuanChannel): String {
            val text = html.replace(Regex("<!--[\\s\\S]*?-->"), "")
                .replace("&amp;", "&")
                .replace("\\/", "/")
            val urls = Regex("(?:https?:)?//[^\\s\"'<>]+[.]m3u8[^\\s\"'<>]*")
                .findAll(text)
            for (m in urls) {
                try {
                    return officialMedia(HttpUtil.resolveUrl(channel.page, m.value), channel)
                } catch (e: Exception) {
                    // 继续匹配下一个候选地址
                }
            }
            throw RuntimeException("官网没有本频道的有效直播地址")
        }

        private fun nmipUrl(payload: Any, channel: SichuanChannel): String {
            val obj = payload as? JSONObject ?: throw RuntimeException("官方接口返回了其他频道")
            if (obj.optString("id") != channel.contentId) throw RuntimeException("官方接口返回了其他频道")
            val lives = obj.optJSONObject("exdata")?.optJSONArray("lives") ?: JSONArray()
            for (i in 0 until lives.length()) {
                val row = lives.optJSONObject(i) ?: continue
                if (row.optInt("type") == 1 && !row.optString("m3u8_url").isNullOrBlank()) {
                    return officialMedia(row.optString("m3u8_url"), channel)
                }
            }
            throw RuntimeException("官方频道当前没有电视直播")
        }

        private fun bazhongUrl(payload: Any, channel: SichuanChannel): String {
            val obj = payload as? JSONObject ?: throw RuntimeException("巴中官方频道目录异常")
            if (obj.optInt("rs") != 200) throw RuntimeException("巴中官方频道目录异常")
            val rows = obj.optJSONObject("data")?.optJSONArray("channel")
                ?: throw RuntimeException("巴中官方目录没有本频道")
            for (i in 0 until rows.length()) {
                val row = rows.optJSONObject(i) ?: continue
                if (row.optString("channelId") == channel.contentId && !row.optString("liveUrl").isNullOrBlank()) {
                    return officialMedia(row.optString("liveUrl"), channel)
                }
            }
            throw RuntimeException("巴中官方目录没有本频道")
        }

        private fun dfsxContent(payload: Any, channel: SichuanChannel): JSONObject {
            val obj = payload as? JSONObject ?: throw RuntimeException("客户端返回了其他频道")
            if (obj.optString("id") != channel.contentId || obj.optString("type") != "live" ||
                obj.optJSONObject("fields")?.optInt("live_id") != channel.liveId
            ) {
                throw RuntimeException("客户端返回了其他频道")
            }
            return obj.optJSONObject("fields") ?: throw RuntimeException("客户端返回了其他频道")
        }

        private fun dfsxComponent(payload: Any, channel: SichuanChannel): String {
            val lives = payload as? JSONArray ?: throw RuntimeException("官方客户端没有本频道直播")
            for (i in 0 until lives.length()) {
                val row = lives.optJSONObject(i) ?: continue
                if (row.optInt("id") == channel.liveId && row.optInt("type") == 1 &&
                    !row.optString("m3u8_url").isNullOrBlank()
                ) {
                    return officialMedia(row.optString("m3u8_url"), channel)
                }
            }
            throw RuntimeException("官方客户端没有本频道直播")
        }

        private fun ziyangUrl(payload: Any, channel: SichuanChannel): String {
            val obj = payload as? JSONObject ?: throw RuntimeException("资阳客户端未提供公开电视直播")
            val row = if (obj.optInt("code") == 200) obj.optJSONObject("data") else null
            if (row == null || row.optString("tv_id") != channel.contentId || row.optInt("status") != 2) {
                throw RuntimeException("资阳客户端未提供公开电视直播")
            }
            return officialMedia(row.optString("url"), channel)
        }

        private fun deyangUrl(payload: Any, channel: SichuanChannel): String {
            val obj = payload as? JSONObject ?: throw RuntimeException("德阳客户端没有本频道直播")
            if (obj.optInt("code") != 1 || obj.optInt("status") != 200) {
                throw RuntimeException("德阳客户端没有本频道直播")
            }
            val rows = obj.optJSONArray("data") ?: throw RuntimeException("德阳客户端没有本频道直播")
            for (i in 0 until rows.length()) {
                val row = rows.optJSONObject(i) ?: continue
                if (row.optString("id") == channel.contentId && row.optString("mark") == "tv" &&
                    row.optInt("videoStatus") == 1
                ) {
                    return officialMedia(row.optString("streamH5"), channel)
                }
            }
            throw RuntimeException("德阳客户端没有本频道直播")
        }

        private fun panzhihuaRequest(
            config: JSONObject,
            channel: SichuanChannel,
            now: Long,
            extra: Map<String, String> = mapOf("type" to "1"),
        ): String {
            val siteId = channel.siteId.orEmpty()
            val apiSign = config.optString("apiSign")
            if (config.optString("id") != siteId ||
                config.optString("domain") != "https://www.pzhxinwen.cn" ||
                !Regex("^[a-zA-Z0-9]{16,128}$").matches(apiSign)
            ) {
                throw RuntimeException("攀枝花客户端公共配置异常")
            }
            val params = LinkedHashMap<String, String>(extra)
            params["siteId"] = siteId
            params["appId"] = ""
            params["userId"] = ""
            params["currentTimeMillis"] = now.toString()
            params["signature"] = HttpUtil.md5Hex((params.values + apiSign).sorted().joinToString(""))
            return params.entries.joinToString("&") { (k, v) ->
                "${HttpUtil.encodeURIComponent(k)}=${HttpUtil.encodeURIComponent(v)}"
            }
        }

        private fun panzhihuaUrl(payload: Any, channel: SichuanChannel): String {
            val obj = payload as? JSONObject ?: throw RuntimeException("攀枝花客户端没有本频道直播")
            if (obj.optString("status") != "200") throw RuntimeException("攀枝花客户端没有本频道直播")
            val rows = obj.optJSONArray("list") ?: throw RuntimeException("攀枝花客户端没有本频道直播")
            for (i in 0 until rows.length()) {
                val row = rows.optJSONObject(i) ?: continue
                if (row.optString("id") == channel.contentId &&
                    row.optString("siteId") == channel.siteId &&
                    row.optInt("type") == 1 && row.optInt("status") == 1 &&
                    row.optInt("checkedStatus") == 1
                ) {
                    return officialMedia(row.optString("url"), channel)
                }
            }
            throw RuntimeException("攀枝花客户端没有本频道直播")
        }

        private fun abaUrl(payload: Any, channel: SichuanChannel): String {
            val obj = payload as? JSONObject ?: throw RuntimeException("阿坝官方目录异常")
            if (obj.optInt("code") != 0) throw RuntimeException("阿坝官方目录异常")
            val components = obj.optJSONArray("data") ?: throw RuntimeException("阿坝官方目录异常")
            for (i in 0 until components.length()) {
                val component = components.optJSONObject(i) ?: continue
                if (component.optString("componentCode") != "component_tv_radio_live") continue
                val groups = component.optJSONObject("propValue")?.optJSONArray("children") ?: continue
                for (j in 0 until groups.length()) {
                    val rows = groups.optJSONObject(j)?.optJSONArray("dataList") ?: continue
                    for (k in 0 until rows.length()) {
                        val row = rows.optJSONObject(k) ?: continue
                        if (row.optString("jumpId") == channel.contentId &&
                            row.optInt("jumpContentType") == 36 &&
                            !row.optString("liveStream").isNullOrBlank()
                        ) {
                            return officialMedia(row.optString("liveStream"), channel)
                        }
                    }
                }
            }
            throw RuntimeException("阿坝官方目录没有本频道")
        }

        /** 官网公开配置 + 官网签名流程；不保存密钥或签名 */
        private fun signAbaUrl(raw: String, payload: Any, channel: SichuanChannel, now: Long = System.currentTimeMillis()): String {
            val url = URL(officialMedia(raw, channel, true))
            val config = (payload as? JSONObject)?.takeIf { it.optInt("code") == 0 }?.optJSONObject("data")
                ?: throw RuntimeException("阿坝官网签名配置异常")
            val host = listOf(config.optString("antiTheftChainAddressHD"), config.optString("antiTheftChainAddress"))
                .firstOrNull { it.isNotBlank() }.orEmpty()
            val expected = try {
                URL(host)
            } catch (e: Exception) {
                throw RuntimeException("阿坝官网签名配置异常")
            }
            val encoded = config.optString("antiTheftChainKey")
            if (expected.host != url.host || encoded.isEmpty() ||
                !Regex("^[A-Za-z0-9+/]+=*$").matches(encoded)
            ) {
                throw RuntimeException("阿坝官网签名配置与媒体不符")
            }
            val key = String(HttpUtil.b64Decode(encoded), Charsets.UTF_8)
            if (key.isEmpty() || key.length > 256) throw RuntimeException("阿坝官网签名配置异常")
            val time = ((now + 60000L) / 1000L).toString()
            val query = HttpUtil.encodeURIComponent(HttpUtil.md5Hex(key + url.path + time))
            val base = "${url.protocol}://${url.host}${url.path}"
            val existing = url.query.orEmpty().split('&').filter {
                it.isNotEmpty() && !it.startsWith("wsSecret=") && !it.startsWith("wsTime=")
            }
            return "$base?${(existing + listOf("wsSecret=$query", "wsTime=$time")).joinToString("&")}"
        }

        private fun parseJson(text: String): Any =
            try {
                JSONTokener(text).nextValue()
            } catch (e: Exception) {
                throw RuntimeException("官方接口返回无效 JSON")
            }

        private fun encodeB64Url(s: String): String =
            HttpUtil.b64UrlEncode(s.toByteArray(Charsets.UTF_8))

        private fun decodeB64Url(s: String): String =
            String(HttpUtil.b64UrlDecode(s), Charsets.UTF_8)

        private fun segUrl(base: String, absolute: String, vodId: String): String =
            "$base/api/sichuan-cities/seg?u=${HttpUtil.encodeURIComponent(absolute)}&vodId=$vodId" +
                "&b=${encodeB64Url(base)}"

        /** 统一 HTTP 读取，手动跟随最多 3 次重定向，保留请求头与 body */
        private fun readOfficial(
            url: String,
            method: String = "GET",
            headers: Map<String, String> = emptyMap(),
            body: String? = null,
            timeoutMs: Int = 10000,
            redirects: Int = 0,
            maxBytes: Int = MAX_TEXT_BYTES,
            channel: SichuanChannel? = null,
        ): HttpUtil.Response {
            val fullHeaders = mapOf("User-Agent" to "Mozilla/5.0", "Accept" to "*/*") + headers
            val res = HttpUtil.request(
                url, method, fullHeaders, body?.toByteArray(Charsets.UTF_8), timeoutMs, false,
            )
            if (res.status in listOf(301, 302, 303, 307, 308) && redirects < 3) {
                val location = res.header("Location") ?: throw RuntimeException("官方响应过大或缺少重定向地址")
                val next = HttpUtil.resolveUrl(url, location)
                val validated = if (channel != null) {
                    officialMedia(next, channel, true)
                } else {
                    val u = try {
                        URL(next)
                    } catch (e: Exception) {
                        throw RuntimeException("官方重定向地址无效")
                    }
                    if (u.protocol != "https" || !u.userInfo.isNullOrEmpty()) {
                        throw RuntimeException("官方重定向地址无效")
                    }
                    next
                }
                return readOfficial(
                    validated,
                    if (res.status == 303) "GET" else method,
                    headers, body, timeoutMs, redirects + 1, maxBytes, channel,
                )
            }
            if (res.body.size > maxBytes) throw RuntimeException("官方响应过大")
            return res
        }
    }

    override val module: String = "sichuan-cities"

    private data class ReadCache(val text: String? = null, val exp: Long = 0L)
    private data class DispatchCache(val url: String? = null, val exp: Long = 0L)
    private val readCache = ConcurrentHashMap<String, ReadCache>()
    private val readLocks = ConcurrentHashMap<String, Any>()
    private val dispatchCache = ConcurrentHashMap<String, DispatchCache>()
    private val dispatchLocks = ConcurrentHashMap<String, Any>()
    private val cloudConfigs = ConcurrentHashMap<String, Any>()
    private val segmentCache = ConcurrentHashMap<String, Pair<ByteArray, Long>>()

    private fun read(url: String, options: RequestOptions = RequestOptions()): String {
        val key = "$url|${options.method}|${options.body.orEmpty()}|${options.tenant}"
        val now = System.currentTimeMillis()
        readCache[key]?.takeIf { it.text != null && it.exp > now }?.let { return it.text!! }
        return synchronized(readLocks.computeIfAbsent(key) { Any() }) {
            val current = readCache[key]
            if (current != null && current.text != null && current.exp > System.currentTimeMillis()) {
                current.text!!
            } else {
                val res = readOfficial(
                    url, options.method, options.headers, options.body, options.timeoutMs,
                    maxBytes = options.maxBytes,
                )
                if (res.status !in 200..299) throw RuntimeException("官方入口 HTTP ${res.status}")
                val text = res.text()
                readCache[key] = ReadCache(text, System.currentTimeMillis() + 30_000L)
                text
            }
        }
    }

    private data class RequestOptions(
        val method: String = "GET",
        val headers: Map<String, String> = emptyMap(),
        val body: String? = null,
        val timeoutMs: Int = 10000,
        val maxBytes: Int = MAX_TEXT_BYTES,
        val tenant: String = "",
    )

    private fun dispatch(raw: String, channel: SichuanChannel, options: RequestOptions): String {
        val now = System.currentTimeMillis()
        dispatchCache[channel.id]?.takeIf { it.url != null && it.exp > now }?.let {
            dispatchCache[channel.id] = DispatchCache(it.url, now + 10 * 60_000L)
            return it.url!!
        }
        return synchronized(dispatchLocks.computeIfAbsent(channel.id) { Any() }) {
            val current = dispatchCache[channel.id]
            val t = System.currentTimeMillis()
            if (current != null && current.url != null && current.exp > t) {
                dispatchCache[channel.id] = DispatchCache(current.url, t + 10 * 60_000L)
                current.url!!
            } else {
                val res = readOfficial(
                    raw, options.method, mediaHeaders(raw, channel) + options.headers,
                    options.body, options.timeoutMs, maxBytes = options.maxBytes, channel = channel,
                )
                if (res.status !in 200..299) throw RuntimeException("官方入口 HTTP ${res.status}")
                val lines = res.text().split(Regex("\r?\n")).map { it.trim() }
                val index = lines.indexOfFirst { it.startsWith("#EXT-X-STREAM-INF:") }
                val next = if (index >= 0) lines.drop(index + 1).firstOrNull { it.isNotEmpty() && !it.startsWith("#") }.orEmpty() else ""
                val url = if (next.isNotEmpty()) officialMedia(HttpUtil.resolveUrl(raw, next), channel, true) else raw
                dispatchCache[channel.id] = DispatchCache(url, System.currentTimeMillis() + 10 * 60_000L)
                url
            }
        }
    }

    private fun resolve(channel: SichuanChannel): Pair<String, String?> {
        val headersOf = { tenant: String -> mapOf("tenant" to tenant, "Content-Type" to "application/json") }
        var url: String
        var cloudConfig: Any? = null
        when (channel.kind) {
            "html" -> url = playUrlFromHtml(read(channel.page), channel)
            "nmip" -> {
                val endpoint = HttpUtil.resolveUrl(channel.page, "/cms/home/content?id=${channel.contentId}")
                url = nmipUrl(parseJson(read(endpoint)), channel)
            }
            "bazhong" -> url = bazhongUrl(parseJson(read(BAZHONG_CATALOG)), channel)
            "dfsx" -> {
                val fields = dfsxContent(parseJson(read("${channel.apiBase}/v2/contents/${channel.contentId}")), channel)
                url = if (channel.sourceField == "link") {
                    officialMedia(fields.optString("link_url"), channel)
                } else {
                    dfsxComponent(
                        parseJson(
                            read(
                                "${channel.apiBase}/components",
                                RequestOptions(
                                    "POST", mapOf("Content-Type" to "application/json"),
                                    """{"lives":[${channel.liveId}]}""",
                                ),
                            ),
                        ),
                        channel,
                    )
                }
            }
            "deyang" -> url = deyangUrl(parseJson(read("https://api.deyangnews.cn/cms-api/broadcast/list?mark=tv")), channel)
            "panzhihua" -> {
                val config = parseJson(read("https://www.pzhxinwen.cn/json/config/site.sitejson")) as JSONObject
                val form = panzhihuaRequest(config, channel, (System.currentTimeMillis() / 30000L) * 30000L)
                val payload = parseJson(
                    read(
                        "https://www.pzhxinwen.cn/rftapi/api/rft/getLiveList",
                        RequestOptions(
                            "POST",
                            mapOf(
                                "Content-Type" to "application/x-www-form-urlencoded",
                                "X-Requested-With" to "XMLHttpRequest",
                            ),
                            form,
                        ),
                    ),
                )
                url = panzhihuaUrl(payload, channel)
            }
            "ziyang" -> url = ziyangUrl(
                parseJson(read("https://appmgr.zyrb.com.cn/tvradio/Tvfront/getTvInfo?tv_id=${channel.contentId}")),
                channel,
            )
            "cloud" -> {
                val headers = headersOf(channel.tenant.orEmpty())
                val catalog = parseJson(
                    read(
                        "${CLOUD_API}layout/client/nodeClient/node",
                        RequestOptions("POST", headers, """{"nodeId":"${channel.nodeId}"}"""),
                    ),
                )
                url = abaUrl(catalog, channel)
                if (channel.signed) {
                    cloudConfig = parseJson(
                        read("${CLOUD_API}content/client/unifiedConfiguration/getUnifiedConfiguration", RequestOptions(headers = headers)),
                    )
                    url = signAbaUrl(url, cloudConfig, channel)
                }
            }
            "neijiang" -> {
                val html = read(channel.page)
                val live = Regex("<input\\b[^>]*id=\"live_id\"[^>]*value=\"([^\"]+)\"", RegexOption.IGNORE_CASE)
                    .find(html)?.groupValues?.get(1).orEmpty()
                val type = Regex("<input\\b[^>]*id=\"live_type\"[^>]*value=\"(\\d+)\"", RegexOption.IGNORE_CASE)
                    .find(html)?.groupValues?.get(1).orEmpty()
                val liveUrl = officialMedia(live, channel)
                if (type != "107") throw RuntimeException("内江官网播放器类型已变化")
                val endpoint = URL(HttpUtil.resolveUrl(channel.page, "/web/video_ajax.php"))
                val query = mapOf("live_id" to liveUrl, "live_type" to type, "aid" to "972")
                    .entries.joinToString("&") { (k, v) -> "${HttpUtil.encodeURIComponent(k)}=${HttpUtil.encodeURIComponent(v)}" }
                val payload = parseJson(read("${endpoint.protocol}://${endpoint.host}${endpoint.path}?$query"))
                if (payload !is JSONObject || payload.optInt("ret") != 1 || payload.optInt("flag") != 1) {
                    throw RuntimeException("内江官方接口没有直播地址")
                }
                url = officialMedia(payload.optString("content"), channel)
            }
            "aba" -> {
                val headers = headersOf(ABA_TENANT)
                val catalog = parseJson(
                    read(
                        "${CLOUD_API}layout/client/nodeClient/node",
                        RequestOptions("POST", headers, """{"nodeId":"$ABA_NODE"}"""),
                    ),
                )
                cloudConfig = parseJson(
                    read("${CLOUD_API}content/client/unifiedConfiguration/getUnifiedConfiguration", RequestOptions(headers = headers)),
                )
                url = signAbaUrl(abaUrl(catalog, channel), cloudConfig, channel)
            }
            else -> throw RuntimeException("未知的官方入口类型")
        }
        if (cloudConfig != null) cloudConfigs[channel.id] = cloudConfig

        var manifestText: String? = null
        if (channel.id == "mytv1" || channel.kind == "aba" || channel.dispatch) {
            val entryUrl = url
            for (attempt in 0 until 2) {
                url = dispatch(entryUrl, channel, RequestOptions())
                val res = readOfficial(url, headers = mediaHeaders(url, channel), channel = channel)
                if (res.status in 200..299 && res.text().trimStart().startsWith("#EXTM3U")) {
                    manifestText = res.text()
                    break
                }
                if (attempt != 0 || res.status !in listOf(401, 403, 404, 410)) {
                    if (res.status !in 200..299) throw RuntimeException("官方入口 HTTP ${res.status}")
                    throw RuntimeException("官方 CDN 未返回 HLS 清单")
                }
                dispatchCache.remove(channel.id)
            }
        }
        return url to manifestText
    }

    private fun getBaseUrl(baseUrl: String): String = baseUrl.trimEnd('/')

    private fun assetUrl(raw: String, channel: SichuanChannel): String {
        val value = officialMedia(raw, channel, true)
        val config = cloudConfigs[channel.id]
        if (config != null) {
            val u = URL(value)
            val expected = URL(channel.media)
            if (u.host == expected.host && u.path.lowercase().endsWith(".m3u8")) {
                return signAbaUrl(value, config, channel)
            }
        }
        return value
    }

    private fun rewritePlaylist(text: String, baseUrl: String, base: String, channel: SichuanChannel): String {
        return text.split(Regex("\r?\n")).joinToString("\n") { line ->
            val t = line.trim()
            if (t.isEmpty()) return@joinToString line
            if (t.startsWith("#")) {
                line.replace(Regex("URI=\"([^\"]+)\"")) { m ->
                    val uri = m.groupValues[1]
                    if (uri.startsWith("data:", ignoreCase = true)) return@replace m.value
                    try {
                        val abs = assetUrl(HttpUtil.resolveUrl(baseUrl, uri), channel)
                        "URI=\"${segUrl(base, abs, channel.id)}\""
                    } catch (e: Exception) {
                        m.value
                    }
                }
            } else {
                try {
                    val abs = assetUrl(HttpUtil.resolveUrl(baseUrl, t), channel)
                    segUrl(base, abs, channel.id)
                } catch (e: Exception) {
                    line
                }
            }
        }
    }

    override fun getPlaylist(baseUrl: String, params: Map<String, String>): PlaylistResult {
        val channel = CHANNEL_BY_ID[params["vodId"].orEmpty()] ?: throw ApiError(403, "四川市州频道不存在")
        return try {
            val resolved = resolve(channel)
            val url = resolved.first
            val text = resolved.second ?: run {
                val res = readOfficial(url, headers = mediaHeaders(url, channel), channel = channel)
                if (res.status !in 200..299) throw RuntimeException("官方入口 HTTP ${res.status}")
                res.text()
            }
            if (!text.trimStart().startsWith("#EXTM3U") ||
                (!text.contains("#EXTINF:") && !text.contains("#EXT-X-STREAM-INF:"))
            ) {
                throw RuntimeException("官方没有返回直播媒体清单")
            }
            PlaylistResult.M3u8(rewritePlaylist(text, url, getBaseUrl(baseUrl), channel))
        } catch (e: Exception) {
            val message = if (Regex("https?://").containsMatchIn(e.message.orEmpty())) "官方服务暂不可用" else e.message
            throw RuntimeException("${channel.name}取流失败：$message")
        }
    }

    override fun getSegment(params: Map<String, String>, range: String?): SegmentResult {
        val encoded = params["u"] ?: throw ApiError(403, "missing url")
        val channel = CHANNEL_BY_ID[params["vodId"].orEmpty()] ?: throw ApiError(403, "四川市州频道不存在")
        val url = assetUrl(encoded, channel)
        val isManifest = URL(url).path.lowercase().endsWith(".m3u8")
        if (!isManifest) {
            val now = System.currentTimeMillis()
            segmentCache[url]?.let { if (it.second > now) return SegmentResult(200, it.first) }
        }
        val res = readOfficial(
            url,
            headers = mediaHeaders(url, channel),
            maxBytes = if (isManifest) MAX_TEXT_BYTES else MAX_SEGMENT_BYTES,
            channel = channel,
        )
        if (res.status !in 200..299) throw RuntimeException("官方入口 HTTP ${res.status}")
        val body = res.body
        if (isManifest) {
            val text = String(body, Charsets.UTF_8)
            if (!text.trimStart().startsWith("#EXTM3U")) {
                throw RuntimeException("官方没有返回直播媒体清单")
            }
            val base = params["b"]?.let {
                try {
                    decodeB64Url(it)
                } catch (e: Exception) {
                    ""
                }
            }.orEmpty()
            val rewritten = if (base.isNotEmpty()) rewritePlaylist(text, url, base, channel) else text
            return SegmentResult(
                200,
                rewritten.toByteArray(Charsets.UTF_8),
                contentType = "application/vnd.apple.mpegurl; charset=utf-8",
            )
        }
        segmentCache[url] = body to (System.currentTimeMillis() + SEGMENT_CACHE_TTL_MS)
        if (segmentCache.size > SEGMENT_CACHE_MAX) {
            val now = System.currentTimeMillis()
            val it = segmentCache.entries.iterator()
            while (it.hasNext()) {
                if (it.next().value.second <= now) it.remove()
            }
            while (segmentCache.size > SEGMENT_CACHE_MAX) {
                val oldest = segmentCache.entries.iterator()
                if (!oldest.hasNext()) break
                oldest.next()
                oldest.remove()
            }
        }
        return SegmentResult(200, body)
    }
}
