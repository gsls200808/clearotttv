package com.clearotttv.tv.provider

import org.json.JSONObject
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** 学习强国，对应 NestJS src/xuexi/xuexi.service.ts */
class XuexiProvider : TvProvider {
    companion object {
        // vodId, channelId, itemId, 显示名
        val SOURCE: List<List<String>> = listOf(
            listOf("bjws", "bjtv_merge_qhd", "3odo4sfdr1t9u", "北京卫视"),
            listOf("tjws", "tjtv_merge_qhd", "d8tlf4f3k4ak", "天津卫视"),
            listOf("hbws", "hebeitv_merge_qhd", "3ofsttbamaha1", "河北卫视"),
            listOf("sxiws", "shanxitv_merge_qhd", "cq6eung7toal", "山西卫视"),
            listOf("lnws", "lntv_merge_qhd", "bt9f1l4fpbbb", "辽宁卫视"),
            listOf("nmgws", "nmhtv_merge_qhd", "d0npce8k8cal", "内蒙古卫视"),
            listOf("nmmws", "nmmtv_merge_qhd", "d0npce8k8cal", "内蒙古蒙语卫视"),
            listOf("jlws", "jltv_merge_qhd", "c0n9tj09u8al", "吉林卫视"),
            listOf("hljws", "hljtv_merge_qhd", "dl4gcerdm2al", "黑龙江卫视"),
            listOf("dfws", "dftv_merge_qhd", "49qf9pj45kogp", "东方卫视"),
            listOf("jsws", "jstv_merge_qhd", "43ljd0nsbn1n5", "江苏卫视"),
            listOf("zjws", "zjtv_merge_qhd", "c5bh9mofncal", "浙江卫视"),
            listOf("ahws", "ahtv_merge_qhd", "cdc2721so0al", "安徽卫视"),
            listOf("snws", "dntv_merge_qhd", "ceg204uv1gal", "东南卫视"),
            listOf("jxws", "jxtv_merge_qhd", "blbsoc1akoal", "江西卫视"),
            listOf("sdws", "sdtv_merge_qhd", "dh4dcd4l2gal", "山东卫视"),
            listOf("henws", "henantv_merge_qhd", "c5tadq19j0ra", "河南卫视"),
            listOf("hubws", "hubeitv_merge_qhd", "3ihe1adqaajc7", "湖北卫视"),
            listOf("gdws", "gdtv_merge_qhd", "bl5v74db3gam", "广东卫视"),
            listOf("gxws", "gxtv_merge_qhd", "dbivul3cb0am", "广西卫视"),
            listOf("hainws", "lytv_merge_qhd", "btvdubrufcam", "海南卫视"),
            listOf("cqws", "cqtv_merge_qhd", "44ms00snt5fa0", "重庆卫视"),
            listOf("scws", "sctv_merge_qhd", "c057lc3nicam", "四川卫视"),
            listOf("gzws", "gztv_merge_qhd", "db9jeo426gam", "贵州卫视"),
            listOf("kbws", "kbtv_merge_qhd", "db9jeo426gam", "康巴卫视"),
            listOf("ynws", "yntv_merge_qhd", "cjlnk6gk7oam", "云南卫视"),
            listOf("xzws", "xztv_merge_qhd", "3kcnsp2bg511c", "西藏卫视"),
            listOf("xzzyws", "xzzytv_merge_qhd", "3kcnsp2bg511c", "西藏藏语卫视"),
            listOf("nxws", "nxtv_merge_qhd", "40djuqke60hgt", "宁夏卫视"),
            listOf("gsws", "gstv_merge_qhd", "doa7qms5qmam", "甘肃卫视"),
            listOf("qhws", "qhtv_merge_qhd", "bcu16dafpmam", "青海卫视"),
            listOf("qhadws", "qhadtv_merge_qhd", "bcu16dafpmam", "安多卫视"),
            listOf("szws", "sztv_merge_qhd", "40djuqke60hgt", "深圳卫视"),
            listOf("xjws", "xjtv_merge_qhd", "bh111v2c3qam", "新疆卫视"),
            listOf("btws", "bttv_merge_qhd", "clkc51f5j8an", "兵团卫视"),
            listOf("dwqws", "nftv_merge_qhd", "clkc51f5j8an", "大湾区卫视"),
            listOf("ybws", "ybtv_merge_qhd", "clkc51f5j8an", "延边卫视"),
            listOf("sdjy", "sdetv_merge_qhd", "dbjcdc76faal", "山东教育卫视"),
            listOf("cetv1", "cetv1_merge_qhd", "clkc51f5j8an", "CETV-1"),
            listOf("saxws", "shaanxitv_merge_qhd", "3quc8rq0ueo8j", "陕西卫视"),
            listOf("zgzs", "cnr1_merge_qhd", "bo8g2f84bkac", "中国之声"),
            listOf("jjzs", "cnr2_merge_qhd", "cd6vuu3imgac", "经济之声"),
            listOf("yyzs", "cnr3_merge_qhd", "ci037ehqa8ac", "音乐之声"),
            listOf("jdyy", "cnr4_merge_qhd", "bshql8plpqac", "经典音乐广播"),
            listOf("thzs", "cnr5_merge_qhd", "bh5srek6gkac", "台海之声"),
            listOf("szzs", "cnr6_merge_qhd", "bpar0ka8s2ad", "神州之声"),
            listOf("dwqzs", "cnr7_merge_qhd", "dekivtenqvsf", "大湾区之声"),
            listOf("xgzs", "cnr14_merge_qhd", "bhq67iucdsad", "香港之声"),
            listOf("mzzs", "cnr8_merge_qhd", "bfsukfai9oad", "民族之声"),
            listOf("wyzs", "cnr9_merge_qhd", "bqvqmb0sjsam", "文艺之声"),
            listOf("lnzs", "lnnewsradio_merge_qhd", "d8bi6t3vgaae", "辽宁之声"),
            listOf("zygb", "cnr11_merge_qhd", "bc65ol52jiad", "藏语广播"),
            listOf("wygb", "cnr13_merge_qhd", "bnni3g476uad", "维语广播"),
            listOf("zgjtgb", "cnr15_merge_qhd", "d2ahf4vn26ad", "中国交通广播"),
            listOf("zgxczs", "cnr16_merge_qhd", "b9s5ptmgdaad", "中国乡村之声"),
            listOf("hygb", "cnr17_merge_qhd", "bq65lp7musad", "哈语广播"),
            listOf("hqzx", "stream_play_171894396_qhd", "cgjvalchh0ad", "环球资讯广播珠江地区"),
            listOf("nhzs", "voicethesouthchinasea_merge_qhd", "dq2mn9e27kae", "南海之声"),
            listOf("gjlxyy", "hit_merge_qhd", "ban5etjr8qae", "国际流行音乐广播"),
            listOf("hqzxgb", "hqzx_merge_qhd", "dgs3t02o3qae", "环球资讯广播"),
            listOf("hitfm", "stream_play_160656328_qhd", "btf9k41h1qae", "HIT FM"),
            listOf("bjjt", "stream_play_198081955_qhd", "ch80ruriode7", "北京交通广播"),
            listOf("tjjt", "stream_play_116227684_qhd", "b3s8d348uad8", "天津交通广播"),
            listOf("hbjt", "hebeitrafficradio_merge_qhd", "bjabq17m0otc", "河北交通广播"),
            listOf("sxijt", "stream_play_143639414_qhd", "c67j98h638h7", "山西交通广播"),
            listOf("nmgjt", "nmtafficradio_merge_qhd", "c4ed4kp5d090", "内蒙古交通广播"),
            listOf("lnjt", "lntrafficradio_merge_qhd", "dhrb1tj0n4at", "辽宁交通广播"),
            listOf("jljt", "jltrafficradio_merge_qhd", "d0e9uriotvij", "吉林交通广播"),
            listOf("hljjt", "hljtrafficradio_merge_qhd", "bh6l6sjarhkl", "黑龙江交通广播"),
            listOf("shjt", "stream_play_140781250_qhd", "bvgdamkclh1o", "上海交通广播"),
            listOf("jsjt", "stream_play_156471205_qhd", "dkfdmm9igs72", "江苏交通广播网"),
            listOf("zjjt", "zjtrafficradio_merge_qhd", "d8l94uqthuaq", "浙江交通之声"),
            listOf("ahjt", "ahtrafficradio_merge_qhd", "d055tjt2ln6q", "安徽交通广播"),
            listOf("fjjt", "fjtrafficradio_merge_qhd", "chu560sbaso6", "福建交通广播"),
            listOf("jxjt", "jxtrafficradio_merge_qhd", "cn4sknkd465g", "江西交通广播"),
            listOf("sdjt", "sdtrafficradio_merge_qhd", "ctkpm5ct36d3", "山东交通广播"),
            listOf("ctjt", "hubeitrafficradio_merge_qhd", "bdppr74jrlgu", "楚天交通广播"),
            listOf("hnjt", "hunantrafficradio_merge_qhd", "bao690sjp4rj", "湖南交通频道"),
            listOf("ycjt", "gdtafficradio_merge_qhd", "df2ue386dcb6", "羊城交通台"),
            listOf("gxjt", "gxtrafficradio_merge_qhd", "c1hd05tl25ge", "广西交通广播"),
            listOf("hnzs", "hainantrafficradio_merge_qhd", "cv0t4ct139t8", "海南交通之声"),
            listOf("cqjt", "cqtrafficradio_merge_qhd", "bkrgj9brugu2", "重庆交通广播"),
            listOf("scjt", "sctrafficradio_merge_qhd", "dghfbve5u43g", "四川交通广播"),
            listOf("gzjt", "gztrafficradio_merge_qhd", "cvt1h686dtli", "贵州交通广播"),
            listOf("ynjt", "yntrafficradio_merge_qhd", "bf27makeq75h", "云南交通之声"),
            listOf("sxjt", "shaanxitrafficradio_merge_qhd", "bnd0121tpjsl", "陕西交通广播"),
            listOf("gsjt", "gstrafficradio_merge_qhd", "cuhphsm78afm", "甘肃交通广播"),
            listOf("qhjt", "qhtrafficradio_merge_qhd", "cmh5043h00eg", "青海交通音乐广播"),
            listOf("nxjt", "nxrafficradio_merge_qhd", "dnmdvmmkrqud", "宁夏交通广播"),
            listOf("xjjt", "xjtrafficradio_merge_qhd", "bmnihg7hmfep", "新疆交通广播"),
            listOf("bjxw", "bjnewsradio_merge_qhd", "brg4kg4ui8ae", "北京新闻广播"),
            listOf("jjjzs", "stream_play_186130370_qhd", "b3uo04g5ddv1", "京津冀之声"),
            listOf("hebxw", "hebeinewsradio_merge_qhd", "bso26kv6qeaj", "河北新闻广播"),
            listOf("sxizh", "shanxinewsradio_merge_qhd", "b7oj6qsarmaj", "山西综合广播"),
            listOf("nmghy", "stream_play_131996252_qhd", "bafoeeukdeaf", "内蒙古汉语新闻综合广播"),
            listOf("jlxw", "jlnewsradio_merge_qhd", "ccp877kmn2ae", "吉林新闻综合广播"),
            listOf("hljxw", "hljnewsradio_merge_qhd", "d3pbivh51mae", "黑龙江新闻广播"),
            listOf("shdf", "stream_play_173546060_qhd", "b4o9l7nk0iaj", "上海东方广播电台"),
            listOf("jsxw", "stream_play_124948861_qhd", "cfu2qsnr14af", "江苏新闻广播"),
            listOf("zjzs", "zjradio_merge_qhd", "brtheunuo6ae", "浙江之声"),
            listOf("ahxw", "stream_play_125629798_qhd", "cn64iu5e6aaf", "安徽新闻广播"),
            listOf("fjxw", "fjnewsradio_merge_qhd", "cggm3bbr3uae", "福建新闻广播"),
            listOf("jxxw", "jxnewsradio_merge_qhd", "bh66fukq8oae", "江西综合新闻广播"),
            listOf("henxw", "stream_play_163667967_qhd", "b6rljrsr1sae", "河南新闻广播"),
            listOf("hbzs", "hubeinewsradio_merge_qhd", "ciboflatooaf", "湖北之声"),
            listOf("gdxw", "stream_play_182969582_qhd", "cv86jss89mae", "广东电台新闻台"),
            listOf("gxrm", "stream_play_126051746_qhd", "bu0mdfn9huaf", "广西人民广播"),
            listOf("hnxw", "hainannewsradio_merge_qhd", "d7nei44dp8aj", "海南新闻广播"),
            listOf("cqxw", "cqnewsradio_merge_qhd", "dduglbedsoae", "重庆新闻广播"),
            listOf("scxw", "scnewsradio_merge_qhd", "blmpbrvg42aj", "四川综合广播"),
            listOf("gzxw", "stream_play_153559180_qhd", "dlisukjfgiae", "贵州新闻广播"),
            listOf("ynxw", "ynnewsradio_merge_qhd", "bebdtus1coae", "云南新闻广播"),
            listOf("xzxw", "xzhnewsradio_merge_qhd", "bvuufji0p4af", "西藏汉语广播"),
            listOf("sxxw", "shaanxinewsradio_merge_qhd", "d9ig751kviae", "陕西新闻广播"),
            listOf("gsxw", "gsnewsradio_merge_qhd", "b7k0gchnk4ae", "甘肃新闻综合广播"),
            listOf("qhxw", "qhnewsradio_merge_qhd", "d2cqj3ae3eaj", "青海新闻综合广播"),
            listOf("nxxw", "nxnewsradio_merge_qhd", "cltjf1t84eaj", "宁夏新闻广播"),
            listOf("xjxw", "xjhnewsradio_merge_qhd", "d9opfqnj6kaf", "新疆新闻广播"),
            listOf("xjwyxw", "stream_play_172069855_qhd", "bac1odbi44aj", "新疆维语综合广播"),
            listOf("gzxwzx", "stream_play_106389789_qhd", "dae2rhteelvr", "广州新闻资讯广播"),
        )

        val CHANNELS = SOURCE.map { row ->
            TvChannel("xuexi", row[0], row[3], "学习强国")
        }

        private val VOD_MAP = SOURCE.associate { row ->
            row[0] to Pair(row[1], row[2])
        }

        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/158.0.0.0 Safari/537.36"
        private const val AUTH_CACHE_TTL_MS = 60 * 1000L
        private const val SEGMENT_CACHE_TTL_MS = 120 * 1000L
        private val ALLOWED_HOSTS = listOf("xuexi.cn")
        private val CDN_HEADERS = mapOf(
            "User-Agent" to UA,
            "Referer" to "https://www.xuexi.cn/",
            "Origin" to "https://www.xuexi.cn",
            "Accept" to "*/*",
        )
        private val ACCESS_BY_CHANNEL_ID = listOf("o92wv5y1iu", "ikzjkp12upc", "r2s776yx7u")
        private val random = SecureRandom()
    }

