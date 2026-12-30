package com.clearotttv.tv.provider

import org.json.JSONObject
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/**
 * 省会/副省级城市市台网页直播聚合（广州、杭州、南昌、西安、石家庄、宁波），
 * 对应 NestJS src/citytv/citytv.service.ts。青岛已由 QtvProvider 独立接入。
 */
class CitytvProvider(override val module: String) : TvProvider {

    data class CityChannel(
        val city: String,
        val key: String,
        val name: String,
        val region: String,
        val kind: ChannelKind? = null,
        val resolve: String,
        val pageUrl: String? = null,
        val pattern: String? = null,
        val templateUrl: String? = null,
        val apiUrl: String? = null,
        val apiMethod: String = "GET",
        val apiBody: String? = null,
        val apiStreamUrl: String? = null,
        val apiPick: String? = null,
        val apiKeyField: String = "code",
        val referer: String? = null,
        val apiHeaders: Map<String, String> = emptyMap(),
    )

    companion object {
        private const val NB_CDN_ENCRYPT =
            "d058c6c09b8cec3e4c8391557ac977714a35da41c4cfd40c75d6b4fdb37750b4b2c0a29627ba300d6774ac3a8586418c89219948abbfe44bdc750f371080d2cef6258eea31c936cb6664e53190f84d38169d42acba78a6c97785a7bea04b8b0617ceee30edf6d8d1f63b6385efe4dc1ea8fd73bd274f269c790b98884292f92119a270ecf9246efa53cde5f15919714026a4b666678f537150f8bd5e29314b2c9c6353028136a5e729e705897efabb28c306b028c9b9df2e0d3afb3d164d4b495832fd03ea833391ebac381dd3e62005e5915eaacfbaa8b91ed772dadd365ec8c09943540c03f76f5f870229edb8eb7fced4044b3e155f04e42a1342e84866cecc52f28bc3988e652f90baea4952e6f991d03e2941485974c000850d1cd89fbbefec1f12ea2ea276abd4c4a600d0c07086f9d05f63e91b3990ca62fa1c6e82a7"
        private const val NB_BODY =
            "{\"url\":\"{stream}\",\"playType\":\"live\",\"type\":\"cdn\",\"cdnEncrypt\":\"$NB_CDN_ENCRYPT\",\"cdnIndex\":0}"
        private val NB_SIGN = mapOf(
            "apiUrl" to "https://em.chinamcloud.com/player/encryptUrl",
            "apiMethod" to "POST",
            "apiStreamUrl" to "https://liveplay8.nbtv.cn/live/{k}.m3u8",
            "apiBody" to NB_BODY,
            "apiPick" to "url",
            "referer" to "https://web.ncmc.nbtv.cn/",
        )
        private val SJZ_LIST = mapOf(
            "apiUrl" to "https://sjz.sjzntv.cn/rftapi/api/rft/getLiveList?type=1&currentTimeMillis={ts}&siteId=d2ba6d8eea06419386b90b8968e16c62&appId=pc-8197adce-ae27-4df7-81bc-5ce15e7acf1e",
            "apiPick" to "list",
            "apiKeyField" to "code",
            "referer" to "https://www.sjzntv.cn/",
        )
        private val SJZ_API_HEADERS = mapOf("X-Requested-With" to "XMLHttpRequest")

        private fun nbFmPage(fm: String) = CityChannel(
            city = "nb", key = fm.lowercase(), name = "宁波$fm", region = "浙江", kind = ChannelKind.RADIO,
            resolve = "page",
            pageUrl = "https://web.ncmc.nbtv.cn/cms/nbdst/gbds/folder8458/$fm/index.shtml",
            pattern = "(?<=options\\.url=\")[^\"]+",
            referer = "https://web.ncmc.nbtv.cn/",
        )

        val CHANNELS: List<CityChannel> = listOf(
            CityChannel("gz", "zonghes", "广州综合", "广东", resolve = "page",
                pageUrl = "https://www.gztv.com/channel",
                pattern = "https?://tencentplaywebsite\\.gztv\\.com/live/zonghes\\.m3u8\\?[^\"'\\s<>]+"),
            CityChannel("gz", "xinwen", "广州新闻", "广东", resolve = "page",
                pageUrl = "https://www.gztv.com/channel",
                pattern = "https?://tencentplaywebsite\\.gztv\\.com/live/xinwen\\.m3u8\\?[^\"'\\s<>]+"),
            CityChannel("gz", "nanguodushi", "广州南国都市4K", "广东", resolve = "page",
                pageUrl = "https://www.gztv.com/channel",
                pattern = "https?://tencentplaywebsite\\.gztv\\.com/live/nanguodushi\\.m3u8\\?[^\"'\\s<>]+"),
            CityChannel("hz", "hztv1", "杭州综合", "浙江", resolve = "page",
                pageUrl = "https://mapi.hoolo.tv/api/v1/channel_detail.php?channel_id=16",
                pattern = "https?://live\\.hoolo\\.tv/hztv1/hd/live\\.m3u8\\?[^\"'\\s<>]+",
                referer = "https://tv.hoolo.tv/"),
            CityChannel("nc", "nctv1", "南昌新闻综合", "江西", resolve = "page",
                pageUrl = "https://www.nctv.net.cn/live?channel=1",
                pattern = "https?://live\\.nctv\\.net\\.cn/live/nctv1\\.m3u8\\?[^\"'\\s<>]+"),
            CityChannel("nc", "nctv2", "南昌文旅", "江西", resolve = "page",
                pageUrl = "https://www.nctv.net.cn/live?channel=1",
                pattern = "https?://live\\.nctv\\.net\\.cn/live/nctv2\\.m3u8\\?[^\"'\\s<>]+"),
            CityChannel("nc", "fm917", "南昌新闻91.7", "江西", ChannelKind.RADIO, resolve = "page",
                pageUrl = "https://www.nctv.net.cn/live?channel=1",
                pattern = "https?://live\\.nctv\\.net\\.cn/live/fm917\\.m3u8\\?[^\"'\\s<>]+"),
            CityChannel("nc", "fm951", "南昌交通95.1", "江西", ChannelKind.RADIO, resolve = "page",
                pageUrl = "https://www.nctv.net.cn/live?channel=1",
                pattern = "https?://live\\.nctv\\.net\\.cn/live/fm951\\.m3u8\\?[^\"'\\s<>]+"),
            CityChannel("xa", "7", "西安新闻综合", "陕西", resolve = "static",
                templateUrl = "https://stream.xiancity.cn/live/{k}/index.m3u8",
                referer = "https://v.xiancity.cn/"),
            CityChannel("sjz", "xwzh", "石家庄新闻综合", "河北", resolve = "api",
                apiUrl = SJZ_LIST["apiUrl"], apiPick = "list", apiKeyField = "code",
                referer = SJZ_LIST["referer"], apiHeaders = SJZ_API_HEADERS),
            CityChannel("sjz", "csfw", "石家庄城市服务", "河北", resolve = "api",
                apiUrl = SJZ_LIST["apiUrl"], apiPick = "list", apiKeyField = "code",
                referer = SJZ_LIST["referer"], apiHeaders = SJZ_API_HEADERS),
            CityChannel("sjz", "whyl", "石家庄文化娱乐", "河北", resolve = "api",
                apiUrl = SJZ_LIST["apiUrl"], apiPick = "list", apiKeyField = "code",
                referer = SJZ_LIST["referer"], apiHeaders = SJZ_API_HEADERS),
            CityChannel("nb", "nbtv1_md", "宁波NBTV1新闻综合", "浙江", resolve = "api",
                apiUrl = NB_SIGN["apiUrl"], apiMethod = "POST",
                apiStreamUrl = NB_SIGN["apiStreamUrl"], apiBody = NB_BODY,
                apiPick = "url", referer = NB_SIGN["referer"]),
            CityChannel("nb", "nbtv2_md", "宁波NBTV2", "浙江", resolve = "api",
                apiUrl = NB_SIGN["apiUrl"], apiMethod = "POST",
                apiStreamUrl = NB_SIGN["apiStreamUrl"], apiBody = NB_BODY,
                apiPick = "url", referer = NB_SIGN["referer"]),
            CityChannel("nb", "nbtv3_md", "宁波NBTV3", "浙江", resolve = "api",
                apiUrl = NB_SIGN["apiUrl"], apiMethod = "POST",
                apiStreamUrl = NB_SIGN["apiStreamUrl"], apiBody = NB_BODY,
                apiPick = "url", referer = NB_SIGN["referer"]),
            CityChannel("nb", "nbtv4_md", "宁波NBTV4", "浙江", resolve = "api",
                apiUrl = NB_SIGN["apiUrl"], apiMethod = "POST",
                apiStreamUrl = NB_SIGN["apiStreamUrl"], apiBody = NB_BODY,
                apiPick = "url", referer = NB_SIGN["referer"]),
            nbFmPage("FM920"), nbFmPage("FM939"), nbFmPage("FM986"), nbFmPage("FM1029"),
        )

        val TV_CHANNELS: List<TvChannel> = CHANNELS.map {
            TvChannel(it.city, it.key, it.name, "省会市台", it.kind, it.region)
        }

        private val BY_ID: Map<String, CityChannel> = CHANNELS.associateBy { "${it.city}.${it.key}" }
        private val PRIVATE_IP = Regex("^172\\.(1[6-9]|2\\d|3[01])\\.")

        private fun validateUrl(raw: String): String {
            val u = try {
                URL(raw.trim())
            } catch (e: Exception) {
                throw ApiError(403, "城市台返回了无效媒体地址")
            }
            val host = u.host.lowercase()
            if ((u.protocol != "https" && u.protocol != "http") ||
                !u.userInfo.isNullOrEmpty() ||
                host.isEmpty() ||
                host == "localhost" ||
                host.endsWith(".local") ||
                host.matches(Regex("^\\d+\\.\\d+\\.\\d+\\.\\d+$")) ||
                host.startsWith("10.") ||
                host.startsWith("192.168.") ||
                PRIVATE_IP.matches(host)
            ) {
                throw ApiError(403, "城市台返回了非官方媒体地址")
            }
            return u.toString()
        }

        private fun refererForUrl(url: String): String? = when {
            url.contains("gztv.com") -> "https://www.gztv.com/channel"
            url.contains("hoolo.tv") -> "https://tv.hoolo.tv/"
            url.contains("nctv.net.cn") -> "https://www.nctv.net.cn/live?channel=1"
            url.contains("xiancity.cn") -> "https://v.xiancity.cn/"
            url.contains("sjzntv.cn") -> "https://www.sjzntv.cn/"
            url.contains("nbtv.cn") || url.contains("chinamcloud.com") -> "https://web.ncmc.nbtv.cn/"
            else -> null
        }
    }

