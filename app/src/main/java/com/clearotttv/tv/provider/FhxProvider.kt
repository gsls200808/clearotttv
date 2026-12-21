package com.clearotttv.tv.provider

import org.json.JSONObject

/**
 * 凤凰秀，对应 NestJS src/fhx/fhx.service.ts
 * 不移植账号登录部分：不携带 token 时使用 HD 清晰度
 */
class FhxProvider : TvProvider {
    companion object {
        val CHANNELS = listOf(
            TvChannel("fhx", "fhzx", "資訊台", "凤凰秀"),
            TvChannel("fhx", "fhzw", "中文台", "凤凰秀"),
            TvChannel("fhx", "fhhk", "香港台", "凤凰秀"),
        )

        private val CHANNEL_IDS = mapOf(
            "fhzx" to "7c96b084-60e1-40a9-89c5-682b994fb680",
            "fhzw" to "f7f48462-9b13-485b-8101-7b54716411ec",
            "fhhk" to "15e02d92-1698-416c-af2f-3e9a872b4d78",
        )
    }

    override val module: String = "fhx"

    override fun getPlaylist(baseUrl: String, params: Map<String, String>): PlaylistResult {
        var liveId = params["channelId"]?.takeIf { it.isNotEmpty() }
        if (liveId == null) {
            val vodId = params["vodId"]?.takeIf { CHANNEL_IDS.containsKey(it) } ?: "fhzw"
            liveId = CHANNEL_IDS.getValue(vodId)
        }
        val headers = mapOf(
            "fengshows-client" to "app(ios,5040718)",
            "User-Agent" to "Mozilla/5.0 (iPhone; CPU iPhone OS 15_3 like Mac OS X) " +
                "AppleWebKit/605.1.15 (KHTML, like Gecko) CriOS/98.0.4758.85 " +
                "Mobile/15E148 Safari/604.1",
        )
        val apiUrl = "https://m.fengshows.com/api/v3/hub/live/auth-url" +
            "?live_id=$liveId&live_qa=HD"
        val res = HttpUtil.get(apiUrl, headers)
        if (res.status !in 200..299) throw ApiError(403, "API not available")
        val liveUrl = try {
            val json = JSONObject(res.text())
            json.optJSONObject("data")?.optString("live_url") ?: ""
        } catch (e: Exception) {
            throw ApiError(403, "API not available")
        }
        if (liveUrl.isEmpty()) throw ApiError(403, "API not available")
        // 不跟随重定向，取 Location 作为最终播放地址
        val redirectRes = HttpUtil.request(
            liveUrl,
            method = "GET",
            headers = headers,
            timeoutMs = 12000,
            followRedirects = false,
        )
        if (redirectRes.status in 300..399) {
            val location = redirectRes.header("location")
            if (!location.isNullOrEmpty()) return PlaylistResult.Redirect(location)
        }
        throw ApiError(403, "API not available")
    }
}