    override val module: String = "xuexi"

    private data class AuthEntry(val url: String, val exp: Long)
    private data class SegEntry(val buf: ByteArray, val exp: Long)
    private val authCache = ConcurrentHashMap<String, AuthEntry>()
    private val segmentCache = ConcurrentHashMap<String, SegEntry>()

    private fun resolveChannel(channelId: String?, itemId: String?, vodId: String?): Pair<String, String> {
        if (!channelId.isNullOrEmpty() && !itemId.isNullOrEmpty()) {
            return Pair(channelId, itemId)
        }
        val id = vodId?.takeIf { VOD_MAP.containsKey(it) } ?: "bjws"
        return VOD_MAP.getValue(id)
    }

    private fun validateUpstreamUrl(url: String): String {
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

    private fun decryptAuthUrl(timestamp: String, yToken: String, encryptedAuthUrl: String): String {
        val combined = HttpUtil.b64Encode("$timestamp$yToken".toByteArray(Charsets.UTF_8))
        val sha = MessageDigest.getInstance("SHA-256").digest(combined.toByteArray(Charsets.UTF_8))
        val md5 = MessageDigest.getInstance("MD5").digest(sha)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(sha, "AES"), IvParameterSpec(md5))
        return String(cipher.doFinal(HttpUtil.b64Decode(encryptedAuthUrl)), Charsets.UTF_8)
    }

