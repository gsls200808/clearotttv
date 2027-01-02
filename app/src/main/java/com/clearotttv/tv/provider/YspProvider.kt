package com.clearotttv.tv.provider

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.net.URL
import java.security.SecureRandom
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** 央视频，对应 NestJS src/ysp/ysp.service.ts（不移植登录态付费频道） */
class YspProvider : TvProvider {

    companion object {
        private const val TAG = "YspPerf"
        private data class Ch(val pid: String, val cnlid: String, val name: String)

        // 已剔除 live_info 返回版权限制（暂停提供直播信号）的 CCTV10（600001805）
        private val SOURCE = listOf(
            Ch("600001859", "2024078201", "CCTV1"),
            Ch("600001800", "2024075401", "CCTV2"),
            Ch("600001801", "2024068501", "CCTV3"),
            Ch("600001814", "2029797101", "CCTV4"),
            Ch("600001818", "2024078401", "CCTV5"),
            Ch("600001817", "2024078001", "CCTV5+"),
            Ch("600001802", "2030868901", "CCTV6"),
            Ch("600004092", "2024072001", "CCTV7"),
            Ch("600001803", "2029793001", "CCTV8"),
            Ch("600004078", "2024078601", "CCTV9"),
            Ch("600001806", "2027248701", "CCTV11"),
            Ch("600001807", "2027248801", "CCTV12"),
            Ch("600001811", "2029797201", "CCTV13"),
            Ch("600001809", "2027248901", "CCTV14"),
            Ch("600001815", "2027249001", "CCTV15"),
            Ch("600098637", "2027249101", "CCTV16-HD"),
            Ch("600099502", "2027249301", "CCTV16(4K)"),
            Ch("600001810", "2027249401", "CCTV17"),
            Ch("600002264", "2029810301", "CCTV4K"),
            Ch("600156816", "2026774101", "CCTV8K"),
            Ch("600014550", "2024181701", "CGTN"),
            Ch("600084704", "2024181801", "CGTN法语频道"),
            Ch("600084758", "2024181901", "CGTN俄语频道"),
            Ch("600084782", "2024182001", "CGTN阿拉伯语频道"),
            Ch("600084744", "2024182101", "CGTN西班牙语频道"),
            Ch("600084781", "2024182301", "CGTN外语纪录频道"),
            Ch("600099658", "2025637103", "CCTV风云剧场频道"),
            Ch("600099655", "2026874203", "CCTV第一剧场频道"),
            Ch("600099620", "2026874303", "CCTV怀旧剧场频道"),
            Ch("600002309", "2024052703", "北京卫视"),
            Ch("600002521", "2024171103", "江苏卫视"),
            Ch("600002483", "2024054503", "东方卫视"),
            Ch("600002520", "2024054703", "浙江卫视"),
            Ch("600002475", "2024054803", "湖南卫视"),
            Ch("600002508", "2024171203", "湖北卫视"),
            Ch("600002485", "2024060903", "广东卫视"),
            Ch("600002509", "2024060703", "广西卫视"),
            Ch("600002498", "2029797003", "黑龙江卫视"),
            Ch("600002506", "2024055603", "海南卫视"),
            Ch("600002531", "2024061103", "重庆卫视"),
            Ch("600002481", "2024061303", "深圳卫视"),
            Ch("600002516", "2024061403", "四川卫视"),
            Ch("600002525", "2029797303", "河南卫视"),
            Ch("600002484", "2024061503", "福建东南卫视"),
            Ch("600190402", "2051121303", "云南卫视"),
            Ch("600002490", "2024061603", "贵州卫视"),
            Ch("600002503", "2024061703", "江西卫视"),
            Ch("600002505", "2024171303", "辽宁卫视"),
            Ch("600002532", "2024171403", "安徽卫视"),
            Ch("600002493", "2024171503", "河北卫视"),
            Ch("600002513", "2029787903", "山东卫视"),
            Ch("600152137", "2019927003", "天津卫视"),
            Ch("600171827", "2022823801", "中国教育电视台1频道"),
            Ch("600152138", "2050898603", "新疆卫视"),
        )

        val CHANNELS = SOURCE.map { TvChannel("ysp", it.pid, it.name, "央视频") }

        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/158.0.0.0 Safari/537.36"
        private const val YSP_APPID = "519748109"
        private const val PLATFORM = "5910204"
        private const val APP_VER = "V1.0.0"
        private const val AUTH_SALT = "n@7QKk%YeSjfw%22"
        private const val LIVE_SALT = "0f\$IVHi9Qno?G"
        private const val PLAYER_HOST = "player-api.yangshipin.cn"
        private val ALLOWED_HOSTS = listOf("ysp.cctv.cn")

        private val CKEY_KEY = HttpUtil.hexToBytes("48e5918a74ae21c972b90cce8af6c8be")
        private val CKEY_IV = HttpUtil.hexToBytes("9a7e7d23610266b1d9fbf98581384d92")
        private val TICKET_KS = HttpUtil.hexToBytes(
            "6a70e9ac007ccc384c72a88dfd2211decb66494b9083bd6178f85732b2eacc95" +
                "94e4e5ab720ec3a43eddb3c72b86192ff0dfead5"
        )
        private const val TICKET_TAIL_LEN = 10
        private const val SEGMENT_CACHE_MAX = 6
        private const val SEGMENT_TTL_MS = 120000L
        private const val LIVE_INFO_TTL_MS = 60000L

        private val UPSTREAM_HEADERS = mapOf(
            "User-Agent" to UA,
            "Referer" to "https://www.yangshipin.cn/",
            "Origin" to "https://www.yangshipin.cn",
            "Accept" to "*/*",
        )

        private val random = SecureRandom()
        private const val B62 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"

        private fun randAlnum(n: Int): String {
            val sb = StringBuilder(n)
            for (i in 0 until n) sb.append(B62[random.nextInt(B62.length)])
            return sb.toString()
        }

        private fun makeGuid(): String =
            randAlnum(8).lowercase() + "_" + randAlnum(11).lowercase()

        private fun randomHex(bytes: Int): String {
            val b = ByteArray(bytes)
            random.nextBytes(b)
            return HttpUtil.hex(b)
        }
    }

