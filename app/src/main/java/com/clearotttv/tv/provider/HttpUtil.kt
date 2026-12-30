package com.clearotttv.tv.provider

import android.os.Build
import android.util.Base64
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * 轻量 HTTP + 编解码工具，替代 OkHttp，兼容 Android 4.3(API 18)+。
 * 旧设备默认可能未启用 TLS 1.2，这里强制开启。
 */
object HttpUtil {

    data class Response(
        val status: Int,
        val headers: Map<String, String>,
        val body: ByteArray,
        val finalUrl: String = "",
    ) {
        fun text(): String = String(body, Charsets.UTF_8)
        fun header(name: String): String? =
            headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
    }

    internal val tlsFactory: SSLSocketFactory by lazy {
        wrapFactory(SSLContext.getInstance("TLS").apply { init(null, null, null) }.socketFactory)
    }

    /** 仅广电云域名使用：内置 Certum 根证书，兼容老电视的过期信任库 */
    internal val adyTlsFactory: SSLSocketFactory by lazy { wrapFactory(AdyTrust.socketFactory) }

    /** 仅中国广电域名使用：内置 CFCA 证书链，兼容老电视缺失根证书 */
    internal val cbnTlsFactory: SSLSocketFactory by lazy { wrapFactory(CbnTrust.socketFactory) }

    /** 仅重庆、西藏、广西、海南、河北、山东域名使用：系统校验失败时按官方域名兜底，不内置 CA */
    internal val fallbackTlsFactory: SSLSocketFactory by lazy { wrapFactory(HostFallbackTrust.socketFactory) }