    private val proxy = HlsProxy(
        module,
        { validateUrl(it) },
        upstreamHeaders = { refererForUrl(it)?.let { mapOf("Referer" to it) } ?: emptyMap() },
    )
    private val pageCache = ConcurrentHashMap<String, Pair<String, Long>>()

    private fun fetchText(
        url: String,
        headers: Map<String, String>,
        method: String = "GET",
        body: String? = null,
    ): String {
        val hs = mapOf("User-Agent" to HlsProxy.BROWSER_UA, "Accept" to "*/*") + headers
        val res = HttpUtil.request(url, method, hs, body?.toByteArray(Charsets.UTF_8), 15000, false)
        if (res.status !in 200..399) throw RuntimeException("城市台上游 HTTP ${res.status}")
        return res.text()
    }

    private fun resolveUpstream(ch: CityChannel): String {
        if (ch.resolve == "static") return ch.templateUrl.orEmpty().replace("{k}", ch.key)
        if (ch.resolve == "api") return resolveApi(ch)
        val pageUrl = ch.pageUrl ?: throw RuntimeException("城市台缺少页面地址")
        val now = System.currentTimeMillis()
        val cached = pageCache[pageUrl]
        val html = if (cached != null && cached.second > now) {
            cached.first
        } else {
            val text = fetchText(pageUrl, mapOf("Referer" to (ch.referer ?: pageUrl)))
                .replace("\\u002F", "/").replace("\\/", "/")
            pageCache[pageUrl] = text to (System.currentTimeMillis() + 15000L)
            text
        }
        val re = Regex(ch.pattern ?: throw RuntimeException("城市台缺少解析正则"), RegexOption.IGNORE_CASE)
        return re.find(html)?.value?.replace("&amp;", "&")
            ?: throw RuntimeException("城市台页面未解析到直播地址")
    }