    override val module: String = "ysp"

    private data class LiveInfo(val playurl: String)
    private data class LiveInfoEntry(val info: LiveInfo, val exp: Long)
    private data class CacheEntry(val buf: ByteArray, val exp: Long)

    private val cacheLock = Any()
    private val segmentCache = LinkedHashMap<String, CacheEntry>(16, 0.75f, true)
    private val inflight = ConcurrentHashMap<String, FutureTask<ByteArray>>()
    private val liveInfoCache = ConcurrentHashMap<String, LiveInfoEntry>()
    private val prefetchExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ysp-prefetch").apply { isDaemon = true }
    }

    @Volatile
    private var playlistSegments: List<String> = emptyList()
    @Volatile
    private var activeChannel: String? = null
    @Volatile
    private var generation: Long = 0L

    private fun resolveChannel(input: String?): Ch {
        if (input.isNullOrEmpty()) return SOURCE[0]
        return SOURCE.find { it.pid == input }
            ?: SOURCE.find { it.cnlid == input }
            ?: SOURCE.find { it.name == input }
            ?: SOURCE[0]
    }

    /** 默认字典序签名（等价 JS Object.keys().sort() + md5(str + salt)） */
    private fun signParamsDefault(obj: Map<String, String>, salt: String): String {
        val str = obj.keys.sorted().joinToString("&") { k ->
            "$k=${obj.getValue(k)}"
        }
        return HttpUtil.md5Hex(str + salt)
    }

    /** get_live_info 的 sdkInput 使用 JS localeCompare 排序，交给 WebView 保持完全一致 */
    private fun signParamsLocale(obj: JSONObject): String {
        val args = JSONArray().put(obj).toString()
        return JsRuntime.call("ysp_sign_locale_string", args, 15000L)
    }

    private fun makeCKey(cnlid: String, tsSec: Long, guid: String): String {
        val url24 = "https://www.yangshipin.cn/tv/home".substring(0, 24)
        val ua24 = UA.lowercase().substring(0, 24)
        val inner = "|$cnlid|$tsSec|mg3c3b04ba|$APP_VER|$guid|$PLATFORM|$url24|$ua24||Mozilla|Netscape|Win32|"
        var h = 0
        for (ch in inner) {
            h = h * 31 + ch.code
        }
        val plain = "|$h$inner"
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(CKEY_KEY, "AES"),
            IvParameterSpec(CKEY_IV),
        )
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return "--01" + HttpUtil.hex(ct).uppercase()
    }

    private fun makeTicket(pid: String, ts: String, guid: String, appid: String): String {
        val plain = "$pid|$ts|$guid|$appid|".toByteArray(Charsets.UTF_8)
        val ct = ByteArray(plain.size + TICKET_TAIL_LEN)
        for (i in plain.indices) {
            val k = if (i < TICKET_KS.size) TICKET_KS[i].toInt() and 0xFF else 0
            ct[i] = ((plain[i].toInt() and 0xFF) xor k).toByte()
        }
        val tail = ByteArray(TICKET_TAIL_LEN)
        randomTail(tail)
        System.arraycopy(tail, 0, ct, plain.size, TICKET_TAIL_LEN)
        return HttpUtil.hex(ct)
    }

    private fun randomTail(out: ByteArray) {
        val sr = SecureRandom()
        sr.nextBytes(out)
    }

    private fun parseJson(body: ByteArray): JSONObject? = try {
        JSONObject(String(body, Charsets.UTF_8))
    } catch (e: Exception) {
        null
    }

    private fun getLiveInfo(channel: Ch): LiveInfo {
        val pid = channel.pid
        val cnlid = channel.cnlid
        val guid = makeGuid()
        val cookie = listOf(
            "guid=$guid",
            "versionCode=999999",
            "vplatform=109",
            "versionName=99.99.99",
            "platformVersion=Chrome",
            "deviceModel=158",
            "newLogin=1",
            "pc_version=1.1.16",
            "ysp_uinfo_pc=",
        ).joinToString("; ")
        val baseHeaders = mapOf(
            "Origin" to "https://www.yangshipin.cn",
            "Referer" to "https://www.yangshipin.cn/",
            "User-Agent" to UA,
            "Accept-Language" to "zh-CN,zh;q=0.9",
            "Cookie" to cookie,
        )

        // 1. player/auth：获取播放器 token 与服务器时间戳
        val authParams = linkedMapOf(
            "pid" to pid,
            "guid" to guid,
            "appid" to "ysp_pc",
            "rand_str" to randAlnum(10),
        )
        val authSignature = signParamsDefault(authParams, AUTH_SALT)
        val form = (authParams.map { "${it.key}=${HttpUtil.urlEncode(it.value)}" } +
            "signature=${HttpUtil.urlEncode(authSignature)}").joinToString("&")
        val authRes = HttpUtil.request(
            "https://$PLAYER_HOST/v1/player/auth",
            method = "POST",
            headers = baseHeaders + mapOf(
                "Content-Type" to "application/x-www-form-urlencoded;charset=UTF-8",
                "yspappid" to YSP_APPID,
                "Accept" to "application/json, text/plain, */*",
            ),
            body = form.toByteArray(Charsets.UTF_8),
            timeoutMs = 12000,
        )
        val authJson = parseJson(authRes.body)
        val authData = authJson?.optJSONObject("data")
        val playerToken = authData?.optString("token") ?: ""
        if (authRes.status != 200 || authJson?.optInt("code", -1) != 0 || playerToken.isEmpty()) {
            throw RuntimeException("ysp auth failed: ${authRes.status}")
        }
        val authTs = if (authData != null && authData.has("ts") && !authData.isNull("ts")) {
            authData.opt("ts").toString()
        } else {
            (System.currentTimeMillis() / 1000).toString()
        }

        // 2. h5access open/token：获取开放接口 token（用于 yspsdksign）
        val tokenUrl = "https://h5access.yangshipin.cn/web/open/token" +
            "?yspappid=$YSP_APPID&guid=$guid" +
            "&vappid=59306155&vsecret=b42702bf7309a179d102f3d51b1add2fda0bc7ada64cb801" +
            "&raw=1&version=v1&ts=${System.currentTimeMillis()}&rnd=${randomHex(16)}"
        val tokenRes = HttpUtil.get(tokenUrl, baseHeaders, 12000)
        val tokenJson = parseJson(tokenRes.body)
        val h5token = tokenJson?.optJSONObject("data")?.optString("token") ?: ""
        if (h5token.isEmpty()) {
            throw RuntimeException("ysp token failed: ${tokenRes.status}")
        }

        // 3. get_live_info：组装签名、cKey、ticket 并请求播放地址
        val nowSec = Math.round(System.currentTimeMillis() / 1000.0)
        val bodyFields = linkedMapOf(
            "cnlid" to cnlid,
            "livepid" to pid,
            "stream" to "2",
            "guid" to guid,
            "cKey" to makeCKey(cnlid, nowSec, guid),
            "adjust" to "1",
            "sphttps" to "1",
            "platform" to PLATFORM,
            "cmd" to "2",
            "encryptVer" to "8.1",
            "dtype" to "1",
            "devid" to "devid",
            "otype" to "ojson",
            "appVer" to APP_VER,
            "app_version" to APP_VER,
            "channel" to "ysp_tx",
            "defn" to "fhd",
        )
        val bodyJson = JSONObject()
        for ((k, v) in bodyFields) bodyJson.put(k, v)
        val sdkInput = signParamsLocale(bodyJson)
        val seqId = "1"
        val requestId = "999999${randAlnum(10)}${System.currentTimeMillis()}"
        val sdkSign = JsRuntime.call(
            "ysp_sign",
            JSONArray()
                .put(YSP_APPID)
                .put(guid)
                .put(h5token)
                .put("$sdkInput-$guid-$seqId-$requestId")
                .toString(),
            30000L,
        )

        val liveFields = LinkedHashMap(bodyFields)
        liveFields["rand_str"] = randAlnum(10)
        val signature = signParamsDefault(liveFields, LIVE_SALT)
        val payload = JSONObject()
        payload.put("cnlid", cnlid)
        payload.put("livepid", pid)
        payload.put("stream", "2")
        payload.put("guid", guid)
        payload.put("cKey", liveFields.getValue("cKey"))
        payload.put("adjust", 1)
        payload.put("sphttps", "1")
        payload.put("platform", PLATFORM)
        payload.put("cmd", "2")
        payload.put("encryptVer", "8.1")
        payload.put("dtype", "1")
        payload.put("devid", "devid")
        payload.put("otype", "ojson")
        payload.put("appVer", APP_VER)
        payload.put("app_version", APP_VER)
        payload.put("channel", "ysp_tx")
        payload.put("defn", "fhd")
        payload.put("rand_str", liveFields.getValue("rand_str"))
        payload.put("signature", signature)

        val liveRes = HttpUtil.request(
            "https://$PLAYER_HOST/v1/player/get_live_info",
            method = "POST",
            headers = baseHeaders + mapOf(
                "Content-Type" to "application/json;charset=UTF-8",
                "yspappid" to YSP_APPID,
                "Accept" to "application/json, text/plain, */*",
                "yspplayertoken" to playerToken,
                "yspticket" to makeTicket(pid, authTs, guid, YSP_APPID),
                "yspsdkinput" to sdkInput,
                "yspsdksign" to sdkSign,
                "seqid" to seqId,
                "request-id" to requestId,
            ),
            body = payload.toString().toByteArray(Charsets.UTF_8),
            timeoutMs = 12000,
        )
        val liveJson = parseJson(liveRes.body)
        val data = liveJson?.optJSONObject("data")
        val playurl = data?.optString("playurl") ?: ""
        val iretOk = when {
            data == null -> true
            !data.has("iretcode") || data.isNull("iretcode") -> true
            else -> data.opt("iretcode").toString() == "0"
        }
        if (liveRes.status != 200 || liveJson?.optInt("code", -1) != 0 ||
            playurl.isEmpty() || !iretOk
        ) {
            val msg = data?.optString("errinfo")?.takeIf { it.isNotEmpty() }
                ?: data?.optString("message")?.takeIf { it.isNotEmpty() }
                ?: "http ${liveRes.status}"
            throw RuntimeException("ysp live_info failed: $msg")
        }
        return LiveInfo(playurl)
    }

    override fun getPlaylist(baseUrl: String, params: Map<String, String>): PlaylistResult {
        val t0 = System.nanoTime()
        val input = params["vodId"]?.takeIf { it.isNotEmpty() } ?: params["channelId"]
        val channel = resolveChannel(input)
        val gen = ensureChannel(channel.pid)
        var info = cachedLiveInfo(channel)
        var res = try {
            HttpUtil.get(info.playurl, UPSTREAM_HEADERS, 12000)
        } catch (e: Exception) {
            null
        }
        var forced = false
        if (res == null || res.status !in 200..299) {
            forced = true
            info = cachedLiveInfo(channel, force = true)
            res = HttpUtil.get(info.playurl, UPSTREAM_HEADERS, 12000)
        }
        val playlistRes = res ?: throw RuntimeException("upstream playlist failed")
        if (playlistRes.status !in 200..299) throw RuntimeException("upstream playlist ${playlistRes.status}")
        val text = playlistRes.text()
        if (!text.startsWith("#EXTM3U")) throw RuntimeException("upstream playlist invalid")
        val playlistUrl = playlistRes.finalUrl.ifEmpty { info.playurl }

        val (out, segments) = buildPlaylist(baseUrl, playlistUrl, text)
        if (gen == generation) playlistSegments = segments
        Log.i(TAG, "playlist pid=${channel.pid} forced=$forced total=${segments.size} cost=${(System.nanoTime() - t0) / 1_000_000}ms")
        return PlaylistResult.M3u8(out)
    }

    private fun ensureChannel(pid: String): Long {
        synchronized(cacheLock) {
            if (activeChannel != pid) {
                activeChannel = pid
                generation++
                segmentCache.clear()
            }
            return generation
        }
    }

    private fun cachedLiveInfo(channel: Ch, force: Boolean = false): LiveInfo {
        val now = System.currentTimeMillis()
        if (!force) {
            liveInfoCache[channel.pid]?.let { if (it.exp > now) return it.info }
        }
        var lastErr: Exception? = null
        for (attempt in 0 until 2) {
            try {
                val rt0 = System.nanoTime()
                val info = getLiveInfo(channel)
                Log.i(TAG, "live_info refresh pid=${channel.pid} attempt=$attempt cost=${(System.nanoTime() - rt0) / 1_000_000}ms")
                liveInfoCache[channel.pid] =
                    LiveInfoEntry(info, System.currentTimeMillis() + LIVE_INFO_TTL_MS)
                return info
            } catch (e: Exception) {
                Log.w(TAG, "live_info refresh fail pid=${channel.pid} attempt=$attempt err=$e")
                lastErr = e
            }
        }
        throw (lastErr ?: RuntimeException("ysp live_info failed"))
    }

    private fun segmentProxyUrl(baseUrl: String, absUrl: String): String =
        "$baseUrl/api/ysp/seg?u=${HttpUtil.b64UrlEncode(absUrl.toByteArray(Charsets.UTF_8))}"

    private fun buildPlaylist(
        baseUrl: String,
        playlistUrl: String,
        text: String,
    ): Pair<String, List<String>> {
        val src = text.split(Regex("\r?\n"))
        val out = ArrayList<String>(src.size)
        val segments = ArrayList<String>()
        val segmentLineStarts = ArrayList<Int>()
        for (line in src) {
            val t = line.trim()
            if (t.isEmpty()) {
                out.add(line)
            } else if (t.startsWith("#")) {
                out.add(
                    Regex("URI=\"([^\"]+)\"").replace(line) { m ->
                        val uri = m.groupValues[1]
                        if (Regex("^data:", RegexOption.IGNORE_CASE).containsMatchIn(uri)) {
                            m.value
                        } else {
                            val abs = HttpUtil.resolveUrl(playlistUrl, uri)
                            "URI=\"${segmentProxyUrl(baseUrl, abs)}\""
                        }
                    }
                )
            } else {
                val abs = HttpUtil.resolveUrl(playlistUrl, t)
                segments.add(abs)
                segmentLineStarts.add(out.size)
                out.add(segmentProxyUrl(baseUrl, abs))
            }
        }
        // Live 播放器会立刻请求最新分片；隐藏最新分片形成约一个分片周期的缓冲余量。
        // 若播放器跨过一次刷新、同时看到两个新分片，未预取好的新分片也暂时隐藏，
        // 等后台预取完成后再在后续刷新中返回，避免播放器现解密造成卡顿。
        if (segments.size >= 2 && !text.contains("#EXT-X-ENDLIST", ignoreCase = true)) {
            var keepCount = segments.size - 1
            val now = System.currentTimeMillis()
            while (keepCount > 1) {
                val candidate = segments[keepCount - 1]
                if (cacheGet(segmentKey(candidate), now) != null) break
                if (keepCount == 2 && cacheGet(segmentKey(segments[0]), now) == null) break
                keepCount--
            }
            if (keepCount < segments.size) {
                val lastKeepUrlIdx = segmentLineStarts[keepCount - 1]
                val lastUrlIdx = segmentLineStarts.last()
                out.subList(lastKeepUrlIdx + 1, lastUrlIdx + 1).clear()
            }
        }
        Log.i(TAG, "playlist segments total=${segments.size} visible=${out.count { !it.startsWith("#") && it.isNotBlank() }}")
        return out.joinToString("\n") to segments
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

    override fun getSegment(params: Map<String, String>, range: String?): SegmentResult {
        val encoded = params["u"]
        if (encoded.isNullOrEmpty()) throw ApiError(403, "missing url")
        val url = validateSegmentUrl(String(HttpUtil.b64UrlDecode(encoded), Charsets.UTF_8))
        val key = segmentKey(url)
        val gen = generation
        val out = loadSegment(url, key, gen)
        val result = SegmentRange.slice(out, range)
        if (gen == generation) prefetchFollowing(key, gen)
        return result
    }

    /**
     * YSP 每次刷新 m3u8 都会重写分片 URL 的 svrtime 等查询参数，甚至切换 CDN 域名，
     * 但分片文件名本身不变，缓存/去重必须使用稳定的文件名键。
     */
    private fun segmentKey(url: String): String {
        return try {
            val path = URL(url).path ?: return url
            val name = path.substringAfterLast('/')
            if (name.isNotEmpty()) name else path
        } catch (e: Exception) {
            url
        }
    }

    private fun cacheGet(key: String, now: Long): ByteArray? {
        synchronized(cacheLock) {
            val entry = segmentCache[key]
            if (entry != null && entry.exp > now) return entry.buf
            if (entry != null) segmentCache.remove(key)
        }
        return null
    }

    private fun cachePut(key: String, body: ByteArray, gen: Long) {
        synchronized(cacheLock) {
            if (gen != generation) return
            segmentCache[key] = CacheEntry(body, System.currentTimeMillis() + SEGMENT_TTL_MS)
            val now = System.currentTimeMillis()
            val it = segmentCache.entries.iterator()
            while (it.hasNext()) {
                if (it.next().value.exp <= now) it.remove()
            }
            while (segmentCache.size > SEGMENT_CACHE_MAX) {
                val it2 = segmentCache.entries.iterator()
                if (!it2.hasNext()) break
                it2.next()
                it2.remove()
            }
        }
    }

    private fun newSegmentTask(url: String, key: String, gen: Long): FutureTask<ByteArray> =
        object : FutureTask<ByteArray>(Callable<ByteArray> { fetchAndDecrypt(url, key, gen) }) {
            override fun done() {
                inflight.remove(key, this)
            }
        }

    private fun newPrefetchTask(url: String, key: String, gen: Long): FutureTask<ByteArray> =
        object : FutureTask<ByteArray>(Callable<ByteArray> {
            if (gen != generation) throw RuntimeException("stale prefetch")
            try {
                fetchAndDecrypt(url, key, gen)
            } catch (e: Exception) {
                Log.w(TAG, "prefetch fail key=$key err=$e")
                throw e
            }
        }) {
            override fun done() {
                inflight.remove(key, this)
            }
        }

    private fun fetchAndDecrypt(url: String, key: String, gen: Long): ByteArray {
        cacheGet(key, System.currentTimeMillis())?.let { return it }
        val ft0 = System.nanoTime()
        val res = HttpUtil.get(url, UPSTREAM_HEADERS, 15000)
        val fetchMs = (System.nanoTime() - ft0) / 1_000_000
        if (res.status !in 200..299) {
            Log.w(TAG, "seg fetch fail status=${res.status} cost=${fetchMs}ms key=$key")
            throw RuntimeException("upstream segment ${res.status}")
        }
        if (gen != generation) throw RuntimeException("stale segment")
        val dt0 = System.nanoTime()
        val body = decryptSegment(res.body)
        val decryptMs = (System.nanoTime() - dt0) / 1_000_000
        Log.i(TAG, "seg done fetch=${fetchMs}ms decrypt=${decryptMs}ms in=${res.body.size} out=${body.size} key=$key")
        if (gen != generation) throw RuntimeException("stale segment")
        cachePut(key, body, gen)
        return body
    }

    private fun awaitSegment(task: FutureTask<ByteArray>): ByteArray {
        return try {
            task.get()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw RuntimeException("segment interrupted", e)
        } catch (e: ExecutionException) {
            val cause = e.cause
            if (cause is RuntimeException) throw cause
            if (cause is Error) throw cause
            throw RuntimeException(cause ?: e)
        }
    }

    private fun loadSegment(url: String, key: String, gen: Long): ByteArray {
        cacheGet(key, System.currentTimeMillis())?.let { return it }
        Log.i(TAG, "seg MISS inline start key=$key")
        val t0 = System.nanoTime()
        val task = newSegmentTask(url, key, gen)
        val prev = inflight.putIfAbsent(key, task)
        if (prev != null) {
            val out = awaitSegment(prev)
            Log.i(TAG, "seg MISS await other cost=${(System.nanoTime() - t0) / 1_000_000}ms key=$key")
            return out
        }
        task.run()
        val out = awaitSegment(task)
        Log.i(TAG, "seg MISS inline done cost=${(System.nanoTime() - t0) / 1_000_000}ms key=$key")
        return out
    }

    private fun prefetchFollowing(key: String, gen: Long) {
        val list = playlistSegments
        val idx = list.indexOfFirst { segmentKey(it) == key }
        if (idx < 0) return
        // 播放器有时会在一次刷新后连续请求两个可见分片，因此把当前分片之后
        // 尚未缓存/未预取的分片都排入后台，避免第二个分片现解密造成卡顿。
        var scheduled = 0
        for (i in idx + 1 until list.size) {
            val nextUrl = list[i]
            val nextKey = segmentKey(nextUrl)
            if (nextKey == key) continue
            if (cacheGet(nextKey, System.currentTimeMillis()) != null) continue
            if (inflight.containsKey(nextKey)) continue
            val task = newPrefetchTask(nextUrl, nextKey, gen)
            if (inflight.putIfAbsent(nextKey, task) != null) continue
            try {
                prefetchExecutor.execute(task)
                scheduled++
            } catch (e: RejectedExecutionException) {
                inflight.remove(nextKey, task)
            }
        }
        Log.i(TAG, "prefetch key=$key idx=$idx total=${list.size} scheduled=$scheduled")
    }

    private fun decryptSegment(buf: ByteArray): ByteArray {
        return try {
            val out = JsRuntime.callBytes("ysp_cmg_decrypt", buf, 45000L)
            if (out.isEmpty()) buf else out
        } catch (e: Exception) {
            Log.w(TAG, "seg decrypt fail, raw fallback: $e")
            buf
        }
    }
}
