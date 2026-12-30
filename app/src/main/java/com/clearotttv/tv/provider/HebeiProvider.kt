package com.clearotttv.tv.provider

import java.net.URL

/** 河北广电「河北广播电视台」，对应 NestJS src/hebei/hebei.service.ts */
class HebeiProvider : TvProvider {

    companion object {
        val CHANNELS = listOf(
            TvChannel("hebei", "weishipindao", "河北卫视", "河北广电"),
            TvChannel("hebei", "jingjishenghuo", "河北经济生活", "河北广电"),
            TvChannel("hebei", "dushipindao", "河北都市", "河北广电"),
            TvChannel("hebei", "yingshijupindao", "河北文旅体育", "河北广电"),
            TvChannel("hebei", "shaoerkejiao", "河北少儿科教", "河北广电"),
            TvChannel("hebei", "nongminpindao", "河北三农", "河北广电"),
            TvChannel("hebei", "sanjiagouwu", "河北三佳购物", "河北广电"),
        )

        private const val MEDIA_ORIGIN = "https://tv.pull.hebtv.com"
        private const val SIGN_SALT = "g35ckd0e3wkl"
        private const val SIGN_TTL = 7200L
        private val PATH_RE = Regex("^/(jishi|zhibo)/[A-Za-z0-9_.-]+\\.(m3u8|ts)$")
        private val QUERY_KEYS = setOf("t", "k", "ctyun_app", "ctyun_stream", "ctyun_rate")
        private val MEDIA_HEADERS = mapOf("Referer" to "https://www.hebrts.cn/")
        private val LIVE_URIS = mapOf(
            "weishipindao" to "/jishi/weishipindao.m3u8",
            "jingjishenghuo" to "/jishi/jingjishenghuo.m3u8",
            "dushipindao" to "/jishi/dushipindao.m3u8",
            "yingshijupindao" to "/zhibo/yingshijupindao.m3u8",
            "shaoerkejiao" to "/jishi/shaoerkejiao.m3u8",
            "nongminpindao" to "/jishi/nongminpindao.m3u8",
            "sanjiagouwu" to "/zhibo/sanjiagouwu.m3u8",
        )

        fun validateUrl(raw: String): String {
            val u = try {
                URL(raw.trim())
            } catch (e: Exception) {
                throw ApiError(403, "河北广电返回了无效媒体地址")
            }
            if (u.protocol != "https" ||
                u.host.lowercase() != "tv.pull.hebtv.com" ||
                !u.userInfo.isNullOrEmpty() ||
                u.port != -1 ||
                u.ref != null ||
                !PATH_RE.matches(u.path)
            ) {
                throw ApiError(403, "河北广电返回了非官方媒体地址")
            }
            if (!u.query.isNullOrEmpty()) {
                for (pair in u.query.split('&')) {
                    val key = pair.substringBefore('=')
                    if (!QUERY_KEYS.contains(key)) throw ApiError(403, "河北广电返回了非官方媒体地址")
                }
            }
            return u.toString()
        }

        private fun signedUrl(vodId: String): String {
            val uri = LIVE_URIS[vodId] ?: throw ApiError(403, "河北频道不存在")
            val t = System.currentTimeMillis() / 1000L + SIGN_TTL
            val k = HttpUtil.md5Hex("$uri$SIGN_SALT$t")
            return validateUrl("$MEDIA_ORIGIN$uri?t=$t&k=$k")
        }
    }

    override val module: String = "hebei"

    private val proxy = HlsProxy(module, { validateUrl(it) }, upstreamHeaders = { MEDIA_HEADERS })

    override fun getPlaylist(baseUrl: String, params: Map<String, String>): PlaylistResult =
        proxy.getPlaylist(baseUrl, params["vodId"].orEmpty(), { signedUrl(params["vodId"].orEmpty()) })

    override fun getSegment(params: Map<String, String>, range: String?): SegmentResult =
        proxy.getSegment(params, range)
}
