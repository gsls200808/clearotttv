package com.clearotttv.tv.provider

import org.json.JSONObject
import java.math.BigInteger
import java.net.URL
import java.net.URLEncoder
import java.security.KeyFactory
import java.security.SecureRandom
import java.security.interfaces.RSAPrivateCrtKey
import java.security.spec.RSAPrivateCrtKeySpec
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher

/**
 * 辽宁北斗融媒省台 + 云盛京沈阳台直播流，对应 NestJS src/liaoning/liaoning.service.ts。
 * 省台走官方 tab 目录、version=6 直播鉴权、阿里云 HLS 短签名；沈阳台走云盛京天马目录与兜底地址。
 * 仅移植播放链路与分片代理，不含 EPG。
 * 另外按实际省台频道名把原“沈阳经济”“沈阳公共”显示为“辽宁经济”“辽宁公共”。
 * 上游网络放行依设备/出口而定，405 表示阿里云 WAF 拒绝了当前网络。
 */
class LiaoningProvider : TvProvider {
    companion object {
        private data class Tenant(
            val id: String,
            val label: String,
            val host: String,
            val tabId: Int,
            val streamHosts: List<String>,
        )

        private data class ChannelInfo(
            val tenantId: String,
            val name: String,
            val ysjId: Int? = null,
            val ysjKey: String? = null,
        )

        private data class OauthResult(
            val pullKey: String,
            val referer: String,
            val remainingSeconds: Long,
            val appName: String,
            val streamName: String,
            val streamHost: String,
        )

        data class CatalogProgram(
            val id: String,
            val tenantId: String,
            val name: String,
            val logo: String,
        )

        private data class ChannelRow(
            val id: String,
            val tenantId: String,
            val name: String,
            val logo: String = "",
            val playUrl: String = "",
        )

        private data class TenantCatalog(
            val rows: List<ChannelRow>,
            val expiresAt: Long,
            val retryAt: Long = 0L,
        )

        private data class AuthCache(
            val auth: OauthResult? = null,
            val expiresAt: Long = 0L,
            val retryAt: Long = 0L,
            val error: String = "",
        )

        private val TENANTS = listOf(
            Tenant(
                "liaoning",
                "辽宁省台",
                "bdrm.bdy.lnyun.com.cn",
                3,
                listOf("bdrmtvzb.lnyun.com.cn", "bdrmtvzb-gq.lnyun.com.cn"),
            ),
        )

        private val TENANT_BY_ID = TENANTS.associateBy { it.id }
        private val TENANT_BY_STREAM_HOST: Map<String, Tenant> =
            TENANTS.flatMap { tenant -> tenant.streamHosts.map { it to tenant } }.toMap()

        /**
         * 官方“看电视”页/云盛京接口当前声明的正式频道，白名单避免专题直播间混入。
         * 沈阳台实际来源为云盛京，保留旧 32 位 ID 作为对外 vodId 以兼容已有列表。
         */
        private val CHANNEL_MAP = linkedMapOf(
            "c077b260424404846285cba1e1759280" to ChannelInfo("liaoning", "辽宁卫视"),
            "10d3de0d03c62e85a1a281bbde8b6952" to ChannelInfo("liaoning", "辽宁都市"),
            "918510749a0f319ec12ff695b1c95230" to ChannelInfo("liaoning", "辽宁影视剧"),
            "854e7044de9fef5163ae36fabb72de56" to ChannelInfo("liaoning", "辽宁教育青少"),
            "078ce87dcf5384d51e4655cb962fda18" to ChannelInfo("liaoning", "辽宁生活"),
            "e0bb9a7fd9afa954658bc50d0681cd49" to ChannelInfo("liaoning", "辽宁体育休闲"),
            "8e95535378bd3e5f7494bc23ab1cb117" to ChannelInfo("liaoning", "辽宁北方"),
            "c577efa61117f1ee9687592aa1fd49e8" to ChannelInfo("liaoning", "宜佳购物"),
            "7e29bde4f41ca08642b7fc3ce4eb1ae4" to ChannelInfo("liaoning", "家庭理财"),
            "fe727801ed75369af5252e88f97d0a7b" to ChannelInfo("liaoning", "超高清辽宁卫视"),
            "d447fcc472f14c7f14872d4e26b12d8f" to ChannelInfo("shenyang", "沈阳新闻综合", 3, "xwzh"),
            "eaecc3f39a6e94f2ac6197c229b4cd6b" to ChannelInfo("shenyang", "辽宁经济", 4, "jjpd"),
            "acb1a5713531ac7feb7836b1b4db442c" to ChannelInfo("shenyang", "辽宁公共", 5, "ggpd"),
        )

        private val FIRST_CHANNEL_OF_TENANT: Map<String, String> =
            CHANNEL_MAP.entries.groupBy { it.value.tenantId }
                .mapValues { (_, list) -> list.first().key }

        /** 超高清频道走独立 gq CDN，referer/pullKey 与普通频道不同，分片回源按该频道鉴权 */
        private val SEGMENT_CHANNEL_BY_HOST = mapOf(
            "bdrmtvzb-gq.lnyun.com.cn" to "fe727801ed75369af5252e88f97d0a7b",
        )

        val CHANNELS: List<TvChannel> = CHANNEL_MAP.map { (id, info) ->
            val source = if (info.tenantId == "shenyang") "云盛京" else "北斗融媒"
            TvChannel("liaoning", "liaoning-$id", info.name, source)
        }

        private const val UA = "okhttp/5.3.2"
        private const val YUNSHENGJING_UA =
            "Mozilla/5.0 (Linux; Android 7.1.2) AppleWebKit/537.36"
        private const val YUNSHENGJING_API_BASE =
            "https://app.yunshengjing.com/tenma01ds_tvradio"
        private const val YUNSHENGJING_STREAM_HOST =
            "miku-live-hls-ysj-tv.yunshengjing.com"
        private const val REQUEST_TIMEOUT_MS = 10000
        private const val CATALOG_TTL_MS = 10 * 60 * 1000L
        private const val CATALOG_RETRY_MS = 60 * 1000L
        private const val AUTH_TTL_MS = 10 * 60 * 1000L
        private const val AUTH_RETRY_MS = 5000L
        private const val STREAM_TTL_SECONDS = 30 * 60L
        private const val API_MIN_INTERVAL_MS = 350L
        private const val API_COOLDOWN_MS = 20 * 1000L
        private const val MAX_API_BYTES = 512 * 1024
        private const val MAX_MANIFEST_BYTES = 512 * 1024

        private val CHANNEL_ID_RE = Regex("^[a-f0-9]{32}$")
        private val PULL_KEY_RE = Regex("^[A-Za-z0-9]{1,64}$")
        private val STREAM_NAME_RE = Regex("^[A-Za-z0-9_-]{1,64}$")
        private val REFERER_RE = Regex("^https?://[a-z0-9-]+\\.bdy\\.lnyun\\.com\\.cn/?$")
        private val RANDOM = SecureRandom()

        // 客户端内置配置解码材料（PKCS#1 DER RSA 私钥），用于解开匿名 getOauth 下发的 refer/pullKey
        private const val CLIENT_KEY_B64 =
            "MIIEogIBAAKCAQEApmgjiZZk4bgwp6CVh+OOSWbYp5IcIsK6pnSvzm2KAfLDD1Zo" +
                "yw52xCjiT4rPfWJ2AUHETdnBhLziDFbnhy6ZoSOBfZm4XyXGYZ5URq0HJaMTbTxG" +
                "NsZiCuxTxTJYF1UDConxKaZuOGLHFqvK68DJDBFzcjiyksNlcCViYGVgIXFgGqQ6" +
                "3uQtPCdsT4VCtwhrqafjpiDMp7R2lDs/sn9uBE6eHOuEAS3Etn8C4vZARX+vLPa1" +
                "bOjKyt7wo/wDWxVQFoRQqEdq1HTP08TME9/US3/FT3QWx9g+/LO4QxsgqNjC2iUL" +
                "zfCGrKsQpXMrgdUQ6QkywEFWtM4LheE0l/O5ZwIDAQABAoIBADCcPjlcgha/8BKf" +
                "od7C1hdSIFr/HxH2cYDbmFnEfOqpyFpsIwuiK4aM7ONQiOE3SIKAfEBDqrjEVoJF" +
                "RrgiIEXGsfaHV6kPx15P2o2U0QApHa0szNQGarCHLcdut/YE4vEKr7S7hfoZvM++" +
                "GnZ46CIK3P8SWfPueWzjttOy+Xx7ARb844d7FJlPHukaWlXfF2BMhDKeKidjZ4kq" +
                "VEwLpuo3dRMnCnftCumC0Duzj/DLYG3TGGHmMYoZcaAQafdLuJfUPCwSdf03P3kh" +
                "BK+BrClG19tVcmRs0QkRyf+uxqs86/vAqCIba1kWfitouZ/y4cz/t1CepsRhZ7zP" +
                "UXisgL0CgYEA6YBjHGuClbAThCuSN5edF2jBA1mlF16RLE5jG9sqGxWlvJK00FXX" +
                "rB9Ez9wTym4jrfH5PfkNxPMOZLZLnUx10H4RcJ7MZE0r3TixenfeLnQOFOAiHdgH" +
                "UdN+/z2nqH5NIfFWlfckVcFjNMSvY18p217oMx9oCzTyZBneV5ZKQZ0CgYEAtnDG" +
                "Vk6nUbM4qCHmYz9wgDIBxGxNwG43tBdTMIT7i4LKIhybz/+PQ3J90XU/EOy+X3Je" +
                "r1PV141OX72aVaB4Ay6O6osWNpkv1tjfzItfoyQgLbAYw5dIugBSzVckvmptyu20" +
                "l/6IIoz/OATbb7X5eNelZabu+qbommovZtF7qdMCgYATcGzP4ONuMsptJnN1zVl2" +
                "qXHoJX5pA6ZyWdRGbWiD+LljiZMkBQF/gtrnsxqyr5io0ow9bI6I5vM7zzFcVxE3" +
                "2kb5aT762rHcKOwdlf0ZQPArLL2qXmG9ni3kce2TSXCCcuUSdxC/Uuo/amBvlWyW" +
                "psAOAX9X74B+dOjdwdVMwQKBgGZ2af35CKGq/Uv4VhMxgvaMn0944CYOALzlSLR8" +
                "S2YsG2gTFzM3PXfM6nrj1Xqk67phWmovtG7uDrFYpEAo8p4e3Oc/HEenuyV4AiE3" +
                "uYu/c08VkqLu6UqFefuXUKycy3LoE8A1lLGK7J/CopdX5XeH7X1sxtUBPqvSrTKa" +
                "vlA/AoGAYcljmW/KxmvoRvpUIB5y0l0ZKsKWQgBkZAph3943jtEiSedcPJksd4Mw" +
                "sBdsQ7OTfXitIV0ERx/xM1gXxsMAiDKTCSynqCLHcTF7vYRvapoSrxmgEbxnnyss" +
                "EikDUpm6pBwpZ4S53AdfrGsvQFxKz8aLIkOYzVTCGKs/4WlW1/c="

        private val CLIENT_KEY: RSAPrivateCrtKey by lazy { parsePkcs1Key(CLIENT_KEY_B64) }
        private val RSA_BLOCK_BYTES get() = (CLIENT_KEY.modulus.bitLength() + 7) / 8

        private val catalogCache = ConcurrentHashMap<String, TenantCatalog>()
        private val authCache = ConcurrentHashMap<String, AuthCache>()

        @Volatile
        private var lastApiAt = 0L

        @Volatile
        private var apiCooldownUntil = 0L

        private fun hostOf(u: URL): String =
            u.host.orEmpty().substringBefore(':').lowercase()

        private fun isYunshengjingStreamHost(hostname: String): Boolean {
            val host = hostname.lowercase()
            return host == YUNSHENGJING_STREAM_HOST ||
                host == "cloudvdn.com" ||
                host.endsWith(".cloudvdn.com")
        }

        private fun normalizeLogo(raw: String): String {
            val trimmed = raw.trim()
            return if (trimmed.startsWith("http://", ignoreCase = true)) {
                "https://" + trimmed.substring("http://".length)
            } else {
                trimmed
            }
        }

        /** 解析 PKCS#1 DER 的 RSAPrivateKey（Android 4.3 的 KeyFactory 不接受裸 PKCS#1） */
        private fun derValue(bytes: ByteArray, start: Int): Pair<ByteArray, Int> {
            var pos = start
            if (bytes[pos].toInt() != 0x02) throw RuntimeException("北斗融媒私钥格式错误")
            pos++
            var len = bytes[pos++].toInt() and 0xFF
            if (len and 0x80 != 0) {
                val count = len and 0x7F
                len = 0
                repeat(count) { len = (len shl 8) or (bytes[pos++].toInt() and 0xFF) }
            }
            val value = bytes.copyOfRange(pos, pos + len)
            return value to (pos + len)
        }

        private fun parsePkcs1Key(b64: String): RSAPrivateCrtKey {
            val bytes = HttpUtil.b64Decode(b64)
            var pos = 0
            if (bytes[pos++].toInt() != 0x30) throw RuntimeException("北斗融媒私钥格式错误")
            var seqLen = bytes[pos++].toInt() and 0xFF
            if (seqLen and 0x80 != 0) {
                val count = seqLen and 0x7F
                seqLen = 0
                repeat(count) { seqLen = (seqLen shl 8) or (bytes[pos++].toInt() and 0xFF) }
            }
            val values = ArrayList<BigInteger>(9)
            repeat(9) {
                val (v, next) = derValue(bytes, pos)
                pos = next
                values.add(BigInteger(1, v))
            }
            // version, n, e, d, p, q, dP, dQ, qInv
            return KeyFactory.getInstance("RSA")
                .generatePrivate(
                    RSAPrivateCrtKeySpec(
                        values[1], values[2], values[3], values[4], values[5],
                        values[6], values[7], values[8],
                    ),
                ) as RSAPrivateCrtKey
        }

        private fun decryptValue(value: Any?): String {
            val raw = value as? String ?: throw RuntimeException("直播鉴权密文格式错误")
            if (!Regex("^[A-Za-z0-9+/]+={0,2}$").matches(raw)) {
                throw RuntimeException("直播鉴权密文格式错误")
            }
            val encrypted = try {
                HttpUtil.b64Decode(raw)
            } catch (e: Exception) {
                throw RuntimeException("直播鉴权密文格式错误")
            }
            if (encrypted.size != RSA_BLOCK_BYTES) throw RuntimeException("直播鉴权密文格式错误")
            // 按客户端协议解出 RSA 块后，完整验证 PKCS#1 v1.5 的 00 02 PS 00 填充
            val cipher = Cipher.getInstance("RSA/ECB/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, CLIENT_KEY)
            val block = cipher.doFinal(encrypted)
            var separator = -1
            for (i in 2 until block.size) {
                if (block[i].toInt() == 0) {
                    separator = i
                    break
                }
            }
            if (block[0].toInt() != 0 || block[1].toInt() != 2 ||
                separator < 10 || separator == block.size - 1
            ) {
                throw RuntimeException("直播鉴权解码失败")
            }
            return String(block, separator + 1, block.size - separator - 1, Charsets.UTF_8)
        }

        /** 在频道 ID 四个位置插入同一随机数字，再计算带时间戳的摘要（authVersion=6） */
        fun createOauthSign(channelId: String, now: Long = System.currentTimeMillis()): String {
            if (!CHANNEL_ID_RE.matches(channelId)) throw RuntimeException("北斗融媒频道 ID 无效")
            val seconds = now / 1000L
            if (seconds < 1) throw RuntimeException("鉴权时间无效")
            val digit = RANDOM.nextInt(10)
            val a = 1 + RANDOM.nextInt(2)
            val b = a + 1 + RANDOM.nextInt(4 - a)
            val c = b + 1 + RANDOM.nextInt(6 - b)
            val d = c + 1 + RANDOM.nextInt(9 - c)
            val sb = StringBuilder(channelId.length + 4)
            var last = 0
            for (pos in intArrayOf(a, b, c, d)) {
                sb.append(channelId, last, pos).append(digit)
                last = pos
            }
            sb.append(channelId, last, channelId.length)
            val digest = HttpUtil.md5Hex(HttpUtil.sha256Hex(sb.toString()) + seconds).uppercase()
            return HttpUtil.b64Encode("$digit$a$b$c$d$seconds".toByteArray(Charsets.UTF_8)) + digest
        }

        private fun decodeOauth(payload: JSONObject, allowedHosts: List<String>): OauthResult {
            val data = when (val raw = payload.opt("data")) {
                is String -> try { JSONObject(raw) } catch (e: Exception) { throw RuntimeException("直播鉴权 CDN 不匹配") }
                is JSONObject -> raw
                else -> throw RuntimeException("直播鉴权 CDN 不匹配")
            }
            val domain = data.optString("domain").trim()
            if (payload.optInt("code", -1) != 200 || domain !in allowedHosts) {
                throw RuntimeException("直播鉴权 CDN 不匹配")
            }
            val remaining = when (val raw = data.opt("referTimeOut")) {
                is Number -> raw.toDouble()
                is String -> raw.trim().toDoubleOrNull() ?: 0.0
                else -> 0.0
            }
            if (!remaining.isFinite() || remaining <= 0.0) throw RuntimeException("直播鉴权已过期")
            val streamName = data.optString("streamName").trim()
            if (!STREAM_NAME_RE.matches(streamName)) throw RuntimeException("直播流名称格式错误")
            val appName = data.optString("appName").trim()
            if (!STREAM_NAME_RE.matches(appName)) throw RuntimeException("直播应用名称格式错误")
            val pullKey = decryptValue(data.opt("pullKey"))
            val refer = decryptValue(data.opt("refer"))
            if (!PULL_KEY_RE.matches(pullKey)) throw RuntimeException("直播拉流密钥格式错误")
            val referer = if (refer.startsWith("http://") || refer.startsWith("https://")) refer else "http://$refer"
            if (!REFERER_RE.matches(referer)) throw RuntimeException("直播 Referer 格式错误")
            return OauthResult(
                pullKey = pullKey,
                referer = referer,
                remainingSeconds = remaining.toLong(),
                appName = appName,
                streamName = streamName,
                streamHost = domain,
            )
        }

        fun signStreamUrl(rawUrl: String, tenantId: String, pullKey: String, now: Long = System.currentTimeMillis()): String {
            val tenant = TENANT_BY_ID[tenantId] ?: throw RuntimeException("未知北斗融媒租户")
            val u = try {
                URL(rawUrl.trim())
            } catch (e: Exception) {
                throw RuntimeException("播放地址不是该北斗融媒租户的 HTTPS HLS")
            }
            val path = u.path ?: ""
            if (u.protocol != "https" || hostOf(u) !in tenant.streamHosts ||
                !path.endsWith(".m3u8", ignoreCase = true)
            ) {
                throw RuntimeException("播放地址不是该北斗融媒租户的 HTTPS HLS")
            }
            if (pullKey.isEmpty()) throw RuntimeException("北斗融媒拉流密钥为空")
            val expires = now / 1000L + STREAM_TTL_SECONDS
            val digest = HttpUtil.md5Hex("$path-$expires-0-0-$pullKey")
            val authKey = "$expires-0-0-$digest"
            val query = u.query.orEmpty()
            val parts = ArrayList<String>()
            var hasAuthKey = false
            if (query.isNotEmpty()) {
                for (p in query.split('&')) {
                    if (p.startsWith("auth_key=")) {
                        parts.add("auth_key=$authKey")
                        hasAuthKey = true
                    } else {
                        parts.add(p)
                    }
                }
            }
            if (!hasAuthKey) parts.add("auth_key=$authKey")
            return URL(u.protocol, u.host, u.port, path + "?" + parts.joinToString("&")).toString()
        }

        private fun apiHeaders(tenant: Tenant): Map<String, String> = mapOf(
            "User-Agent" to UA,
            "backos" to "phone",
            "Referer" to "https://${tenant.host}",
            "Accept" to "application/json",
        )

        /** 官方对短时并发敏感（429），串行并留出最小请求间隔 */
        @Synchronized
        private fun requestJson(
            url: String,
            tenant: Tenant,
            method: String = "GET",
            timeoutMs: Int = REQUEST_TIMEOUT_MS,
        ): JSONObject {
            if (System.currentTimeMillis() < apiCooldownUntil) {
                throw RuntimeException("官方接口 429 限流冷却中")
            }
            val wait = API_MIN_INTERVAL_MS - (System.currentTimeMillis() - lastApiAt)
            if (wait > 0) Thread.sleep(wait)
            lastApiAt = System.currentTimeMillis()

            var res = HttpUtil.request(url, method, apiHeaders(tenant), null, timeoutMs, false)
            if (res.status == 429) {
                Thread.sleep(2000)
                lastApiAt = System.currentTimeMillis()
                res = HttpUtil.request(url, method, apiHeaders(tenant), null, timeoutMs, false)
                if (res.status == 429) {
                    apiCooldownUntil = System.currentTimeMillis() + API_COOLDOWN_MS
                }
            }
            if (res.status == 405) throw RuntimeException("HTTP 405（官方拒绝了这台服务器所在的网络）")
            if (res.status !in 200..299) throw RuntimeException("HTTP ${res.status}")
            if (res.body.size > MAX_API_BYTES) throw RuntimeException("北斗融媒响应过大")
            val payload = try {
                JSONObject(res.text())
            } catch (e: Exception) {
                throw RuntimeException("上游响应不是 JSON")
            }
            if (payload.optInt("code", -1) != 200) {
                throw RuntimeException(payload.optString("msg").ifEmpty { "接口状态 ${payload.opt("code")}" })
            }
            return payload
        }

        private fun parsePageConfig(raw: Any?): JSONObject? = when (raw) {
            is JSONObject -> raw
            is String -> try { JSONObject(raw) } catch (e: Exception) { null }
            else -> null
        }

        /** 从一个 tab 响应中提取正式电视节目 */
        private fun normalizePrograms(payload: JSONObject, tenantId: String): List<CatalogProgram> {
            val tenant = TENANT_BY_ID[tenantId] ?: return emptyList()
            val data = payload.optJSONArray("data") ?: return emptyList()
            val out = ArrayList<CatalogProgram>()
            val seen = HashSet<String>()
            for (i in 0 until data.length()) {
                val page = data.optJSONObject(i) ?: continue
                if (page.optInt("type", -1) != 22) continue
                val programs = parsePageConfig(page.opt("config"))?.optJSONArray("programs") ?: continue
                for (j in 0 until programs.length()) {
                    val program = programs.optJSONObject(j) ?: continue
                    val id = program.optString("id").trim()
                    val ch = CHANNEL_MAP[id] ?: continue
                    if (ch.tenantId != tenant.id || !seen.add(id)) continue
                    out.add(
                        CatalogProgram(
                            id = id,
                            tenantId = tenant.id,
                            name = ch.name,
                            logo = normalizeLogo(program.optString("cover")),
                        ),
                    )
                }
            }
            return out
        }

        /** 解析云盛京 TV 接口响应，按白名单顺序映射回现有沈阳台频道 ID */
        private fun normalizeYunshengjingRows(payload: JSONObject): List<ChannelRow> {
            val items = payload.optJSONObject("data")?.optJSONArray("channel_info") ?: return emptyList()
            val rows = ArrayList<ChannelRow>()
            for ((oldId, meta) in CHANNEL_MAP) {
                if (meta.tenantId != "shenyang") continue
                var item: JSONObject? = null
                for (i in 0 until items.length()) {
                    val entry = items.optJSONObject(i) ?: continue
                    val idRaw = entry.opt("id")
                    val entryId = when (idRaw) {
                        is Number -> idRaw.toInt()
                        is String -> idRaw.trim().toIntOrNull()
                        else -> null
                    }
                    val key = entry.optString("stream_key").trim()
                    if ((meta.ysjId != null && entryId == meta.ysjId) ||
                        (meta.ysjKey != null && key == meta.ysjKey)
                    ) {
                        item = entry
                        break
                    }
                }
                if (item == null) continue
                val rawUrl = item.optString("m3u8").trim()
                val url = try {
                    URL(rawUrl)
                } catch (e: Exception) {
                    continue
                }
                val path = url.path ?: ""
                if (url.protocol != "https" || hostOf(url) != YUNSHENGJING_STREAM_HOST ||
                    !path.endsWith(".m3u8", ignoreCase = true)
                ) {
                    continue
                }
                val markImg = item.optString("mark_img")
                val rawLogo = if (markImg.isNotEmpty()) markImg else item.optString("mark_thumb")
                rows.add(
                    ChannelRow(
                        id = oldId,
                        tenantId = "shenyang",
                        name = meta.name,
                        logo = normalizeLogo(rawLogo),
                        playUrl = url.toString(),
                    ),
                )
            }
            return rows
        }

        private fun fetchYunshengjingRows(): List<ChannelRow> {
            val res = HttpUtil.request(
                "$YUNSHENGJING_API_BASE/Apphome/home?channel_type=1",
                "GET",
                mapOf(
                    "User-Agent" to YUNSHENGJING_UA,
                    "Accept" to "application/json",
                    "lang" to "zh-cn",
                ),
                null,
                REQUEST_TIMEOUT_MS,
                false,
            )
            if (res.status !in 200..299) throw RuntimeException("HTTP ${res.status}")
            val payload = try {
                JSONObject(res.text())
            } catch (e: Exception) {
                throw RuntimeException("云盛京响应不是 JSON")
            }
            if (payload.optInt("code", -1) != 200) {
                throw RuntimeException(payload.optString("msg").ifEmpty { "云盛京接口状态 ${payload.opt("code")}" })
            }
            val rows = normalizeYunshengjingRows(payload)
            if (rows.isEmpty()) throw RuntimeException("沈阳台接口没有匹配到正式频道")
            return rows
        }

        /** 只接受 playableType=live 及对应租户 CDN 上的 HTTPS HLS */
        fun playableStreamOf(payload: JSONObject, tenantId: String): String {
            val tenant = TENANT_BY_ID[tenantId] ?: return ""
            if (payload.optInt("code", -1) != 200) return ""
            val data = payload.optJSONObject("data") ?: return ""
            if (data.optString("playableType").trim() != "live") return ""
            val raw = parsePageConfig(data.opt("playableUrl"))?.optString("m3u8", "").orEmpty().trim()
            return try {
                val u = URL(raw)
                if (u.protocol == "https" && hostOf(u) in tenant.streamHosts &&
                    (u.path ?: "").endsWith(".m3u8", ignoreCase = true)
                ) {
                    u.toString()
                } else {
                    ""
                }
            } catch (e: Exception) {
                ""
            }
        }

        private fun fetchTenantRows(tenantId: String): List<ChannelRow> {
            if (tenantId == "shenyang") return fetchYunshengjingRows()
            val tenant = TENANT_BY_ID[tenantId] ?: throw RuntimeException("未知北斗融媒租户：$tenantId")
            val base = "https://${tenant.host}/cloud/apis"
            val page = requestJson("$base/facade/app/tab/page?tabId=${tenant.tabId}", tenant)
            val programs = normalizePrograms(page, tenant.id)
            if (programs.isEmpty()) throw RuntimeException("${tenant.label}“看电视”页没有匹配到正式频道")
            // getPlayableUrl 已强限流（429），这里只读频道列表；播放地址按需由 getOauth 推导
            return programs.map { program ->
                ChannelRow(
                    id = program.id,
                    tenantId = program.tenantId,
                    name = program.name,
                    logo = program.logo,
                )
            }
        }

        @Synchronized
        private fun cachedTenantCatalog(tenantId: String): TenantCatalog {
            if (tenantId != "shenyang" && !TENANT_BY_ID.containsKey(tenantId)) {
                throw RuntimeException("未知北斗融媒租户：$tenantId")
            }
            val now = System.currentTimeMillis()
            val cached = catalogCache[tenantId]
            if (cached != null && (cached.expiresAt > now || cached.retryAt > now)) return cached
            return try {
                val rows = fetchTenantRows(tenantId)
                if (rows.isEmpty() && cached != null && cached.rows.isNotEmpty()) {
                    catalogCache[tenantId] = cached.copy(retryAt = now + CATALOG_RETRY_MS)
                    cached.copy(retryAt = now + CATALOG_RETRY_MS)
                } else {
                    val fresh = TenantCatalog(rows, now + CATALOG_TTL_MS)
                    catalogCache[tenantId] = fresh
                    fresh
                }
            } catch (e: Exception) {
                if (cached == null) throw e
                val stale = cached.copy(retryAt = now + CATALOG_RETRY_MS)
                catalogCache[tenantId] = stale
                stale
            }
        }

        @Synchronized
        private fun cachedTenantAuth(tenant: Tenant, channelId: String): OauthResult {
            val now = System.currentTimeMillis()
            val cached = authCache[channelId]
            val cachedAuth = cached?.auth
            if (cached != null && cachedAuth != null && cached.expiresAt > now) return cachedAuth
            if (cached != null && cached.retryAt > now) {
                throw RuntimeException(cached.error.ifEmpty { "鉴权暂不可用" })
            }
            return try {
                val base = "https://${tenant.host}/cloud/apis"
                val sign = createOauthSign(channelId, now)
                val params = "domainId=" + URLEncoder.encode(channelId, "UTF-8") +
                    "&version=6&sign=" + URLEncoder.encode(sign, "UTF-8")
                val payload = requestJson("$base/live/api/domain/getOauth?$params", tenant, method = "POST")
                val auth = decodeOauth(payload, tenant.streamHosts)
                // referTimeOut 为剩余秒数，提前 30 秒刷新并至多缓存 10 分钟
                val ttl = Math.max(0L, Math.min(AUTH_TTL_MS, auth.remainingSeconds * 1000L - 30000L))
                authCache[channelId] = AuthCache(auth, System.currentTimeMillis() + ttl)
                auth
            } catch (e: Exception) {
                authCache[channelId] = AuthCache(retryAt = System.currentTimeMillis() + AUTH_RETRY_MS, error = e.message ?: "鉴权失败")
                throw e
            }
        }

        private fun parseChannelId(vodId: String?): String {
            val raw = vodId?.trim().orEmpty()
            val id = if (raw.startsWith("liaoning-")) raw.substring("liaoning-".length) else raw
            val normalized = id.lowercase()
            return if (CHANNEL_ID_RE.matches(normalized) && CHANNEL_MAP.containsKey(normalized)) normalized else ""
        }

        private fun rewriteManifest(text: String, baseUrl: String, upstreamFinalUrl: String): String {
            val segBase = "$baseUrl/api/liaoning/seg?u="
            val bParam = "&b=" + HttpUtil.b64UrlEncode(baseUrl.toByteArray(Charsets.UTF_8))
            return text.split(Regex("\r?\n")).joinToString("\n") { line ->
                val t = line.trim()
                if (t.isEmpty()) {
                    line
                } else if (t.startsWith("#")) {
                    Regex("URI=\"([^\"]+)\"").replace(line) { m ->
                        val uri = m.groupValues[1]
                        if (uri.startsWith("data:", ignoreCase = true)) {
                            m.value
                        } else {
                            try {
                                val abs = URL(URL(upstreamFinalUrl), uri).toString()
                                "URI=\"$segBase${HttpUtil.b64UrlEncode(abs.toByteArray(Charsets.UTF_8))}$bParam\""
                            } catch (e: Exception) {
                                m.value
                            }
                        }
                    }
                } else {
                    try {
                        val abs = URL(URL(upstreamFinalUrl), t).toString()
                        "$segBase${HttpUtil.b64UrlEncode(abs.toByteArray(Charsets.UTF_8))}$bParam"
                    } catch (e: Exception) {
                        line
                    }
                }
            }
        }

        private fun mediaHeaders(userAgent: String, referer: String): Map<String, String> {
            val headers = LinkedHashMap<String, String>()
            headers["User-Agent"] = userAgent
            if (referer.isNotEmpty()) headers["Referer"] = referer
            headers["Accept"] = "*/*"
            return headers
        }

        private fun requestMedia(
            url: String,
            userAgent: String,
            referer: String,
            timeoutMs: Int,
            maxRedirects: Int,
        ): HttpUtil.Response {
            var cur = url
            for (i in 0..maxRedirects) {
                val res = HttpUtil.request(cur, "GET", mediaHeaders(userAgent, referer), null, timeoutMs, false)
                val loc = res.header("Location")
                if (res.status in arrayOf(301, 302, 303, 307, 308) && !loc.isNullOrEmpty() && i < maxRedirects) {
                    cur = HttpUtil.resolveUrl(cur, loc)
                    continue
                }
                return res.copy(finalUrl = cur)
            }
            throw RuntimeException("北斗融媒媒体重定向次数过多")
        }
    }

    override val module: String = "liaoning"

    override fun getPlaylist(baseUrl: String, params: Map<String, String>): PlaylistResult {
        val channelId = parseChannelId(params["vodId"])
        if (channelId.isEmpty()) throw ApiError(404, "辽宁频道引用无效")
        val info = CHANNEL_MAP[channelId] ?: throw ApiError(404, "辽宁频道引用无效")
        return try {
            val url: String
            val referer: String
            if (info.tenantId == "shenyang") {
                var row: ChannelRow? = null
                try {
                    row = cachedTenantCatalog("shenyang").rows.firstOrNull { it.id == channelId }
                } catch (ignored: Exception) {
                    // 目录接口临时不可用时，沈阳台仍可用已知 stream_key 直接播放
                }
                val fallbackKey = info.ysjKey?.takeIf { it.isNotEmpty() }
                    ?: throw ApiError(404, "辽宁频道缺少播放标识")
                url = row?.playUrl?.takeIf { it.isNotEmpty() }
                    ?: "https://$YUNSHENGJING_STREAM_HOST/ysj-tv/$fallbackKey.m3u8"
                referer = ""
            } else {
                val tenant = TENANT_BY_ID[info.tenantId] ?: throw ApiError(404, "未知北斗融媒租户")
                val rows = cachedTenantCatalog(tenant.id).rows
                val row = rows.firstOrNull { it.id == channelId }
                    ?: throw ApiError(404, "${tenant.label}频道当前不在官方电视列表中")
                val auth = cachedTenantAuth(tenant, channelId)
                val streamUrl = "https://${auth.streamHost}/${auth.appName}/${auth.streamName}.m3u8"
                url = signStreamUrl(streamUrl, tenant.id, auth.pullKey)
                referer = auth.referer
            }
            val host = try {
                hostOf(URL(url))
            } catch (e: Exception) {
                ""
            }
            val userAgent = if (isYunshengjingStreamHost(host)) YUNSHENGJING_UA else UA
            val res = requestMedia(url, userAgent, referer, REQUEST_TIMEOUT_MS, 3)
            if (res.status !in 200..299) throw RuntimeException("upstream playlist ${res.status}")
            val text = res.text()
            if (!text.trimStart().startsWith("#EXTM3U")) throw RuntimeException("upstream playlist invalid")
            PlaylistResult.M3u8(
                rewriteManifest(text, baseUrl, res.finalUrl.ifEmpty { url }),
            )
        } catch (e: ApiError) {
            throw e
        } catch (e: Exception) {
            throw ApiError(502, "辽宁直播链接请求失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    override fun getSegment(params: Map<String, String>, range: String?): SegmentResult {
        val encoded = params["u"]
        if (encoded.isNullOrEmpty()) throw ApiError(403, "missing url")
        val urlText = String(HttpUtil.b64UrlDecode(encoded), Charsets.UTF_8)
        val u = try {
            URL(urlText)
        } catch (e: Exception) {
            throw ApiError(403, "invalid url")
        }
        if (u.protocol != "https") throw ApiError(403, "invalid url")
        return try {
            val host = hostOf(u)
            val userAgent: String
            val referer: String
            if (isYunshengjingStreamHost(host)) {
                userAgent = YUNSHENGJING_UA
                referer = ""
            } else {
                val tenant = TENANT_BY_STREAM_HOST[host]
                    ?: throw ApiError(403, "host not allowed")
                val channelId = SEGMENT_CHANNEL_BY_HOST[host]
                    ?: FIRST_CHANNEL_OF_TENANT[tenant.id].orEmpty()
                val auth = cachedTenantAuth(tenant, channelId)
                userAgent = UA
                referer = auth.referer
            }
            val res = requestMedia(u.toString(), userAgent, referer, 15000, 3)
            if (res.status !in 200..299) throw RuntimeException("upstream segment ${res.status}")
            val ct = res.header("Content-Type").orEmpty().lowercase()
            val prefix = String(res.body, 0, minOf(7, res.body.size), Charsets.UTF_8)
            if (ct.contains("mpegurl") || ct.contains("m3u8") || prefix == "#EXTM3U") {
                val base = params["b"]?.let {
                    try { String(HttpUtil.b64UrlDecode(it), Charsets.UTF_8) } catch (e: Exception) { "" }
                }.orEmpty()
                val body = if (base.isNotEmpty()) {
                    rewriteManifest(res.text(), base, res.finalUrl.ifEmpty { u.toString() })
                        .toByteArray(Charsets.UTF_8)
                } else {
                    res.body
                }
                SegmentResult(200, body, null, "application/vnd.apple.mpegurl; charset=utf-8")
            } else {
                SegmentRange.slice(res.body, range)
            }
        } catch (e: ApiError) {
            throw e
        } catch (e: Exception) {
            throw ApiError(502, "辽宁直播分片请求失败：${e.message ?: e.javaClass.simpleName}")
        }
    }
}
