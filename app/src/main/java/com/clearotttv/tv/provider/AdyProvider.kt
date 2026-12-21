package com.clearotttv.tv.provider

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URL
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** 广电云，对应 NestJS src/ady/ady.service.ts（含 WatchTime/MQTT WebSocket 保活） */
class AdyProvider : TvProvider {
    companion object {
        // vodId, channelId, uin, 显示名
        private val SOURCE = listOf(
            arrayOf("dqxwzh", "2281", "1463", "大庆新闻综合"),
            arrayOf("dqjy", "2283", "1463", "大庆教育"),
            arrayOf("qwtv", "1203", "2653", "曲沃新闻综合"),
            arrayOf("hmxw", "2125", "2556", "侯马新闻综合"),
            arrayOf("rczh", "2511", "3580", "芮城综合"),
            arrayOf("zbxwzh", "2308", "3185", "淄博新闻综合"),
            arrayOf("ngxwzh", "1588", "2465", "宁国新闻综合"),
            arrayOf("dsjjwh", "2336", "1364", "砀山经济文化"),
            arrayOf("fyxwzh", "2851", "2577", "阜阳新闻综合"),
            arrayOf("fygg", "2853", "2577", "阜阳公共"),
            arrayOf("pyggpd", "3017", "3616", "濮阳公共频道"),
            arrayOf("xyangzh", "3061", "1500", "襄阳综合"),
            arrayOf("xyjjsh", "2675", "1500", "襄阳经济生活"),
            arrayOf("szzh", "304", "1487", "随州综合"),
            arrayOf("sznc", "305", "1487", "随州农村"),
            arrayOf("cdxwzh", "1982", "3165", "蔡甸新闻综合"),
            arrayOf("xzzh", "2904", "3951", "新洲综合"),
            arrayOf("hsgbds", "3071", "3065", "黄石广播电视台"),
            arrayOf("hsxwzh", "3031", "3065", "黄石新闻综合"),
            arrayOf("jlzhpd", "2199", "2013", "监利综合频道"),
            arrayOf("csxw", "346", "1648", "长沙新闻"),
            arrayOf("cszf", "348", "1648", "长沙政法"),
            arrayOf("yyxwzh", "1699", "2193", "岳阳新闻综合"),
            arrayOf("yygg", "1701", "2193", "岳阳公共"),
            arrayOf("zzxwzh", "2053", "1366", "株洲新闻综合"),
            arrayOf("zzgg", "2134", "1366", "株洲公共"),
            arrayOf("dxzh", "1343", "2502", "道县综合"),
            arrayOf("hazh2", "2778", "1610", "淮安综合2"),
            arrayOf("xy1", "3177", "1812", "新沂融媒-电视1频道"),
            arrayOf("lazh", "2747", "3568", "临安综合"),
            arrayOf("fyzh", "1181", "1482", "富阳新闻综合"),
            arrayOf("lpxw", "2513", "3767", "临平新闻"),
            arrayOf("lpxw2", "2514", "3767", "临平新闻2"),
            arrayOf("yqzh", "171", "1356", "乐清综合"),
            arrayOf("yjxwzh", "1335", "2768", "永嘉新闻综合"),
            arrayOf("xcxw", "1361", "2840", "新昌新闻"),
            arrayOf("xcsh", "1362", "2840", "新昌生活"),
            arrayOf("ajxw", "1499", "1253", "安吉新闻综合"),
            arrayOf("ywxwzh", "1796", "3071", "义乌新闻综合"),
            arrayOf("ywsmpd", "2133", "3071", "义乌商贸频道"),
            arrayOf("ywggwy", "3090", "3071", "义乌公共文艺"),
            arrayOf("fhxwzh", "3152", "3512", "奉化区新闻综合频道"),
            arrayOf("txxwzh", "1511", "1043", "桐乡新闻综合频道"),
            arrayOf("zztv1", "175", "1116", "漳州一套"),
            arrayOf("fqzh", "699", "1945", "福清综合"),
            arrayOf("mhzh", "2068", "2656", "闽侯综合"),
            arrayOf("mhzh2", "2179", "2656", "闽侯综合2"),
            arrayOf("yxxwzh", "765", "2055", "尤溪新闻综合"),
            arrayOf("qgtv", "2333", "3708", "泉港一套"),
            arrayOf("yctv1", "1792", "2311", "永春综合"),
            arrayOf("zpzh", "2803", "3350", "漳浦综合"),
            arrayOf("xytv", "643", "1629", "信宜电视台"),
            arrayOf("kpzh", "1434", "1132", "开平综合"),
            arrayOf("lzkj", "1808", "3370", "柳州科教"),
            arrayOf("yulxwzh", "3289", "4042", "玉林新闻综合"),
            arrayOf("yjtv", "3043", "4088", "印江电视台"),
            arrayOf("mztv", "1933", "3277", "绵竹电视"),
            arrayOf("shtv", "391", "1743", "射洪综合"),
            arrayOf("akstv1", "2229", "3643", "阿克苏1套汉语综合"),
            arrayOf("akstv3", "2233", "3643", "阿克苏3套维语综合"),
            arrayOf("aksdj", "2234", "3643", "阿克苏党教"),
            arrayOf("dztv", "1330", "1669", "儋州台"),
            arrayOf("mhzhztz", "2205", "2656", "专题直播（主）闽侯综合"),
            arrayOf("mhzhztb", "2181", "2656", "专题直播（备）闽侯综合"),
            arrayOf("mhzhgbj0249", "2279", "2656", "闽侯综合广播间视频直播"),
            arrayOf("mhzh104yc", "2454", "2656", "闽侯综合广播104直播间"),
            arrayOf("hajtwygb", "3105", "1610", "淮安交通文艺可视化广播"),
            arrayOf("hafm1042", "3104", "1610", "淮安FM104.2"),
            arrayOf("hajjshgb", "3092", "1610", "淮安经济生活广播"),
            arrayOf("haxwzhgb", "3091", "1610", "淮安新闻综合广播"),
            arrayOf("xzzhgb", "2903", "3951", "新洲综合广播视频直播"),
            arrayOf("xyfm918", "2151", "1500", "襄阳广电文化教育广播FM91.8"),
            arrayOf("xyjtgb", "1007", "1500", "襄阳交通广播"),
            arrayOf("xyzsgb", "947", "1500", "襄阳之声"),
            arrayOf("szzhgb", "1572", "3100", "宿州综合广播"),
            arrayOf("ngrmgb", "1590", "2465", "宁国市融媒体中心FM94.6"),
            arrayOf("shrmdtzb", "1931", "3361", "泗洪融媒体中心电台直播"),
            arrayOf("ykyc", "2848", "2311", "云看永春"),
            arrayOf("hsmzbrmgc", "3175", "3065", "黄石慢直播-人民广场"),
            arrayOf("fdrmtldd", "1616", "3177", "太姥大道环岛路段"),
            arrayOf("cdgcmzb", "2006", "3165", "蔡甸广场慢直播"),
            arrayOf("mzgc", "2109", "3277", "绵竹广场慢直播"),
            arrayOf("lqgdhld", "2716", "1356", "乐清广电大厦红绿灯"),
            arrayOf("zygymzb", "3107", "2055", "紫阳公园慢直播"),
        )

        val CHANNELS = SOURCE.map { r ->
            TvChannel("ady", r[0], r[3], "广电云")
        }
        private val VOD_MAP = SOURCE.associate { it[0] to Pair(it[1], it[2]) }

        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/110.0.0.0 Safari/537.36"
        private val UPSTREAM_HEADERS = mapOf(
            "Referer" to "https://web.guangdianyun.tv/",
            "User-Agent" to UA,
            "Accept" to "*/*",
        )
        private val ALLOWED_HOSTS = listOf("aodianyun.com", "guangdianyun.tv", "aliyuncs.com")
        private const val IDLE_TIMEOUT_MS = 20 * 1000L
        private val scheduler = Executors.newScheduledThreadPool(2) { r ->
            Thread(r, "ady-keepalive").apply { isDaemon = true }
        }
    }

