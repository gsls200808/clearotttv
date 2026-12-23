package com.clearotttv.tv.provider

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URL
import java.security.KeyFactory
import java.security.SecureRandom
import java.security.spec.X509EncodedKeySpec
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

data class TianjinChannel(val ref: String, val channelId: String, val name: String)

/** 天津广电（津云 WiseTV），对应 NestJS src/tianjin/tianjin.service.ts */
class TianjinProvider : TvProvider {
    companion object {
        private val SOURCE = listOf(
            TianjinChannel("tianjin-satellite", "30001110000000000000000000000698", "天津卫视"),
            TianjinChannel("tianjin-news", "30001110000000000000000000000699", "天津新闻"),
            TianjinChannel("tianjin-arts", "30001110000000000000000000000700", "天津文艺"),
            TianjinChannel("tianjin-film", "30001110000000000000000000000701", "天津影视"),
            TianjinChannel("tianjin-city", "30001110000000000000000000000702", "天津都市"),
            TianjinChannel("tianjin-sports", "30001110000000000000000000000692", "天津体育"),
            TianjinChannel("tianjin-education", "30001110000000000000000000000693", "天津教育"),
        )

        val CHANNELS = SOURCE.map { TvChannel("tianjin", it.ref, it.name, "天津广电") }

        private const val BUNDLE_ID = "cn.com.enorth.jinyun"
        private const val API_ROOT = "https://jyapi2.wisetv.com.cn:8684/v3"
        private const val PUBLIC_KEY_API = "$API_ROOT/fdl/crypt/getWise4PK"
        private const val SIGN_API = "$API_ROOT/fdl/crypt/getWise4Url"
        private const val API_UA = "okhttp/4.9.3"
        private const val MEDIA_UA = API_UA

        private const val DEFAULT_AK = "HyQuy347BBv9En+0VZ8ToA=="
        private const val DEFAULT_SK = "CQNRW8hsdrKKwHr1ofFgdw=="
        private const val DEFAULT_3DES_KEY = "298826ae269c0ba92bc6b7fb"

        private val DEVICE_ID = ByteArray(8).let { bytes ->
            SecureRandom().nextBytes(bytes)
            HttpUtil.hex(bytes)
        }

        private const val PUBLIC_KEY_TTL_MS = 60 * 60 * 1000L
        private const val SIGN_REFRESH_MS = 7 * 60 * 1000L
        private const val SIGN_RETRY_MS = 10 * 1000L
        private const val SIGN_HARD_TTL_MS = 570000L
        private const val SESSION_IDLE_MS = 60 * 1000L
        private const val FORCE_RESIGN_GAP_MS = 15 * 1000L
        private const val FAILURE_COOLDOWN_MS = 5 * 1000L
        private const val MAX_API_BYTES = 256 * 1024
        private const val MAX_MANIFEST_BYTES = 512 * 1024
        private const val SEGMENT_CACHE_TTL_MS = 120 * 1000L

        private val CHANNEL_ID_RE = Regex("^\\d{32}$")
        private val SESSION_KEY_RE = Regex("^[0-9a-f]{8}$")
        private val MEDIA_HOST_RE = Regex("^live(?:\\d{1,2}|-[a-z0-9]{1,16})?\\.wisetv\\.com\\.cn$")
        private val MEDIA_PATH_RE = Regex("^(?:/[A-Za-z0-9_-]{1,96}){1,4}\\.(?:m3u8|ts)$")
        private val HEX_RE = Regex("^[0-9a-f]+$", RegexOption.IGNORE_CASE)
        private val RANDOM = SecureRandom()
    }

    override val module: String = "tianjin"

    private data class CacheEntry(val buf: ByteArray, val exp: Long)
    private data class SignatureEntry(
        val url: String,
        val refreshAt: Long,
        val hardExpiresAt: Long,
        var retryAt: Long,
    )
    private data class SessionEntry(val entryUrl: String, val mediaUrl: String, var okAt: Long)
    private data class FailureEntry(val error: Throwable, val until: Long)
    private data class HlsPlaylist(val text: String, val url: String)
    private data class Resolved(val url: String, val playlist: HlsPlaylist)

    private val segmentCache = ConcurrentHashMap<String, CacheEntry>()
    private val signatures = ConcurrentHashMap<String, SignatureEntry>()
    private val sessions = ConcurrentHashMap<String, SessionEntry>()
    private val failures = ConcurrentHashMap<String, FailureEntry>()
    private val forcedAt = ConcurrentHashMap<String, Long>()

