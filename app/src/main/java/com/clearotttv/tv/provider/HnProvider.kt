package com.clearotttv.tv.provider

import org.json.JSONObject

/** 湖南广电，对应 NestJS src/hn/hn.service.ts */
class HnProvider : TvProvider {
    companion object {
        private val CHANNEL_IDS = linkedMapOf(
            "hngj" to Pair("229", "湖南国际"),
            "hnjs" to Pair("280", "湖南经视"),
            "hnds" to Pair("346", "湖南都市"),
            "hnaw" to Pair("261", "湖南爱晚"),
            "hnyl" to Pair("344", "湖南娱乐"),
            "hndy" to Pair("221", "湖南电影"),
            "hndsj" to Pair("484", "湖南电视剧"),
            "jyjs" to Pair("316", "金鹰纪实"),
            "jykt" to Pair("287", "金鹰卡通"),
            "klcd" to Pair("218", "快乐垂钓"),
            "csxw" to Pair("269", "长沙新闻"),
            "cszf" to Pair("254", "长沙政法"),
            "klg" to Pair("267", "快乐购"),
        )

        val CHANNELS = CHANNEL_IDS.map { (vodId, v) ->
            TvChannel("hn", vodId, v.second, "湖南广电")
        }
    }

    override val module: String = "hn"

    override fun getPlaylist(baseUrl: String, params: Map<String, String>): PlaylistResult {
        var channelId = params["channelId"]?.takeIf { it.isNotEmpty() }
        if (channelId == null) {
            val vodId = params["vodId"]?.takeIf { CHANNEL_IDS.containsKey(it) } ?: "hnjs"
            channelId = CHANNEL_IDS.getValue(vodId).first
        }
        val url = "http://mpp.liveapi.mgtv.com/v1/epg/turnplay/getLivePlayUrlMPP" +
            "?buss_id=2000001&channel_id=$channelId&definition=std&ticket=" +
            "&version=PCclient_5.0&platform=1"
        val res = HttpUtil.get(url, mapOf("User-Agent" to "HunanTV/4.0"))
        if (res.status !in 200..299) throw ApiError(403, "API not available")
        val playUrl = try {
            JSONObject(res.text()).optJSONObject("data")?.optString("url") ?: ""
        } catch (e: Exception) {
            ""
        }
        if (playUrl.isEmpty()) throw ApiError(403, "API not available")
        return PlaylistResult.Redirect(playUrl)
    }
}
