package com.clearotttv.tv.provider

import org.json.JSONArray

/** 福建广电，对应 NestJS src/fjtv/fjtv.service.ts */
class FjtvProvider : TvProvider {
    companion object {
        private data class Ch(val key: String, val id: String, val name: String)

        private val SOURCE = listOf(
            Ch("zhpd", "665248990102917120", "综合频道"),
            Ch("setv", "665248966136664064", "东南卫视"),
            Ch("xwpd", "665248914378952704", "新闻频道"),
            Ch("dspd", "665248752898248704", "文旅·体育频道"),
            Ch("sepd", "665248553475870720", "少儿频道"),
            Ch("hxtv", "665248523855695872", "海峡卫视"),
        )

        val CHANNELS = SOURCE.map { TvChannel("fjtv", it.key, it.name, "福建广电") }

        private const val API_URL = "https://live.fjtv.net/m2o/channel/channel_info.php"
        private const val API_KEY = "877a9ba7a98f75b90a9d49f53f15a858"
        private const val API_SECRET_B64 = "NjhhMDRiODE3N2JkYzllNWUxNmE4OWU2Nzc3YTdiNjY="
        private const val API_VERSION = "1.0.0"
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/158.0.0.0 Safari/537.36"
        private val CDN_HEADERS = mapOf(
            "User-Agent" to UA,
            "Referer" to "https://live.fjtv.net/",
            "Accept" to "*/*",
        )
    }

    override val module: String = "fjtv"

    private fun resolveChannel(input: String?): Ch {
        if (input.isNullOrEmpty()) return SOURCE[0]
        val normalized = input.replace(".", "·")
        return SOURCE.find { it.key == input }
            ?: SOURCE.find { it.id == input }
            ?: SOURCE.find { it.name == input || it.name == normalized }
            ?: SOURCE[0]
    }

    private fun signHeaders(): Map<String, String> {
        val ts = System.currentTimeMillis() / 1000
        val sign = HttpUtil.md5Hex("$API_KEY&$API_SECRET_B64&$API_VERSION&$ts")
        return mapOf(
            "X-API-TIMESTAMP" to ts.toString(),
            "X-API-KEY" to API_KEY,
            "X-AUTH-TYPE" to "md5",
            "X-API-VERSION" to API_VERSION,
            "X-API-SIGNATURE" to sign,
        )
    }

    private fun getPlayUrl(channel: Ch): String {
        val url = "$API_URL?channel_id=${HttpUtil.urlEncode(channel.id)}"
        val headers = mapOf(
            "User-Agent" to UA,
            "Referer" to "https://live.fjtv.net/${channel.key}/",
            "Accept" to "application/json, text/javascript, */*; q=0.01",
            "X-Requested-With" to "XMLHttpRequest",
        ) + signHeaders()
        val res = HttpUtil.get(url, headers, 10000)
        if (res.status !in 200..299) throw RuntimeException("upstream channel info ${res.status}")
        val item = try {
            val arr = JSONArray(res.text())
            arr.optJSONObject(0)
        } catch (e: Exception) {
            throw RuntimeException("upstream channel info invalid")
        } ?: throw RuntimeException("upstream play url missing")
        val stream = item.optJSONArray("channel_stream")?.optJSONObject(0)
        val link = item.optString("m3u8").ifEmpty {
            val streamM3u8 = stream?.optString("m3u8") ?: ""
            if (streamM3u8.isNotEmpty()) streamM3u8 else (stream?.optString("url") ?: "")
        }
        if (link.isEmpty()) throw RuntimeException("upstream play url missing")
        return link.replace(Regex("^http://", RegexOption.IGNORE_CASE), "https://")
    }

    override fun getPlaylist(baseUrl: String, params: Map<String, String>): PlaylistResult {
        val channel = resolveChannel(params["channelId"]?.takeIf { it.isNotEmpty() } ?: params["vodId"])
        val playUrl = getPlayUrl(channel)
        val res = HttpUtil.get(playUrl, CDN_HEADERS, 10000)
        if (res.status !in 200..299) throw RuntimeException("upstream playlist ${res.status}")
        val text = res.text()
        if (!text.startsWith("#EXTM3U")) throw RuntimeException("upstream playlist invalid")
        val playlistUrl = res.finalUrl.ifEmpty { playUrl }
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
                        "URI=\"${HttpUtil.resolveUrl(playlistUrl, uri)}\""
                    }
                }
            } else {
                HttpUtil.resolveUrl(playlistUrl, t)
            }
        }
        return PlaylistResult.M3u8(out)
    }
}