    @Volatile
    private var publicKey: String? = null

    @Volatile
    private var publicKeyExpiresAt: Long = 0L

    private fun resolveChannel(vodId: String?): TianjinChannel? {
        if (vodId.isNullOrEmpty()) return null
        return SOURCE.firstOrNull { it.ref == vodId || it.channelId == vodId }
    }

    private fun wiseHeaders(): Map<String, String> = mapOf(
        "ak" to DEFAULT_AK,
        "sk" to DEFAULT_SK,
        "authorization" to "",
        "imei" to DEVICE_ID,
        "x-appcode" to "1",
        "x-appversion" to "1.0",
        "x-bindarea" to "",
        "x-bindcp" to "",
        "x-bindid" to "",
        "x-deviceid" to DEVICE_ID,
        "x-phoneno" to "",
        "x-phonever" to "sdk_gphone_arm64",
        "x-platform" to "Android",
        "x-sysver" to "11",
        "x-userid" to "",
        "User-Agent" to API_UA,
    )

    private fun cipherKeyBytes(value: String): ByteArray {
        val key = value.toByteArray(Charsets.UTF_8)
        if (key.size != 24) throw RuntimeException("津云 3DES 密钥必须正好 24 字节")
        return key
    }

    private fun tripleDes(value: ByteArray, key: ByteArray, decrypt: Boolean): ByteArray {
        val cipher = Cipher.getInstance("DESede/ECB/PKCS5Padding")
        val mode = if (decrypt) Cipher.DECRYPT_MODE else Cipher.ENCRYPT_MODE
        cipher.init(mode, SecretKeySpec(key, "DESede"))
        return cipher.doFinal(value)
    }

    /** App 在 3DES 外层对 hex 串做 2 字节（4 个字符）循环移位：发出去左移，收回来右移 */
    private fun rotateHex(value: String, forward: Boolean): String =
        if (forward) {
            value.substring(4) + value.substring(0, 4)
        } else {
            value.substring(value.length - 4) + value.substring(0, value.length - 4)
        }

    private fun createSessionKey(): String {
        val bytes = ByteArray(8)
        RANDOM.nextBytes(bytes)
        val chars = "0123456789abcdef"
        val sb = StringBuilder(8)
        for (b in bytes) sb.append(chars[b.toInt() and 0x0f])
        return sb.toString()
    }

