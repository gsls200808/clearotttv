package com.clearotttv.tv.provider

import android.content.Context
import android.os.Build
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** 电视端排障信息：JS/WASM、DNS、TLS 对照、WebSocket、广电云 API、设备与版本 */
object Diagnostics {

    private const val WATCH_HOST = "bapi.guangdianyun.tv"
    private const val ALIYUN_HOST = "1812501212048408.cn-hangzhou.fc.aliyuncs.com"
    private const val UA = "Mozilla/5.0 (Linux; Android 5.1.1) AppleWebKit/537.36 Chrome/39.0.0.0 Safari/537.36"

    @Volatile
    var lastReport: String = "尚未生成诊断信息"
        private set

    fun fullDiagnosis(context: Context): String {
        val js = try {
            JsRuntime.evaluate(
                "JSON.stringify({wasm: typeof WebAssembly !== 'undefined' && typeof WebAssembly.compile === 'function'," +
                    "textEncoder: typeof TextEncoder !== 'undefined', ua: navigator.userAgent})",
            )
        } catch (e: Exception) {
            "获取失败：${e.message}"
        }
        val report = buildString {
            append("【WebAssembly / JS】\n").append(js).append("\n\n")

            append("【DNS 解析】\n")
            append(WATCH_HOST).append("：\n").append(dnsInfo(WATCH_HOST)).append('\n')
            append(ALIYUN_HOST).append("：\n").append(dnsInfo(ALIYUN_HOST)).append("\n\n")

            append("【TLS 握手对照】\n")
            append("系统默认 / ").append(WATCH_HOST).append("：\n")
                .append(tlsCheck(WATCH_HOST, 443, HttpUtil.tlsFactory)).append('\n')
            append("广电云定向 / ").append(WATCH_HOST).append("：\n")
                .append(tlsCheck(WATCH_HOST, 443, HttpUtil.adyTlsFactory)).append('\n')
            append("系统默认 / 阿里云 API：\n")
                .append(tlsCheck(ALIYUN_HOST, 443, HttpUtil.tlsFactory)).append("\n\n")

            append("【服务端证书链（最后一次握手）】\n")
            append(AdyTrust.lastChain.ifEmpty { "未捕获到证书链" }).append('\n')
            append("【证书校验记录】\n")
            append(AdyTrust.lastFailure.ifEmpty { "无失败记录" }).append('\n')
            append("域名兜底放行：").append(AdyTrust.lastFallback.ifEmpty { "无" }).append("\n\n")

            append("【WatchTime WebSocket】\n")
                .append(wsCheck(WATCH_HOST, 443, "/v1/stats/channel/watchTime", null)).append('\n')
            append("说明：按广电云真实路径握手，不发送子协议。\n\n")

            append("【MQTT over WebSocket】\n")
                .append(wsCheck("mqttdms.aodianyun.com", 8300, "/mqtt", "mqtt")).append('\n')
            append("说明：检测对 mqttdms.aodianyun.com:8300 的 WebSocket 握手。\n\n")

            append("【广电云 API 探测】\n")
                .append(httpProbe(
                    "https://$ALIYUN_HOST/2016-08-15/proxy/node-api.online/node-api/tv/channelInfo?id=1&uin=diagnose",
                    mapOf("User-Agent" to UA),
                )).append('\n')
                .append(httpProbe(
                    "https://$ALIYUN_HOST/2016-08-15/proxy/node-api.online/node-api/tv/getPlayAddress?id=1&uin=diagnose&clientId=diagnose",
                    mapOf("Referer" to "https://web.guangdianyun.tv/", "User-Agent" to UA),
                )).append("\n\n")

            append("【系统信息】\n").append(systemInfo(context)).append("\n\n")
            append("【软件版本】\n").append(appInfo(context))
        }
        lastReport = report
        return report
    }