    override val module: String = "ady"

    private class AdySession(
        val channelId: String,
        val uin: String,
        val playlistUrl: String,
        val keepalive: List<Keepalive>,
    ) {
        var idleFuture: ScheduledFuture<*>? = null
    }

    private interface Keepalive {
        fun stop()
        fun isReady(): Boolean
    }

    private val sessions = ConcurrentHashMap<String, AdySession>()
    private val sessionLock = Any()

    private fun resolveChannel(channelId: String?, vodId: String?): Pair<String, String> {
        if (!channelId.isNullOrEmpty()) return Pair(channelId, "")
        val id = vodId?.takeIf { VOD_MAP.containsKey(it) } ?: "yyxwzh"
        return VOD_MAP.getValue(id)
    }

    private fun encodeB64Url(s: String): String {
        return HttpUtil.b64UrlEncode(s.toByteArray(Charsets.UTF_8))
    }

    private fun decodeB64Url(s: String): String {
        return String(HttpUtil.b64UrlDecode(s), Charsets.UTF_8)
    }

    private fun validateStreamUrl(url: String): String {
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

    private fun fetchSubKey(channelId: String, uin: String): String {
        val url = "https://1812501212048408.cn-hangzhou.fc.aliyuncs.com/2016-08-15/proxy/" +
            "node-api.online/node-api/tv/channelInfo?id=$channelId&uin=$uin"
        val res = HttpUtil.get(url, mapOf("User-Agent" to UA), 10000)
        if (res.status !in 200..299) throw ApiError(403, "API not available")
        val subKey = try {
            JSONObject(res.text()).optJSONObject("data")?.optString("sub_key") ?: ""
        } catch (e: Exception) {
            ""
        }
        if (subKey.isEmpty()) throw ApiError(403, "API not available")
        return subKey
    }

    private fun fetchPlayUrl(channelId: String, uin: String, clientId: String): String {
        val url = "https://1812501212048408.cn-hangzhou.fc.aliyuncs.com/2016-08-15/proxy/" +
            "node-api.online/node-api/tv/getPlayAddress?id=$channelId&uin=$uin&clientId=$clientId"
        val res = HttpUtil.get(
            url,
            mapOf("Referer" to "https://web.guangdianyun.tv/", "User-Agent" to UA),
            10000,
        )
        if (res.status !in 200..299) throw ApiError(403, "API not available")
        val hlsUrl = try {
            JSONObject(res.text()).optJSONObject("data")?.optString("hlsUrl") ?: ""
        } catch (e: Exception) {
            ""
        }
        if (hlsUrl.isEmpty()) throw ApiError(403, "API not available")
        return hlsUrl.replace(Regex("^http://", RegexOption.IGNORE_CASE), "https://")
    }

    private fun touchSession(channelId: String, session: AdySession) {
        if (sessions[channelId] !== session) return
        session.idleFuture?.cancel(false)
        session.idleFuture = scheduler.schedule({
            if (sessions[channelId] === session) stopSession(channelId)
        }, IDLE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
    }

    private fun stopSession(channelId: String) {
        val session = sessions.remove(channelId) ?: return
        session.idleFuture?.cancel(false)
        for (h in session.keepalive) {
            try {
                h.stop()
            } catch (e: Exception) {
                // ignore
            }
        }
    }

    private fun createSession(channelId: String, uin: String): AdySession {
        val clientId = UUID.randomUUID().toString()
        val handles = ArrayList<Keepalive>()
        try {
            val subKey = fetchSubKey(channelId, uin)
            val watch = WatchTimeKeepalive(clientId, channelId, uin, UA, 5, 0)
            handles.add(watch)
            watch.start()
            val mqtt = MqttKeepalive(clientId, channelId, subKey, 0)
            handles.add(mqtt)
            mqtt.start()
            val deadline = System.currentTimeMillis() + 4000
            while (System.currentTimeMillis() < deadline && !(watch.isReady() && mqtt.isReady())) {
                Thread.sleep(100)
            }
            val playlistUrl = fetchPlayUrl(channelId, uin, clientId)
            val session = AdySession(channelId, uin, playlistUrl, handles)
            sessions[channelId] = session
            touchSession(channelId, session)
            return session
        } catch (e: Exception) {
            for (h in handles) {
                try {
                    h.stop()
                } catch (ig: Exception) {
                    // ignore
                }
            }
            throw e
        }
    }

    private fun ensureSession(channelId: String, uin: String): AdySession {
        synchronized(sessionLock) {
            val existing = sessions[channelId]
            if (existing != null) {
                touchSession(channelId, existing)
                return existing
            }
            return createSession(channelId, uin)
        }
    }

    private fun rewritePlaylist(
        text: String,
        playlistUrl: String,
        base: String,
        channelId: String,
    ): String {
        val segBase = "$base/api/ady/seg?c=${HttpUtil.urlEncode(channelId)}&u="
        return text.split(Regex("\r?\n")).joinToString("\n") { line ->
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
                            val abs = HttpUtil.resolveUrl(playlistUrl, uri)
                            "URI=\"$segBase${encodeB64Url(abs)}\""
                        } catch (e: Exception) {
                            m.value
                        }
                    }
                }
            } else {
                try {
                    val abs = HttpUtil.resolveUrl(playlistUrl, t)
                    "$segBase${encodeB64Url(abs)}"
                } catch (e: Exception) {
                    line
                }
            }
        }
    }

    override fun getPlaylist(baseUrl: String, params: Map<String, String>): PlaylistResult {
        val (channelId, uin) = resolveChannel(params["channelId"], params["vodId"])
        for (attempt in 0..1) {
            val session = ensureSession(channelId, uin)
            try {
                validateStreamUrl(session.playlistUrl)
                var res = HttpUtil.get(session.playlistUrl, UPSTREAM_HEADERS, 10000)
                if (res.status !in 200..299) throw RuntimeException("upstream playlist ${res.status}")
                var text = res.text()
                var playlistUrl = res.finalUrl.ifEmpty { session.playlistUrl }

                if (text.contains("#EXT-X-STREAM-INF")) {
                    val lines = text.split(Regex("\r?\n"))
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
                    val variantUrl = validateStreamUrl(HttpUtil.resolveUrl(playlistUrl, variant))
                    val vr = HttpUtil.get(variantUrl, UPSTREAM_HEADERS, 10000)
                    if (vr.status !in 200..299) throw RuntimeException("upstream variant ${vr.status}")
                    text = vr.text()
                    playlistUrl = vr.finalUrl.ifEmpty { variantUrl }
                }
                touchSession(channelId, session)
                return PlaylistResult.M3u8(rewritePlaylist(text, playlistUrl, baseUrl, channelId))
            } catch (e: Exception) {
                stopSession(channelId)
                if (attempt == 1) break
            }
        }
        throw ApiError(403, "API not available")
    }

    override fun getSegment(params: Map<String, String>, range: String?): SegmentResult {
        val encoded = params["u"]
        if (encoded.isNullOrEmpty()) throw ApiError(403, "missing url")
        val url = validateStreamUrl(decodeB64Url(encoded))
        val channelId = params["c"]
        if (!channelId.isNullOrEmpty()) {
            sessions[channelId]?.let { touchSession(channelId, it) }
        }
        val res = HttpUtil.get(url, UPSTREAM_HEADERS, 15000)
        if (res.status !in 200..299) throw RuntimeException("upstream segment ${res.status}")
        return SegmentRange.slice(res.body, range)
    }

    /** WatchTime JSON WebSocket 保活 */
    private class WatchTimeKeepalive(
        private val uuid: String,
        private val id: String,
        private val uin: String,
        private val ua: String,
        private val timeIntervalSecond: Int,
        private val ttl: Int,
    ) : Keepalive {
        private val stopped = AtomicBoolean(false)
        @Volatile
        private var ws: RawWebSocket? = null
        @Volatile
        private var hasSentFirst = false
        @Volatile
        private var elapsedTime = 0L
        @Volatile
        private var reconnectAttempts = 0
        @Volatile
        private var pendingFuture: ScheduledFuture<*>? = null
        @Volatile
        private var reconnectFuture: ScheduledFuture<*>? = null

        fun start() {
            Thread({ connect() }, "ady-watchtime").apply { isDaemon = true }.start()
        }

        override fun isReady(): Boolean = ws != null && hasSentFirst

        private fun buildMessage(first: Boolean): String {
            val obj = JSONObject()
            obj.put("msg", if (first) "first" else "")
            obj.put("uuid", uuid)
            obj.put("ua", ua)
            obj.put("time", System.currentTimeMillis() / 1000)
            obj.put("userId", 0)
            obj.put("id", if (Regex("^\\d+$").matches(id)) id.toLong() else id)
            obj.put("type", "tv")
            obj.put("uin", if (Regex("^\\d+$").matches(uin)) uin.toLong() else uin)
            obj.put("liveNowStatus", 1)
            return obj.toString()
        }

        private fun connect() {
            if (stopped.get()) return
            var sockRef: RawWebSocket? = null
            val sock = RawWebSocket(
                host = "bapi.guangdianyun.tv",
                port = 443,
                path = "/v1/stats/channel/watchTime",
                subprotocol = null,
                onOpen = { s ->
                    if (stopped.get()) {
                        s.close()
                    } else {
                        hasSentFirst = true
                        reconnectAttempts = 0
                        s.sendText(buildMessage(true))
                    }
                },
                onBinary = { _, _ -> onMessage() },
                onText = { _, _ -> onMessage() },
                onClose = { _ ->
                    if (sockRef === ws) ws = null
                    scheduleReconnect()
                },
            )
            sockRef = sock
            ws = sock
            try {
                sock.connect()
            } catch (e: Exception) {
                if (sockRef === ws) ws = null
                scheduleReconnect()
            }
        }

        private fun onMessage() {
            if (stopped.get()) return
            pendingFuture?.cancel(false)
            pendingFuture = scheduler.schedule({
                if (stopped.get()) return@schedule
                if (hasSentFirst) sendNext()
            }, timeIntervalSecond.toLong(), TimeUnit.SECONDS)
        }

        private fun sendNext() {
            val s = ws ?: return
            if (stopped.get()) return
            try {
                s.sendText(buildMessage(false))
                elapsedTime += 1000L * timeIntervalSecond
                if (ttl > 0 && elapsedTime >= ttl * 1000L) s.close()
            } catch (e: Exception) {
                // ignore
            }
        }

        private fun scheduleReconnect() {
            if (stopped.get()) return
            if (ttl > 0 && elapsedTime >= ttl * 1000L) return
            if (reconnectAttempts >= 5) return
            reconnectAttempts++
            reconnectFuture?.cancel(false)
            reconnectFuture = scheduler.schedule({ connect() }, 3, TimeUnit.SECONDS)
        }

        override fun stop() {
            if (!stopped.compareAndSet(false, true)) return
            pendingFuture?.cancel(false)
            reconnectFuture?.cancel(false)
            ws?.close()
            ws = null
        }
    }

    /** MQTT over WebSocket 保活 */
    private class MqttKeepalive(
        private val clientId: String,
        private val id: String,
        private val subKey: String,
        private val ttl: Int,
    ) : Keepalive {
        private val stopped = AtomicBoolean(false)
        @Volatile
        private var ws: RawWebSocket? = null
        @Volatile
        private var pingFuture: ScheduledFuture<*>? = null

        fun start() {
            Thread({ connect() }, "ady-mqtt").apply { isDaemon = true }.start()
        }

        override fun isReady(): Boolean = ws != null

        private fun connect() {
            if (stopped.get()) return
            val sock = RawWebSocket(
                host = "mqttdms.aodianyun.com",
                port = 8300,
                path = "/mqtt",
                subprotocol = "mqtt",
                onOpen = { s ->
                    if (stopped.get()) {
                        s.close()
                    } else {
                        try {
                            s.sendBinary(buildConnect())
                            s.sendBinary(buildSubscribe(1, "program_tv_channel_$id"))
                            s.sendBinary(buildSubscribe(2, "program_tv_channel_data_$id"))
                            s.sendBinary(buildSubscribe(3, "sys/notify/lss"))
                            startPing(s)
                        } catch (e: Exception) {
                            s.close()
                        }
                    }
                },
                onBinary = { _, _ -> },
                onText = { _, _ -> },
                onClose = { _ ->
                    pingFuture?.cancel(false)
                    pingFuture = null
                },
            )
            ws = sock
            try {
                sock.connect()
            } catch (e: Exception) {
                if (sock === ws) ws = null
            }
        }

        private fun startPing(s: RawWebSocket) {
            pingFuture?.cancel(false)
            val ping = byteArrayOf(0xC0.toByte(), 0x00)
            var elapsed = 0L
            pingFuture = scheduler.scheduleAtFixedRate({
                if (stopped.get()) return@scheduleAtFixedRate
                try {
                    s.sendBinary(ping)
                    elapsed += 60 * 1000L
                    if (ttl > 0 && elapsed >= ttl * 1000L) {
                        pingFuture?.cancel(false)
                        s.close()
                    }
                } catch (e: Exception) {
                    // ignore
                }
            }, 60, 60, TimeUnit.SECONDS)
        }

        private fun writeUtf(out: ByteArrayOutputStream, s: String) {
            val b = s.toByteArray(Charsets.UTF_8)
            out.write((b.size shr 8) and 0xFF)
            out.write(b.size and 0xFF)
            out.write(b)
        }

        private fun encodeRemaining(len: Int): ByteArray {
            val out = ByteArrayOutputStream()
            var x = len
            do {
                var digit = x % 128
                x = x shr 7
                if (x > 0) digit = digit or 128
                out.write(digit)
            } while (x > 0)
            return out.toByteArray()
        }

        private fun buildConnect(): ByteArray {
            val body = ByteArrayOutputStream()
            // 协议名 MQTT + 协议级别 4（MQTT 3.1.1）
            body.write(byteArrayOf(0x00, 0x04, 'M'.toByte(), 'Q'.toByte(), 'T'.toByte(), 'T'.toByte(), 0x04))
            // cleanSession + userName('') + password
            body.write(0xC2)
            // keepAlive 60s
            body.write(0x00)
            body.write(0x3C)
            writeUtf(body, clientId)
            writeUtf(body, "")
            writeUtf(body, subKey)
            val payload = body.toByteArray()
            val out = ByteArrayOutputStream()
            out.write(0x10)
            out.write(encodeRemaining(payload.size))
            out.write(payload)
            return out.toByteArray()
        }

        private fun buildSubscribe(packetId: Int, topic: String): ByteArray {
            val body = ByteArrayOutputStream()
            body.write((packetId shr 8) and 0xFF)
            body.write(packetId and 0xFF)
            writeUtf(body, topic)
            body.write(0)
            val payload = body.toByteArray()
            val out = ByteArrayOutputStream()
            out.write(0x82)
            out.write(encodeRemaining(payload.size))
            out.write(payload)
            return out.toByteArray()
        }

        override fun stop() {
            if (!stopped.compareAndSet(false, true)) return
            pingFuture?.cancel(false)
            ws?.close()
            ws = null
        }
    }
}