    private fun rsaEncryptChunks(plain: ByteArray, publicKeyPem: String): ByteArray {
        val pem = publicKeyPem
            .replace("-----BEGIN PUBLIC KEY-----", "")
            .replace("-----END PUBLIC KEY-----", "")
            .replace(Regex("\\s+"), "")
        val key = KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(HttpUtil.b64Decode(pem)))
        val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val out = ByteArrayOutputStream()
        var offset = 0
        while (offset < plain.size) {
            val len = minOf(64, plain.size - offset)
            out.write(cipher.doFinal(plain, offset, len))
            offset += len
        }
        return out.toByteArray()
    }

    private fun encryptWiseRequest(
        channelId: String,
        publicKeyPem: String,
        cipherKey: String,
        sessionKey: String,
    ): String {
        if (!CHANNEL_ID_RE.matches(channelId)) throw RuntimeException("津云频道 ID 格式无效")
        if (!SESSION_KEY_RE.matches(sessionKey)) throw RuntimeException("津云会话键格式无效")
        val plaintext = "$BUNDLE_ID|$sessionKey|$channelId".toByteArray(Charsets.UTF_8)
        val rsaBase64 = HttpUtil.b64Encode(rsaEncryptChunks(plaintext, publicKeyPem))
        val encrypted = tripleDes(rsaBase64.toByteArray(Charsets.UTF_8), cipherKeyBytes(cipherKey), false)
        return rotateHex(HttpUtil.hex(encrypted), true)
    }

    private fun decryptWiseUrl(value: String, cipherKey: String, sessionKey: String): String {
        if (!HEX_RE.matches(value) || value.length % 16 != 0) {
            throw RuntimeException("津云签发接口返回了无效的加密地址")
        }
        val outer = tripleDes(HttpUtil.hexToBytes(rotateHex(value, false)), cipherKeyBytes(cipherKey), true)
        val innerHex = String(outer, Charsets.UTF_8)
        if (!HEX_RE.matches(innerHex) || innerHex.length % 16 != 0) {
            throw RuntimeException("内层不是 hex")
        }
        val session = sessionKey.toByteArray(Charsets.UTF_8)
        val key = ByteArray(session.size * 3)
        for (i in 0 until 3) System.arraycopy(session, 0, key, i * session.size, session.size)
        val plain = tripleDes(HttpUtil.hexToBytes(innerHex), key, true)
        return String(plain, Charsets.UTF_8)
    }

    private fun officialMediaUrl(raw: String): String {
        val u = try {
            URL(raw.trim())
        } catch (e: Exception) {
            throw ApiError(403, "津云返回了无效媒体地址")
        }
        val defaultPort = if (u.protocol == "http") 80 else 443
        if (u.protocol != "http" && u.protocol != "https") throw ApiError(403, "津云返回了无效媒体地址")
        if (!u.userInfo.isNullOrEmpty() || !u.ref.isNullOrEmpty()) throw ApiError(403, "津云返回了无效媒体地址")
        if (u.port != -1 && u.port != defaultPort) throw ApiError(403, "津云返回了无效媒体地址")
        val host = u.host?.lowercase() ?: throw ApiError(403, "津云返回了无效媒体地址")
        if (!MEDIA_HOST_RE.matches(host)) throw ApiError(403, "津云返回了非官方媒体地址")
        val path = u.path ?: ""
        if (Regex("%2f|%5c", RegexOption.IGNORE_CASE).containsMatchIn(path)) {
            throw ApiError(403, "津云返回了非官方媒体地址")
        }
        if (!MEDIA_PATH_RE.matches(path)) throw ApiError(403, "津云返回了非官方媒体地址")
        return u.toString()
    }

    private fun officialHlsUrl(raw: String): String {
        val href = officialMediaUrl(raw)
        val path = try {
            URL(href).path ?: ""
        } catch (e: Exception) {
            ""
        }
        if (!path.endsWith(".m3u8")) throw ApiError(403, "津云返回的不是 HLS 入口")
        return href
    }

    private fun postApi(url: String, body: String?, label: String, timeoutMs: Int): JSONObject {
        val headers = wiseHeaders() + ("content-type" to "application/x-www-form-urlencoded")
        val res = HttpUtil.request(
            url,
            method = "POST",
            headers = headers,
            body = body?.toByteArray(Charsets.UTF_8),
            timeoutMs = timeoutMs,
        )
        if (res.body.size > MAX_API_BYTES) throw RuntimeException("${label}响应过大")
        val text = res.text()
        val payload = try {
            JSONObject(text)
        } catch (e: Exception) {
            throw RuntimeException("${label}返回的不是 JSON（HTTP ${res.status}）")
        }
        val code = payload.opt("code")?.toString()?.toIntOrNull() ?: -1
        if (res.status !in 200..299 || code != 200) {
            val msg = payload.optString("message", "").ifEmpty { "HTTP ${res.status}" }.take(80)
            throw RuntimeException("${label}失败：$msg")
        }
        return payload
    }

    @Synchronized
    private fun publicKeyFor(timeoutMs: Int): String {
        val now = System.currentTimeMillis()
        publicKey?.let { if (publicKeyExpiresAt > now) return it }
        val payload = postApi(PUBLIC_KEY_API, null, "津云公钥接口", timeoutMs)
        val value = payload.opt("data")?.toString() ?: ""
        if (!value.contains("BEGIN PUBLIC KEY")) throw RuntimeException("津云公钥接口没有返回公钥")
        publicKey = value
        publicKeyExpiresAt = System.currentTimeMillis() + PUBLIC_KEY_TTL_MS
        return value
    }

    private fun sign(channel: TianjinChannel, timeoutMs: Int): String {
        val key = publicKeyFor(timeoutMs)
        val sessionKey = createSessionKey()
        val body = "wise4ParaBody=" + HttpUtil.urlEncode(
            encryptWiseRequest(channel.channelId, key, DEFAULT_3DES_KEY, sessionKey)
        )
        val payload = try {
            postApi(SIGN_API, body, "津云签发接口", timeoutMs)
        } catch (e: Exception) {
            publicKey = null
            publicKeyExpiresAt = 0L
            throw e
        }
        val encryptedUrl = payload.optJSONObject("data")?.optString("url", "") ?: ""
        if (encryptedUrl.isEmpty()) throw RuntimeException("津云签发接口没有返回直播地址")
        return officialHlsUrl(decryptWiseUrl(encryptedUrl, DEFAULT_3DES_KEY, sessionKey))
    }

    @Synchronized
    private fun signedUrl(channel: TianjinChannel, timeoutMs: Int, force: Boolean = false): String {
        val now = System.currentTimeMillis()
        val hit = signatures[channel.ref]
        val usable = hit != null && hit.hardExpiresAt > now
        if (!force && hit != null && (hit.refreshAt > now || (usable && hit.retryAt > now))) return hit.url
        val failure = failures[channel.ref]
        if (failure != null && failure.until > now && (force || !usable)) throw failure.error
        return try {
            val url = sign(channel, timeoutMs)
            val signedAt = System.currentTimeMillis()
            signatures[channel.ref] = SignatureEntry(
                url,
                signedAt + SIGN_REFRESH_MS,
                signedAt + SIGN_HARD_TTL_MS,
                0L,
            )
            failures.remove(channel.ref)
            url
        } catch (e: Exception) {
            failures[channel.ref] = FailureEntry(e, System.currentTimeMillis() + FAILURE_COOLDOWN_MS)
            if (force || hit == null || hit.hardExpiresAt <= System.currentTimeMillis()) throw e
            hit.retryAt = System.currentTimeMillis() + SIGN_RETRY_MS
            hit.url
        }
    }

    private fun mayForceResign(ref: String): Boolean {
        val now = System.currentTimeMillis()
        val last = forcedAt[ref]
        if (last != null && now - last < FORCE_RESIGN_GAP_MS) return false
        forcedAt[ref] = now
        return true
    }

    private fun getHls(raw: String, timeoutMs: Int): HlsPlaylist {
        var url = officialHlsUrl(raw)
        var redirects = 0
        while (redirects <= 3) {
            val res = HttpUtil.request(
                url,
                method = "GET",
                headers = mapOf("User-Agent" to MEDIA_UA),
                timeoutMs = timeoutMs,
                followRedirects = false,
            )
            if (res.status == 301 || res.status == 302 || res.status == 303 ||
                res.status == 307 || res.status == 308
            ) {
                val loc = res.header("Location") ?: throw RuntimeException("津云直播清单重定向缺少地址")
                url = officialHlsUrl(HttpUtil.resolveUrl(url, loc))
                redirects++
                continue
            }
            if (res.status !in 200..299) throw RuntimeException("津云直播清单 HTTP ${res.status}")
            if (res.body.size > MAX_MANIFEST_BYTES) throw RuntimeException("津云直播清单响应过大")
            val text = res.text()
            if (text.length > MAX_MANIFEST_BYTES) throw RuntimeException("津云直播清单响应过大")
            if (!text.trimStart().startsWith("#EXTM3U")) throw RuntimeException("津云直播清单不是 HLS")
            return HlsPlaylist(text, url)
        }
        throw RuntimeException("津云直播清单重定向次数过多")
    }

    private fun variantOf(text: String, base: String): String? {
        var bestBandwidth = -1L
        var bestUrl: String? = null
        val lines = text.split(Regex("\r?\n"))
        for (i in lines.indices) {
            val line = lines[i].trim()
            if (!line.startsWith("#EXT-X-STREAM-INF")) continue
            val bandwidth = Regex("BANDWIDTH=(\\d+)").find(line)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            var uri: String? = null
            for (j in i + 1 until lines.size) {
                val next = lines[j].trim()
                if (next.isNotEmpty() && !next.startsWith("#")) {
                    uri = next
                    break
                }
            }
            if (uri != null && (bestUrl == null || bandwidth > bestBandwidth)) {
                val abs = try {
                    URL(URL(base), uri).toString()
                } catch (e: Exception) {
                    null
                }
                if (abs != null) {
                    bestBandwidth = bandwidth
                    bestUrl = abs
                }
            }
        }
        return bestUrl
    }

    private fun mediaPlaylist(playlist: HlsPlaylist): HlsPlaylist {
        if (!playlist.text.contains("#EXTINF")) throw RuntimeException("津云直播清单没有分片")
        return playlist
    }

    private fun requestPlaylist(entryUrl: String, timeoutMs: Int): HlsPlaylist {
        val entry = getHls(entryUrl, timeoutMs)
        val variant = variantOf(entry.text, entry.url)
        return mediaPlaylist(if (variant != null) getHls(variant, timeoutMs) else entry)
    }

    private fun requestMedia(mediaUrl: String, timeoutMs: Int): HlsPlaylist =
        mediaPlaylist(getHls(mediaUrl, timeoutMs))

    private fun fromSession(channel: TianjinChannel, timeoutMs: Int): Resolved? {
        val session = sessions[channel.ref] ?: return null
        if (System.currentTimeMillis() - session.okAt >= SESSION_IDLE_MS) {
            if (sessions[channel.ref] === session) sessions.remove(channel.ref)
            return null
        }
        return try {
            val playlist = requestMedia(session.mediaUrl, timeoutMs)
            session.okAt = System.currentTimeMillis()
            Resolved(session.entryUrl, playlist)
        } catch (e: Exception) {
            if (sessions[channel.ref] === session) sessions.remove(channel.ref)
            null
        }
    }

    private fun fromEntry(channel: TianjinChannel, timeoutMs: Int): Resolved {
        var url = signedUrl(channel, timeoutMs)
        val playlist = try {
            requestPlaylist(url, timeoutMs)
        } catch (e: Exception) {
            if (!mayForceResign(channel.ref)) throw e
            url = signedUrl(channel, timeoutMs, force = true)
            requestPlaylist(url, timeoutMs)
        }
        sessions[channel.ref] = SessionEntry(url, playlist.url, System.currentTimeMillis())
        return Resolved(url, playlist)
    }

    override fun getPlaylist(baseUrl: String, params: Map<String, String>): PlaylistResult {
        val channel = resolveChannel(params["vodId"]) ?: resolveChannel("tianjin-satellite")
            ?: throw ApiError(403, "invalid vodId")
        val timeoutMs = 15000
        val resolved = try {
            fromSession(channel, timeoutMs) ?: fromEntry(channel, timeoutMs)
        } catch (e: ApiError) {
            throw e
        } catch (e: Exception) {
            throw ApiError(403, "天津广电链接请求失败：${e.message ?: e.toString()}")
        }
        val playlistUrl = resolved.playlist.url
        val segBase = "$baseUrl/api/tianjin/seg?u="
        val out = resolved.playlist.text.split(Regex("\r?\n")).joinToString("\n") { line ->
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
                            val abs = URL(URL(playlistUrl), uri).toString()
                            officialMediaUrl(abs)
                            "URI=\"$segBase${HttpUtil.b64UrlEncode(abs.toByteArray(Charsets.UTF_8))}\""
                        } catch (e: Exception) {
                            m.value
                        }
                    }
                }
            } else {
                try {
                    val abs = URL(URL(playlistUrl), t).toString()
                    officialMediaUrl(abs)
                    "$segBase${HttpUtil.b64UrlEncode(abs.toByteArray(Charsets.UTF_8))}"
                } catch (e: Exception) {
                    line
                }
            }
        }
        return PlaylistResult.M3u8(out)
    }

    override fun getSegment(params: Map<String, String>, range: String?): SegmentResult {
        val encoded = params["u"]
        if (encoded.isNullOrEmpty()) throw ApiError(403, "missing url")
        val url = officialMediaUrl(String(HttpUtil.b64UrlDecode(encoded), Charsets.UTF_8))
        val now = System.currentTimeMillis()
        val cached = segmentCache[url]?.takeIf { it.exp > now }?.buf
        val body = if (cached != null) {
            cached
        } else {
            var cur = url
            var res: HttpUtil.Response? = null
            var redirects = 0
            while (redirects <= 3) {
                res = HttpUtil.request(
                    cur,
                    method = "GET",
                    headers = mapOf("User-Agent" to MEDIA_UA),
                    timeoutMs = 15000,
                    followRedirects = false,
                )
                if (res.status == 301 || res.status == 302 || res.status == 303 ||
                    res.status == 307 || res.status == 308
                ) {
                    val loc = res.header("Location") ?: throw RuntimeException("津云直播分片重定向缺少地址")
                    cur = officialMediaUrl(HttpUtil.resolveUrl(cur, loc))
                    redirects++
                    continue
                }
                break
            }
            if (res == null || res.status !in 200..299) {
                throw RuntimeException("upstream segment ${res?.status ?: "no response"}")
            }
            segmentCache[url] = CacheEntry(res.body, now + SEGMENT_CACHE_TTL_MS)
            if (segmentCache.size > 40) {
                val it = segmentCache.entries.iterator()
                while (it.hasNext()) {
                    val e = it.next()
                    if (e.value.exp <= now || segmentCache.size > 40) it.remove()
                }
            }
            res.body
        }
        return SegmentRange.slice(body, range)
    }
}