    private fun resolveApi(ch: CityChannel): String {
        val stream = ch.apiStreamUrl.orEmpty().replace("{k}", ch.key)
        val apiUrl = ch.apiUrl.orEmpty().replace("{ts}", System.currentTimeMillis().toString())
        val headers = ch.apiHeaders.toMutableMap()
        ch.referer?.let { headers["Referer"] = it }
        val body = if (ch.apiMethod == "POST") ch.apiBody.orEmpty().replace("{stream}", stream) else null
        val text = fetchText(apiUrl, headers, ch.apiMethod, body)
        val json = try {
            JSONObject(text)
        } catch (e: Exception) {
            throw RuntimeException("城市台接口返回非 JSON")
        }
        if (ch.apiPick == "list") {
            val list = json.optJSONArray("list")
            for (i in 0 until (list?.length() ?: 0)) {
                val item = list?.optJSONObject(i) ?: continue
                if (item.optString(ch.apiKeyField) == ch.key) {
                    val url = item.optString("url")
                    if (url.isNotEmpty()) return url
                }
            }
            throw RuntimeException("城市台接口未返回该频道地址")
        }
        val url = json.optString("url")
        if (url.isEmpty()) throw RuntimeException("城市台签名接口失败：${json.optString("desc", json.optString("code", "无地址"))}")
        return url
    }

    override fun getPlaylist(baseUrl: String, params: Map<String, String>): PlaylistResult {
        val vodId = params["vodId"].orEmpty()
        val ch = BY_ID["$module.$vodId"] ?: throw ApiError(403, "城市频道不存在")
        return proxy.getPlaylist(baseUrl, "$module.$vodId", resolve = { validateUrl(resolveUpstream(ch)) })
    }

    override fun getSegment(params: Map<String, String>, range: String?): SegmentResult =
        proxy.getSegment(params, range)
}
