package com.clearotttv.tv.provider

import android.content.Context
import android.os.Build
import com.clearotttv.tv.BuildConfig
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import org.json.JSONObject

/** 电视端排障信息：JS/WASM、DNS、TLS 对照、WebSocket、广电云 API、设备与版本 */
object Diagnostics {

    private const val WATCH_HOST = "bapi.guangdianyun.tv"
    private const val ALIYUN_HOST = "1812501212048408.cn-hangzhou.fc.aliyuncs.com"
    private const val UA = "Mozilla/5.0 (Linux; Android 5.1.1) AppleWebKit/537.36 Chrome/39.0.0.0 Safari/537.36"

    data class WebViewCheck(
        val ok: Boolean,
        val needsInstall: Boolean,
        val report: String,
        val json: String,
    )

    @Volatile
    var lastReport: String = "尚未生成诊断信息"
        private set

    @Volatile
    var lastWebViewCheck: WebViewCheck? = null
        private set

    /** 单独的 WebView 诊断项：检查 WebAssembly 与 providers 依赖的现代 JS 能力。 */
    fun webViewDiagnosis(context: Context): WebViewCheck {
        if (BuildConfig.WASM_NATIVE) return nativeDiagnosis(context)
        val raw = try {
            JsRuntime.probeJson()
        } catch (e: Exception) {
            "获取失败：${e.message}"
        }
        val json = unquoteJsonString(raw)
        val obj = try {
            JSONObject(json)
        } catch (e: Exception) {
            JSONObject()
        }
        val wasm = obj.optBoolean("wasm", false)
        val wasmCompile = obj.optBoolean("wasmCompile", false)
        val textEncoder = obj.optBoolean("textEncoder", false)
        val textDecoder = obj.optBoolean("textDecoder", false)
        val promise = obj.optBoolean("promise", false)
        val asyncAwait = obj.optBoolean("asyncAwait", false)
        val arrowFunction = obj.optBoolean("arrowFunction", false)
        val objectAssign = obj.optBoolean("objectAssign", false)
        val ua = obj.optString("ua", "").ifEmpty { "未知" }
        val ok = wasm && wasmCompile && textEncoder && textDecoder && promise && asyncAwait && arrowFunction && objectAssign
        val needsInstall = !ok
        val x5 = X5Runtime.status()
        val reasons = ArrayList<String>()
        if (!wasm || !wasmCompile) reasons.add("WebAssembly 不可用")
        if (!textEncoder || !textDecoder) reasons.add("TextEncoder/TextDecoder 不可用")
        if (!promise) reasons.add("Promise 不可用")
        if (!asyncAwait) reasons.add("async/await 不支持")
        if (!arrowFunction) reasons.add("箭头函数不支持")
        if (!objectAssign) reasons.add("Object.assign 不可用")
        if (raw.startsWith("获取失败")) reasons.add(raw)

        val report = buildString {
            append("【WebView 诊断】\n")
            append("当前运行时：").append(JsRuntime.engineName()).append('\n')
            append("JS 初始化错误：").append(JsRuntime.lastInitError() ?: "无").append('\n')
            append("X5 状态：").append(x5.message).append('\n')
            append("X5 内核版本：").append(if (x5.version > 0) x5.version.toString() else "未加载").append('\n')
            append("WebAssembly：").append(yesNo(wasm && wasmCompile)).append('\n')
            append("TextEncoder/TextDecoder：").append(yesNo(textEncoder && textDecoder)).append('\n')
            append("Promise：").append(yesNo(promise)).append('\n')
            append("async/await：").append(yesNo(asyncAwait)).append('\n')
            append("箭头函数：").append(yesNo(arrowFunction)).append('\n')
            append("Object.assign：").append(yesNo(objectAssign)).append('\n')
            append("UA：").append(ua).append('\n')
            if (ok) {
                append("结论：满足 WebAssembly 运行条件，央视网/央视频/咪咕可继续使用。")
            } else {
                append("结论：不满足 WebAssembly 运行条件（")
                append(reasons.joinToString("、").ifEmpty { "未知原因" })
                append("）。")
                if (Build.VERSION.SDK_INT < 23 && !BuildConfig.X5_OFFLINE) {
                    append("\n当前为普通安装包，Android 5.x 已无法在线下载 X5 内核，请下载带 X5 的安装包（文件名含 -x5-）。")
                } else {
                    append("\n可点击“安装 X5 内核”，安装后重启应用生效。")
                }
            }
        }
        val result = WebViewCheck(
            ok = ok,
            needsInstall = needsInstall,
            report = report,
            json = JSONObject()
                .put("ok", ok)
                .put("needsInstall", needsInstall)
                .put("runtime", JsRuntime.engineName())
                .put("x5Active", x5.active)
                .put("x5Offline", BuildConfig.X5_OFFLINE)
                .put("x5Message", x5.message)
                .put("wasm", wasm && wasmCompile)
                .put("textEncoder", textEncoder && textDecoder)
                .put("asyncAwait", asyncAwait)
                .put("arrowFunction", arrowFunction)
                .put("ua", ua)
                .toString(),
        )
        lastWebViewCheck = result
        return result
    }

    private fun nativeDiagnosis(context: Context): WebViewCheck {
        val ok = NativeWasmRuntime.selfTest()
        val err = NativeWasmRuntime.lastInitError()
        val report = buildString {
            append("【运行诊断】\n")
            append("当前运行时：").append(NativeWasmRuntime.engineName()).append('\n')
            append("原生 WASM 初始化：").append(if (ok) "正常" else "失败").append('\n')
            append("错误信息：").append(err ?: "无").append('\n')
            append("系统：Android ").append(Build.VERSION.RELEASE)
                .append(" (API ").append(Build.VERSION.SDK_INT).append(")\n")
            append("结论：")
            if (ok) {
                append("wasm3 原生运行时可用，咪咕/央视频签名与解密直接使用原生内核（无需 WebView / WebAssembly）。")
            } else {
                append("wasm3 原生运行时不可用（").append(err ?: "未知原因").append("）。")
            }
        }
        val result = WebViewCheck(
            ok = ok,
            needsInstall = !ok,
            report = report,
            json = JSONObject()
                .put("ok", ok)
                .put("needsInstall", !ok)
                .put("native", true)
                .put("runtime", NativeWasmRuntime.engineName())
                .put("error", err ?: "")
                .toString(),
        )
        lastWebViewCheck = result
        return result
    }

    fun fullDiagnosis(context: Context): String {
        val webViewCheck = webViewDiagnosis(context)
        val report = buildString {
            append(webViewCheck.report).append("\n\n")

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

    private fun yesNo(value: Boolean): String = if (value) "是" else "否"

    private fun unquoteJsonString(raw: String): String {
        val text = raw.trim()
        if (text.length < 2 || !text.startsWith("\"") || !text.endsWith("\"")) return text
        return try {
            JSONObject("{\"value\":$text}").getString("value")
        } catch (e: Exception) {
            text.trim('"')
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