    private fun getAuthUrl(channelId: String, itemId: String, force: Boolean = false): String {
        val cacheKey = "$channelId|$itemId"
        val now = System.currentTimeMillis()
        if (!force) {
            authCache[cacheKey]?.let { if (it.exp > now) return it.url }
        }
        val randomValue = ACCESS_BY_CHANNEL_ID[random.nextInt(ACCESS_BY_CHANNEL_ID.size)]
        val timestampEnd = System.currentTimeMillis()
        val timestamp = timestampEnd - 500
        val resType = 201
        val resUrl = "https://live-pc.xuexi.cn/merged/$channelId.m3u8"
        val requestId = "b2e730bcb7e8468ea028135c602a561d_${randomValue}_${timestamp}_$timestampEnd"
        val token = HttpUtil.sha256Hex(
            resUrl + "_" + resType + "_" + requestId + "_1d66f6b2-442a-4834-ba8c-c265e8769931",
        )
        val data = JSONObject()
            .put("res_type", resType)
            .put("res_url", resUrl)
            .put("request_id", requestId)
            .put("item_id", itemId)
            .put("y_uid", requestId)
            .put("y_token", token)
        val headers = mapOf(
            "Content-Type" to "application/json",
            "svver" to "20251212",
            "Origin" to "https://www.xuexi.cn",
            "Referer" to "https://www.xuexi.cn/",
            "User-Agent" to UA,
            "x-lwp-uid" to "${System.currentTimeMillis()}${Math.floor(Math.random() * 10000).toInt()}@pc-live",
        )
        val res = try {
            HttpUtil.request(
                "https://gw-proxy-api.xuexi.cn/v1/api/exchangeAuthUrl",
                method = "POST",
                headers = headers,
                body = data.toString().toByteArray(Charsets.UTF_8),
                timeoutMs = 12000,
            )
        } catch (e: Exception) {
            throw ApiError(403, "API not available")
        }
        if (res.status !in 200..299) throw ApiError(403, "API not available")
        val payload = try {
            JSONObject(res.text()).optJSONObject("data")
        } catch (e: Exception) {
            null
        }
        val ts = payload?.opt("timestamp")?.toString() ?: ""
        val authUrlEncrypted = payload?.optString("auth_url") ?: ""
        if (ts.isEmpty() || authUrlEncrypted.isEmpty()) throw ApiError(403, "API not available")
        val decrypted = try {
            decryptAuthUrl(ts, token, authUrlEncrypted)
        } catch (e: Exception) {
            ""
        }
        if (decrypted.isEmpty()) throw ApiError(403, "API not available")
        val authUrl = validateUpstreamUrl(decrypted)
        authCache[cacheKey] = AuthEntry(authUrl, System.currentTimeMillis() + AUTH_CACHE_TTL_MS)
        if (authCache.size > 200) {
            val it = authCache.entries.iterator()
            val t = System.currentTimeMillis()
            while (it.hasNext()) {
                val e = it.next()
                if (e.value.exp <= t || authCache.size > 200) it.remove()
            }
        }
        return authUrl
    }

