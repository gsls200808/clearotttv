package com.clearotttv.tv.provider

import android.content.Context
import android.os.Build
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket

/** 电视端排障信息：JS/WASM、TLS WebSocket、MQTT、设备与版本 */
object Diagnostics {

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
            append("【WebSocket SSL / TLS】\n").append(tlsCheck()).append('\n')
            append("说明：检测对 bapi.guangdianyun.tv:443 的 TLS 握手与 SNI。\n\n")
            append("【MQTT over WebSocket】\n").append(mqttCheck()).append('\n')
            append("说明：检测对 mqttdms.aodianyun.com:8300 的 WebSocket 握手。\n\n")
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

    private fun mqttCheck(): String {
        val done = CountDownLatch(1)
        val result = arrayOf<String?>(null)
        val ws = RawWebSocket(
            host = "mqttdms.aodianyun.com",
            port = 8300,
            path = "/mqtt",
            subprotocol = "mqtt",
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
        }, "diag-mqtt").apply { isDaemon = true }.start()
        if (!done.await(10, TimeUnit.SECONDS)) {
            try { ws.close() } catch (ignore: Exception) {}
            result[0] = "超时：10 秒内未完成 WebSocket 握手"
        }
        return result[0] ?: "连接已关闭"
    }

    private fun tlsCheck(): String {
        val host = "bapi.guangdianyun.tv"
        val plain = Socket()
        return try {
            plain.connect(InetSocketAddress(host, 443), 6000)
            plain.soTimeout = 6000
            val ssl = HttpUtil.adyTlsFactory.createSocket(plain, host, 443, true) as SSLSocket
            try {
                val strong = ssl.supportedProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }
                if (strong.isNotEmpty()) ssl.enabledProtocols = strong.toTypedArray()
                ssl.startHandshake()
                val note = AdyTrust.lastFallback.let { if (it.isEmpty()) "" else "\n已按域名放行：$it" }
                "正常：${ssl.session.protocol} / ${ssl.session.cipherSuite}$note"
            } finally {
                try { ssl.close() } catch (ignore: Exception) {}
            }
        } catch (e: Exception) {
            "失败：${e.javaClass.simpleName} ${e.message ?: ""}"
        } finally {
            try { plain.close() } catch (ignore: Exception) {}
        }
    }
}