    fun lanIp(): String? {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            while (interfaces.hasMoreElements()) {
                val ni = interfaces.nextElement()
                if (!ni.isUp || ni.isLoopback || ni.isVirtual) continue
                val addresses = ni.inetAddresses
                while (addresses.hasMoreElements()) {
                    val addr = addresses.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        return addr.hostAddress
                    }
                }
            }
        } catch (e: Exception) {
            return null
        }
        return null
    }

    fun systemInfo(context: Context): String {
        val abis = if (Build.VERSION.SDK_INT >= 21) {
            Build.SUPPORTED_ABIS.joinToString(", ")
        } else {
            @Suppress("DEPRECATION")
            Build.CPU_ABI
        }
        val dm = context.resources.displayMetrics
        return buildString {
            append("厂商：").append(Build.MANUFACTURER).append('\n')
            append("机型：").append(Build.MODEL).append('\n')
            append("系统：Android ").append(Build.VERSION.RELEASE)
                .append(" (API ").append(Build.VERSION.SDK_INT).append(")\n")
            append("ABI：").append(abis).append('\n')
            append("分辨率：").append(dm.widthPixels).append('x').append(dm.heightPixels).append('\n')
            append("密度：").append(dm.density).append(" / ").append(dm.densityDpi).append("dpi")
        }
    }

    fun appInfo(context: Context): String {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        val code = if (Build.VERSION.SDK_INT >= 28) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
        return buildString {
            append("版本：").append(info.versionName).append(" (").append(code).append(")\n")
            append("包名：").append(context.packageName)
        }
    }

    private fun dnsInfo(host: String): String = try {
        InetAddress.getAllByName(host).joinToString("\n") { "  " + it.hostAddress }
    } catch (e: Exception) {
        "  失败：${e.javaClass.simpleName} ${e.message ?: ""}"
    }

    private fun tlsCheck(host: String, port: Int, factory: SSLSocketFactory): String {
        val plain = Socket()
        return try {
            plain.connect(InetSocketAddress(host, port), 6000)
            plain.soTimeout = 6000
            val ssl = factory.createSocket(plain, host, port, true) as SSLSocket
            try {
                val strong = ssl.supportedProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }
                if (strong.isNotEmpty()) ssl.enabledProtocols = strong.toTypedArray()
                val enabled = ssl.enabledProtocols.joinToString(",")
                ssl.startHandshake()
                val note = AdyTrust.lastFallback.let { if (it.isEmpty()) "" else "\n已按域名放行：$it" }
                "正常：${ssl.session.protocol} / ${ssl.session.cipherSuite}\n启用协议：$enabled$note"
            } finally {
                try { ssl.close() } catch (ignore: Exception) {}
            }
        } catch (e: Exception) {
            buildString {
                append("失败：")
                var t: Throwable? = e
                var i = 0
                while (t != null && i < 4) {
                    if (i > 0) append("\n  cause：")
                    append(t.javaClass.simpleName).append(": ").append(t.message ?: "")
                    t = t.cause
                    i++
                }
            }
        } finally {
            try { plain.close() } catch (ignore: Exception) {}
        }
    }

    private fun wsCheck(host: String, port: Int, path: String, subprotocol: String?): String {
        val done = CountDownLatch(1)
        val result = arrayOf<String?>(null)
        val ws = RawWebSocket(
            host = host,
            port = port,
            path = path,
            subprotocol = subprotocol,
            onOpen = { socket ->
                result[0] = "正常：WebSocket 握手成功"
                done.countDown()
                try { socket.close() } catch (ignore: Exception) {}
            },
            onBinary = { _, _ -> },
            onText = { _, _ -> },
            onClose = { done.countDown() },
        )
        Thread({
            try {
                ws.connect()
            } catch (e: Exception) {
                if (result[0] == null) {
                    result[0] = "失败：${e.javaClass.simpleName} ${e.message ?: ""}"
                }
                done.countDown()
            }
        }, "diag-ws").apply { isDaemon = true }.start()
        if (!done.await(10, TimeUnit.SECONDS)) {
            try { ws.close() } catch (ignore: Exception) {}
            result[0] = "超时：10 秒内未完成 WebSocket 握手"
        }
        return result[0] ?: "连接已关闭"
    }

    private fun httpProbe(url: String, headers: Map<String, String>): String = try {
        val res = HttpUtil.get(url, headers, 8000)
        "HTTP ${res.status}：" + res.text().take(300).replace(Regex("\\s+"), " ")
    } catch (e: Exception) {
        "失败：${e.javaClass.simpleName} ${e.message ?: ""}"
    }
}
