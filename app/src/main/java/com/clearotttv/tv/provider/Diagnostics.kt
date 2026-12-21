package com.clearotttv.tv.provider

import android.content.Context
import android.os.Build
import com.clearotttv.tv.BuildConfig
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.SSLSocket

/** 电视端排障信息：JS/WASM、TLS WebSocket、设备与版本 */
object Diagnostics {

    fun fullDiagnosis(): String {
        val js = try {
            JsRuntime.evaluate(
                "JSON.stringify({wasm: typeof WebAssembly !== 'undefined' && typeof WebAssembly.compile === 'function'," +
                    "textEncoder: typeof TextEncoder !== 'undefined', ua: navigator.userAgent})",
            )
        } catch (e: Exception) {
            "获取失败：${e.message}"
        }
        return buildString {
            append("【WebAssembly / JS】\n").append(js).append("\n\n")
            append("【WebSocket SSL / TLS】\n").append(tlsCheck()).append('\n')
            append("说明：检测对 bapi.guangdianyun.tv:443 的 TLS 握手与 SNI。")
        }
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

    fun appInfo(): String = buildString {
        append("版本：").append(BuildConfig.VERSION_NAME)
            .append(" (").append(BuildConfig.VERSION_CODE).append(")\n")
        append("包名：").append(BuildConfig.APPLICATION_ID).append('\n')
        append("版本类型：").append(BuildConfig.FLAVOR)
    }

    private fun tlsCheck(): String {
        val host = "bapi.guangdianyun.tv"
        val plain = Socket()
        return try {
            plain.connect(InetSocketAddress(host, 443), 6000)
            plain.soTimeout = 6000
            val ssl = HttpUtil.tlsFactory.createSocket(plain, host, 443, true) as SSLSocket
            try {
                val strong = ssl.supportedProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }
                if (strong.isNotEmpty()) ssl.enabledProtocols = strong.toTypedArray()
                ssl.startHandshake()
                "正常：${ssl.session.protocol} / ${ssl.session.cipherSuite}"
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