    override fun getPlaylist(baseUrl: String, params: Map<String, String>): PlaylistResult {
        val (channelId, itemId) = resolveChannel(
            params["channelId"],
            params["itemId"],
            params["vodId"],
        )
        var authUrl = getAuthUrl(channelId, itemId)
        var res = HttpUtil.get(authUrl, CDN_HEADERS, 10000)
        if (res.status !in 200..299) {
            authUrl = getAuthUrl(channelId, itemId, true)
            res = HttpUtil.get(authUrl, CDN_HEADERS, 10000)
        }
        if (res.status !in 200..299) throw RuntimeException("upstream playlist ${res.status}")
        val text = res.text()
        if (!text.startsWith("#EXTM3U")) throw RuntimeException("upstream playlist invalid")
        val finalUrl = res.finalUrl.ifEmpty { authUrl }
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
                        val abs = HttpUtil.resolveUrl(finalUrl, uri)
                        "URI=\"$baseUrl/api/xuexi/seg?u=${HttpUtil.b64UrlEncode(abs.toByteArray(Charsets.UTF_8))}\""
                    }
                }
            } else {
                val abs = HttpUtil.resolveUrl(finalUrl, t)
                "$baseUrl/api/xuexi/seg?u=${HttpUtil.b64UrlEncode(abs.toByteArray(Charsets.UTF_8))}"
            }
        }
        return PlaylistResult.M3u8(out)
    }

    override fun getSegment(params: Map<String, String>, range: String?): SegmentResult {
        val encoded = params["u"]
        if (encoded.isNullOrEmpty()) throw ApiError(403, "missing url")
        val url = validateUpstreamUrl(String(HttpUtil.b64UrlDecode(encoded), Charsets.UTF_8))
        val now = System.currentTimeMillis()
        val cached = segmentCache[url]?.takeIf { it.exp > now }?.buf
        val full: ByteArray = if (cached != null) {
            cached
        } else {
            val res = HttpUtil.get(url, CDN_HEADERS, 15000)
            if (res.status !in 200..299) throw RuntimeException("upstream segment ${res.status}")
            val body = res.body
            segmentCache[url] = SegEntry(body, now + SEGMENT_CACHE_TTL_MS)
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
