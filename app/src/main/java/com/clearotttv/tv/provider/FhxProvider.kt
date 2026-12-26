package com.clearotttv.tv.provider

import org.json.JSONObject

/**
 * 凤凰秀，对应 NestJS src/fhx/fhx.service.ts
 * 配置账号凭据后登录换取 token 并请求 FHD 清晰度，未配置或登录失败时降级为 HD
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

        private const val TOKEN_SUCCESS_TTL_MS = 30L * 24 * 60 * 60 * 1000
        private const val TOKEN_FAILURE_TTL_MS = 5L * 60 * 1000
        private const val USER_AGENT = "Mozilla/5.0 (iPhone; CPU iPhone OS 15_3 like Mac OS X) " +
            "AppleWebKit/605.1.15 (KHTML, like Gecko) CriOS/98.0.4758.85 " +
            "Mobile/15E148 Safari/604.1"

        private val tokenLock = Any()

        @Volatile
        private var accessToken = ""

        @Volatile
        private var tokenSignature = ""

        @Volatile
        private var tokenExpiresAt = 0L

        private fun resolveToken(credentials: FhxCredentials): String {
            if (!credentials.configured) {
                synchronized(tokenLock) {
                    accessToken = ""
                    tokenSignature = ""
                    tokenExpiresAt = 0L
                }
                return ""
            }
            val signature = "${credentials.user}\n${credentials.password}\n${credentials.ticket}"
            val now = System.currentTimeMillis()
            if (signature != tokenSignature || now > tokenExpiresAt) {
                synchronized(tokenLock) {
                    val current = System.currentTimeMillis()
                    if (signature != tokenSignature || current > tokenExpiresAt) {
                        val result = FhxAuth.login(credentials.user, credentials.password, credentials.ticket)
                        accessToken = result.token
                        tokenSignature = signature
                        tokenExpiresAt = current + if (result.token.isNotEmpty()) {
                            TOKEN_SUCCESS_TTL_MS
                        } else {
                            TOKEN_FAILURE_TTL_MS
                        }
                    }
                }
            }
            return accessToken
        }
    }

    override val module: String = "fhx"

    override fun getPlaylist(baseUrl: String, params: Map<String, String>): PlaylistResult {
        var liveId = params["channelId"]?.takeIf { it.isNotEmpty() }
        if (liveId == null) {
            val vodId = params["vodId"]?.takeIf { CHANNEL_IDS.containsKey(it) } ?: "fhzw"
            liveId = CHANNEL_IDS.getValue(vodId)
        }
        val token = resolveToken(CredentialStore.fhxCredentials())
        val definition = if (token.isNotEmpty()) "FHD" else "HD"
        val headers = LinkedHashMap<String, String>()
        headers["fengshows-client"] = "app(ios,5040718)"
        headers["User-Agent"] = USER_AGENT
        if (token.isNotEmpty()) headers["token"] = token
        val apiUrl = "https://m.fengshows.com/api/v3/hub/live/auth-url" +
            "?live_id=$liveId&live_qa=$definition"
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