    /** 仅上游证书已过期等兼容场景使用：不校验服务端证书（对应 NestJS insecureTls） */
    private val insecureTlsFactory: SSLSocketFactory by lazy {
        val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) {}
        })
        wrapFactory(SSLContext.getInstance("TLS").apply { init(null, trustAll, null) }.socketFactory)
    }

    private fun wrapFactory(base: SSLSocketFactory): SSLSocketFactory = object : SSLSocketFactory() {
        private fun prepare(s: SSLSocket, host: String?): Socket {
            setSni(s, host)
            return enableTls(s)
        }

        private fun enableTls(s: SSLSocket): Socket {
            val supported = s.supportedProtocols.toSet()
            val desired = listOf("TLSv1.3", "TLSv1.2", "TLSv1.1", "TLSv1")
                .filter { it in supported }
            if (desired.isNotEmpty()) s.enabledProtocols = desired.toTypedArray()
            return s
        }

        /** Android 5/6 的 Conscrypt 只有显式 setHostname 才写 SNI，裸 Socket 握手必须补上 */
        private fun setSni(s: SSLSocket, host: String?) {
            if (Build.VERSION.SDK_INT >= 23 || host.isNullOrEmpty() || host[0].isDigit()) return
            try {
                s.javaClass.getMethod("setHostname", String::class.java).invoke(s, host)
            } catch (ignored: Exception) {
                // 非 Conscrypt Socket 或新版本无隐藏方法，忽略
            }
        }

        override fun createSocket(): Socket = prepare(base.createSocket() as SSLSocket, null)
        override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket =
            prepare(base.createSocket(s, host, port, autoClose) as SSLSocket, host)
        override fun createSocket(host: String, port: Int): Socket =
            prepare(base.createSocket(host, port) as SSLSocket, host)
        override fun createSocket(host: String, port: Int, localHost: java.net.InetAddress, localPort: Int): Socket =
            prepare(base.createSocket(host, port, localHost, localPort) as SSLSocket, host)
        override fun createSocket(host: java.net.InetAddress, port: Int): Socket =
            prepare(base.createSocket(host, port) as SSLSocket, null)
        override fun createSocket(address: java.net.InetAddress, port: Int, localAddress: java.net.InetAddress, localPort: Int): Socket =
            prepare(base.createSocket(address, port, localAddress, localPort) as SSLSocket, null)
        override fun getDefaultCipherSuites(): Array<String> = base.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = base.supportedCipherSuites
    }

    /** Android 5.1 的 ConcurrentHashMap 没有 computeIfAbsent，用 putIfAbsent 生成 per-key 锁 */
    internal fun lockFor(map: java.util.concurrent.ConcurrentHashMap<String, Any>, key: String): Any {
        val created = Any()
        return map.putIfAbsent(key, created) ?: created
    }

    internal fun factoryFor(host: String): SSLSocketFactory = when {
        host.equals("bapi.guangdianyun.tv", ignoreCase = true) ||
            host.endsWith(".guangdianyun.tv", ignoreCase = true) -> adyTlsFactory

        host.equals("5gtv.com.cn", ignoreCase = true) ||
            host.endsWith(".5gtv.com.cn", ignoreCase = true) ||
            host.equals("10099.com.cn", ignoreCase = true) ||
            host.endsWith(".10099.com.cn", ignoreCase = true) -> cbnTlsFactory

        host.equals("cbg.cn", ignoreCase = true) ||
            host.endsWith(".cbg.cn", ignoreCase = true) ||
            host.endsWith(".vtibet.cn", ignoreCase = true) ||
            host.endsWith(".zzxwcm.cn", ignoreCase = true) ||
            host.endsWith(".gxtv.cn", ignoreCase = true) ||
            host.endsWith(".liangtv.cn", ignoreCase = true) ||
            host.endsWith(".hnntv.cn", ignoreCase = true) ||
            host.endsWith(".pull.hebtv.com", ignoreCase = true) ||
            host.endsWith(".litenews.cn", ignoreCase = true) ||
            host.endsWith(".iqilu.com", ignoreCase = true) ||
            host.endsWith(".cjyun.org.cn", ignoreCase = true) ||
            host.endsWith(".xjtvs.com.cn", ignoreCase = true) -> fallbackTlsFactory

        else -> tlsFactory
    }

    fun request(
        url: String,
        method: String = "GET",
        headers: Map<String, String> = emptyMap(),
        body: ByteArray? = null,
        timeoutMs: Int = 12000,
        followRedirects: Boolean = true,
        insecureTls: Boolean = false,
    ): Response {
        var conn: HttpURLConnection? = null
        try {
            val target = URL(url)
            conn = target.openConnection() as HttpURLConnection
            if (conn is HttpsURLConnection) {
                conn.sslSocketFactory = if (insecureTls) insecureTlsFactory else factoryFor(target.host)
            }
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.instanceFollowRedirects = followRedirects
            conn.requestMethod = method
            for ((k, v) in headers) conn.setRequestProperty(k, v)
            if (body != null) {
                conn.doOutput = true
                conn.setFixedLengthStreamingMode(body.size)
                conn.outputStream.use { it.write(body) }
            }
            val status = conn.responseCode
            val hs = HashMap<String, String>()
            conn.headerFields?.forEach { (k, v) ->
                if (k != null && v != null && v.isNotEmpty()) hs[k] = v.joinToString(", ")
            }
            val stream = try {
                if (status in 200..399) conn.inputStream else conn.errorStream
            } catch (e: Exception) {
                conn.errorStream
            }
            val bytes = try {
                stream?.use { it.readBytes() } ?: ByteArray(0)
            } catch (e: Exception) {
                ByteArray(0)
            }
            return Response(status, hs, bytes, conn.url?.toString() ?: url)
        } finally {
            conn?.disconnect()
        }
    }

    fun get(
        url: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Int = 12000,
        insecureTls: Boolean = false,
    ): Response = request(url, "GET", headers, null, timeoutMs, true, insecureTls)

    fun postJson(url: String, json: String, headers: Map<String, String> = emptyMap(), timeoutMs: Int = 12000): Response =
        request(
            url,
            "POST",
            headers + mapOf("Content-Type" to "application/json"),
            json.toByteArray(Charsets.UTF_8),
            timeoutMs,
            true,
        )

    fun postForm(url: String, form: String, headers: Map<String, String> = emptyMap(), timeoutMs: Int = 12000): Response =
        request(
            url,
            "POST",
            headers + mapOf("Content-Type" to "application/x-www-form-urlencoded"),
            form.toByteArray(Charsets.UTF_8),
            timeoutMs,
            true,
        )

    /** 相对地址转绝对地址 */
    fun resolveUrl(base: String, ref: String): String {
        return try {
            URL(URL(base), ref).toString()
        } catch (e: Exception) {
            ref
        }
    }

    fun md5Hex(s: String): String = md5Hex(s.toByteArray(Charsets.UTF_8))
    fun sha256Hex(s: String): String = sha256Hex(s.toByteArray(Charsets.UTF_8))

    fun md5Hex(bytes: ByteArray): String = hex(MessageDigest.getInstance("MD5").digest(bytes))
    fun sha256Hex(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))

    fun hex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append("0123456789abcdef"[v ushr 4])
            sb.append("0123456789abcdef"[v and 0x0F])
        }
        return sb.toString()
    }

    fun hexToBytes(hex: String): ByteArray {
        val s = hex.trim()
        val out = ByteArray(s.length / 2)
        for (i in out.indices) {
            out[i] = ((Character.digit(s[i * 2], 16) shl 4) or Character.digit(s[i * 2 + 1], 16)).toByte()
        }
        return out
    }

    fun b64Encode(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)
    fun b64Decode(s: String): ByteArray = Base64.decode(s, Base64.DEFAULT)

    fun b64UrlEncode(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    fun b64UrlDecode(s: String): ByteArray =
        Base64.decode(s, Base64.URL_SAFE or Base64.NO_PADDING)

    fun urlEncode(s: String): String = URLEncoder.encode(s, "UTF-8")

    fun urlDecode(s: String): String = java.net.URLDecoder.decode(s, "UTF-8")

    /** 与 JS encodeURIComponent 一致：空格编码为 %20 而不是 + */
    fun encodeURIComponent(value: String): String {
        val sb = StringBuilder()
        for (byte in value.toByteArray(Charsets.UTF_8)) {
            val c = byte.toInt() and 0xFF
            val ch = c.toChar()
            val unescaped = ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' ||
                ch == '-' || ch == '_' || ch == '.' || ch == '!' ||
                ch == '~' || ch == '*' || ch == '\'' || ch == '(' || ch == ')'
            if (unescaped) {
                sb.append(ch)
            } else {
                sb.append('%')
                sb.append("0123456789ABCDEF"[c ushr 4])
                sb.append("0123456789ABCDEF"[c and 0x0F])
            }
        }
        return sb.toString()
    }
}
