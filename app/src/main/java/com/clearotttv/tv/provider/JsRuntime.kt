package com.clearotttv.tv.provider

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import android.view.ContextThemeWrapper
import android.webkit.JavascriptInterface
import android.webkit.WebView as SystemWebView
import android.webkit.WebViewClient as SystemWebViewClient
import com.clearotttv.tv.BuildConfig
import com.tencent.smtt.export.external.interfaces.ConsoleMessage as X5ConsoleMessage
import com.tencent.smtt.sdk.QbSdk
import com.tencent.smtt.sdk.ValueCallback as X5ValueCallback
import com.tencent.smtt.sdk.WebChromeClient as X5WebChromeClient
import com.tencent.smtt.sdk.WebView as X5WebView
import com.tencent.smtt.sdk.WebViewClient as X5WebViewClient
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * 基于隐藏 WebView 的 JS/WASM 运行时，用于复用原 NestJS 项目中的 wasm 加密/解密逻辑。
 *
 * 优先使用腾讯 X5 WebView；X5 未就绪或初始化失败时回退系统 WebView。
 * 需在设置 WebView 前在主线程创建；所有调用为同步阻塞。
 */
object JsRuntime {
    private const val ASSET_PAGE = "file:///android_asset/js/runtime.html"
    private const val TAG = "JsRuntime"

    private enum class Engine { X5, SYSTEM }

    private class Pending {
        val latch = CountDownLatch(1)
        @Volatile var result: String? = null
        @Volatile var error: String? = null
    }

    private class BytePending(inputSize: Int) {
        val latch = CountDownLatch(1)
        var out = ByteArray(inputSize)
        var maxEnd = 0
        @Volatile var error: String? = null
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val pending = ConcurrentHashMap<String, Pending>()
    private val bytePending = ConcurrentHashMap<String, BytePending>()
    private val byteInputs = ConcurrentHashMap<String, ByteArray>()
    private val ids = AtomicLong(0)
    @Volatile private var systemWebView: SystemWebView? = null
    @Volatile private var x5WebView: X5WebView? = null
    @Volatile private var engine: Engine = Engine.SYSTEM
    @Volatile private var initError: String? = null
    @Volatile private var appContext: Context? = null
    @Volatile private var readyLatch = CountDownLatch(1)
    private val initLock = Any()
    @Volatile private var initialized = false

    // 15s：覆盖安装+preinit（约 11~12s）+ 预热确认（2s），留余量；
    // 超过 recovery 的 10s 换源节奏——换源后的 JS 调用继续在 initLock 排队等完
    private const val X5_WAIT_MS = 15_000L

    fun attach(context: Context) {
        if (appContext == null) appContext = context.applicationContext
        if (BuildConfig.WASM_NATIVE) {
            NativeWasmRuntime.attach(context)
            return
        }
        X5Runtime.initialize(context.applicationContext)
    }

    /** X5 内核安装/就绪后调用，下一次 JS 调用会重建隐藏 WebView。 */
    fun invalidate() {
        if (BuildConfig.WASM_NATIVE) return
        val oldX5: X5WebView?
        val oldSystem: SystemWebView?
        synchronized(initLock) {
            if (!initialized && systemWebView == null && x5WebView == null) return
            initialized = false
            initError = null
            readyLatch.countDown()
            readyLatch = CountDownLatch(1)
            oldX5 = x5WebView
            oldSystem = systemWebView
            systemWebView = null
            x5WebView = null
            engine = if (preferX5()) Engine.X5 else Engine.SYSTEM
        }
        mainHandler.post {
            try { oldX5?.destroy() } catch (_: Throwable) {}
            try { oldSystem?.destroy() } catch (_: Throwable) {}
        }
    }

    fun engineName(): String {
        if (BuildConfig.WASM_NATIVE) return NativeWasmRuntime.engineName()
        return when (engine) {
            Engine.X5 -> "X5 WebView"
            Engine.SYSTEM -> "系统 WebView"
        }
    }

    fun lastInitError(): String? {
        if (BuildConfig.WASM_NATIVE) return NativeWasmRuntime.lastInitError()
        return initError
    }

    private fun preferX5(): Boolean = try {
        X5Runtime.active || QbSdk.isX5Core()
    } catch (e: Throwable) {
        false
    }

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    private fun ensureInit() {
        val context = appContext ?: throw RuntimeException("JS runtime not attached")
        if (initialized) {
            if (initError != null) throw RuntimeException("JS runtime unavailable: $initError")
            return
        }
        synchronized(initLock) {
            if (initialized) {
                if (initError != null) throw RuntimeException("JS runtime unavailable: $initError")
                return
            }
            // X5 离线包：内核安装/激活进行中有界等待（最多15秒），避免用系统 WebView 跑必然失败的现代 JS。
            // 只认 X5Runtime.active（预热完成信号），isX5Core 为 true 时 TBS 预热未完、创建会卡死。
            // 等待在非主线程执行（本方法由调用线程阻塞进入），不阻塞安装链的主线程回调。
            if (BuildConfig.X5_OFFLINE && !X5Runtime.active &&
                (X5Runtime.installing || X5Runtime.installReady || !X5Runtime.initialized) &&
                !X5Runtime.needsRestart
            ) {
                val deadline = System.currentTimeMillis() + X5_WAIT_MS
                Log.i(TAG, "waiting for X5 kernel ready...")
                while (!X5Runtime.active && System.currentTimeMillis() < deadline) {
                    Thread.sleep(200)
                }
                Log.i(TAG, "x5 wait done: active=${X5Runtime.active} elapsed=${X5_WAIT_MS - (deadline - System.currentTimeMillis())}ms")
            }
            val appCtx = context.applicationContext
            // 内核未就绪时绝不创建 X5 WebView（构造会阻塞主线程直到 preinit 完成）；
            // 等待后 active 即 X5 优先，否则降级系统 WebView，由 X5Runtime 独立轮询激活后 invalidate 重建
            val candidates = if (preferX5()) listOf(Engine.X5, Engine.SYSTEM) else listOf(Engine.SYSTEM)
            val errors = ArrayList<String>()
            var success = false

            for (candidate in candidates) {
                readyLatch = CountDownLatch(1)
                val created = CountDownLatch(1)
                var createError: String? = null
                mainHandler.post {
                    try {
                        destroyViews()
                        val ctx = ContextThemeWrapper(appCtx, android.R.style.Theme_DeviceDefault)
                        when (candidate) {
                            Engine.X5 -> {
                                val wv = X5WebView(ctx)
                                val settings = wv.settings
                                settings.javaScriptEnabled = true
                                settings.domStorageEnabled = false
                                settings.allowFileAccess = true
                                @Suppress("DEPRECATION")
                                settings.setAllowFileAccessFromFileURLs(true)
                                @Suppress("DEPRECATION")
                                settings.setAllowUniversalAccessFromFileURLs(true)
                                wv.setBackgroundColor(0)
                                wv.webViewClient = object : X5WebViewClient() {
                                    override fun onReceivedError(
                                        view: X5WebView?,
                                        errorCode: Int,
                                        description: String?,
                                        failingUrl: String?,
                                    ) {
                                        Log.e(TAG, "x5 webview error $errorCode $description @ $failingUrl")
                                    }
                                }
                                wv.webChromeClient = object : X5WebChromeClient() {
                                    override fun onConsoleMessage(msg: X5ConsoleMessage?): Boolean {
                                        if (msg != null) {
                                            Log.w(
                                                TAG,
                                                "x5 console ${msg.messageLevel()} ${msg.message()} @${msg.sourceId()}:${msg.lineNumber()}",
                                            )
                                        }
                                        return true
                                    }
                                }
                                wv.addJavascriptInterface(Bridge(), "AndroidBridge")
                                x5WebView = wv
                            }
                            Engine.SYSTEM -> {
                                val wv = SystemWebView(ctx)
                                val settings = wv.settings
                                settings.javaScriptEnabled = true
                                settings.domStorageEnabled = false
                                settings.allowFileAccess = true
                                @Suppress("DEPRECATION")
                                settings.allowFileAccessFromFileURLs = true
                                @Suppress("DEPRECATION")
                                settings.allowUniversalAccessFromFileURLs = true
                                wv.setBackgroundColor(0)
                                wv.webViewClient = object : SystemWebViewClient() {
                                    override fun onReceivedError(
                                        view: SystemWebView?,
                                        errorCode: Int,
                                        description: String?,
                                        failingUrl: String?,
                                    ) {
                                        Log.e(TAG, "system webview error $errorCode $description @ $failingUrl")
                                    }
                                }
                                wv.webChromeClient = object : android.webkit.WebChromeClient() {
                                    override fun onConsoleMessage(msg: android.webkit.ConsoleMessage?): Boolean {
                                        if (msg != null) {
                                            Log.w(
                                                TAG,
                                                "console ${msg.messageLevel()} ${msg.message()} @${msg.sourceId()}:${msg.lineNumber()}",
                                            )
                                        }
                                        return true
                                    }
                                }
                                wv.addJavascriptInterface(Bridge(), "AndroidBridge")
                                systemWebView = wv
                            }
                        }
                        engine = candidate
                        when (candidate) {
                            Engine.X5 -> x5WebView?.loadUrl(ASSET_PAGE)
                            Engine.SYSTEM -> systemWebView?.loadUrl(ASSET_PAGE)
                        }
                    } catch (e: Throwable) {
                        createError = e.message ?: e.javaClass.simpleName
                    } finally {
                        created.countDown()
                    }
                }
                created.await(15, TimeUnit.SECONDS)
                if (createError == null && readyLatch.await(18, TimeUnit.SECONDS)) {
                    success = true
                    break
                }
                errors.add(
                    when {
                        createError != null -> "$candidate: $createError"
                        else -> "$candidate: JS runtime init timeout"
                    },
                )
                mainHandler.post { destroyViews() }
            }

            if (!success) {
                initError = errors.joinToString("；").ifEmpty { "WebView unavailable" }
                readyLatch.countDown()
            }
            // 给模块初始加载留出短暂缓冲
            Thread.sleep(200)
            initialized = true
            if (initError != null) throw RuntimeException("JS runtime unavailable: $initError")
        }
    }

    private fun destroyViews() {
        try { x5WebView?.destroy() } catch (ignore: Throwable) {}
        try { systemWebView?.destroy() } catch (ignore: Throwable) {}
        x5WebView = null
        systemWebView = null
    }

    private fun evalNow(script: String, callback: ((String?) -> Unit)?) {
        when (engine) {
            Engine.X5 -> {
                val wv = x5WebView
                if (wv == null) {
                    callback?.invoke(null)
                    return
                }
                wv.evaluateJavascript(script, object : X5ValueCallback<String> {
                    override fun onReceiveValue(value: String?) {
                        callback?.invoke(value)
                    }
                })
            }
            Engine.SYSTEM -> {
                val wv = systemWebView
                if (wv == null) {
                    callback?.invoke(null)
                    return
                }
                if (Build.VERSION.SDK_INT >= 19) {
                    wv.evaluateJavascript(script, android.webkit.ValueCallback<String> { value ->
                        callback?.invoke(value)
                    })
                } else {
                    try {
                        wv.loadUrl("javascript:$script")
                    } finally {
                        callback?.invoke(null)
                    }
                }
            }
        }
    }

    private fun dispatch(script: String, callback: ((String?) -> Unit)?): Boolean {
        val posted = CountDownLatch(1)
        var ok = false
        mainHandler.post {
            try {
                evalNow(script, callback)
                ok = true
            } catch (e: Throwable) {
                callback?.invoke("error: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                posted.countDown()
            }
        }
        return posted.await(15, TimeUnit.SECONDS)
    }

    private class Bridge {
        @JavascriptInterface
        fun onReady() {
            readyLatch.countDown()
        }

        @JavascriptInterface
        fun onResult(id: String, ok: Boolean, payload: String) {
            val p = pending.remove(id) ?: return
            if (ok) p.result = payload else p.error = payload
            p.latch.countDown()
        }

        @JavascriptInterface
        fun getBytesChunk(id: String, offset: Int, len: Int): String {
            val input = byteInputs[id] ?: return ""
            if (offset < 0 || len <= 0 || offset >= input.size) return ""
            val n = minOf(len, input.size - offset)
            return Base64.encodeToString(input, offset, n, Base64.NO_WRAP)
        }

        @JavascriptInterface
        fun putBytesChunk(id: String, offset: Int, b64: String): Boolean {
            val p = bytePending[id] ?: return false
            val bytes = try {
                Base64.decode(b64, Base64.DEFAULT)
            } catch (e: Exception) {
                return false
            }
            synchronized(p) {
                val end = offset + bytes.size
                if (offset < 0) return false
                if (end > p.out.size) {
                    var newSize = maxOf(p.out.size * 2, 1024)
                    while (newSize < end) newSize *= 2
                    p.out = p.out.copyOf(newSize)
                }
                System.arraycopy(bytes, 0, p.out, offset, bytes.size)
                if (end > p.maxEnd) p.maxEnd = end
            }
            return true
        }

        @JavascriptInterface
        fun onBytesResult(id: String, ok: Boolean, payload: String) {
            val p = bytePending[id] ?: return
            if (!ok) p.error = payload
            p.latch.countDown()
        }
    }

    /**
     * 以分块方式在原生层与 JS 之间传递二进制数据，避免构造数 MB 的 base64/JSON 字符串导致 OOM。
     */
    fun callBytes(handler: String, input: ByteArray, timeoutMs: Long = 60000L): ByteArray {
        if (BuildConfig.WASM_NATIVE) {
            val context = appContext ?: throw RuntimeException("JS runtime not attached")
            return NativeWasmRuntime.callBytes(context, handler, input)
        }
        ensureInit()
        val id = "b${ids.incrementAndGet()}"
        val p = BytePending(input.size)
        bytePending[id] = p
        byteInputs[id] = input
        try {
            val code = "window.__invokeBytes(${JSONObject.quote(id)}, ${JSONObject.quote(handler)}, ${input.size});"
            if (!dispatch(code, null)) {
                throw RuntimeException("JS dispatch timeout: $handler")
            }
            if (!p.latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                throw RuntimeException("JS bytes call timeout: $handler")
            }
            p.error?.let { throw RuntimeException("JS error($handler): $it") }
            synchronized(p) {
                return if (p.maxEnd == p.out.size) p.out else p.out.copyOf(p.maxEnd)
            }
        } finally {
            bytePending.remove(id)
            byteInputs.remove(id)
        }
    }

    fun call(handler: String, argsJson: String, timeoutMs: Long = 60000L): String {
        if (BuildConfig.WASM_NATIVE) {
            val context = appContext ?: throw RuntimeException("JS runtime not attached")
            return NativeWasmRuntime.call(context, handler, argsJson)
        }
        ensureInit()
        val id = "j${ids.incrementAndGet()}"
        val p = Pending()
        pending[id] = p
        val code = "window.__invoke(${JSONObject.quote(id)}, ${JSONObject.quote(handler)}, ${JSONObject.quote(argsJson)});"
        try {
            if (!dispatch(code, null)) {
                throw RuntimeException("JS dispatch timeout: $handler")
            }
            if (!p.latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                throw RuntimeException("JS call timeout: $handler")
            }
            p.error?.let { throw RuntimeException("JS error($handler): $it") }
            return p.result ?: ""
        } finally {
            pending.remove(id)
        }
    }

    /** WebView 能力探测，不走 __invoke handler。 */
    fun probeJson(): String {
        if (BuildConfig.WASM_NATIVE) return NativeWasmRuntime.probeJson()
        val script = """
            (function () {
              function can(src) { try { new Function('return ' + src); return true; } catch (e) { return false; } }
              return JSON.stringify({
                wasm: typeof WebAssembly !== 'undefined' && typeof WebAssembly.compile === 'function' && typeof WebAssembly.instantiate === 'function',
                wasmCompile: typeof WebAssembly !== 'undefined' && typeof WebAssembly.compile === 'function',
                textEncoder: typeof TextEncoder !== 'undefined',
                textDecoder: typeof TextDecoder !== 'undefined',
                promise: typeof Promise !== 'undefined',
                asyncAwait: can('(async function(){})'),
                arrowFunction: can('(()=>1)'),
                objectAssign: typeof Object.assign === 'function',
                ua: navigator.userAgent
              });
            })();
        """.trimIndent()
        return evaluate(script)
    }

    /** 直接执行诊断脚本，不走 __invoke handler */
    fun evaluate(script: String, timeoutMs: Long = 5000L): String {
        if (BuildConfig.WASM_NATIVE) throw RuntimeException("原生 wasm 运行时不支持 evaluate")
        ensureInit()
        val result = arrayOf<String?>(null)
        val done = CountDownLatch(1)
        val dispatched = dispatch(script) { value ->
            result[0] = value
            done.countDown()
        }
        if (!dispatched) throw RuntimeException("JS eval dispatch timeout")
        if (!done.await(timeoutMs, TimeUnit.MILLISECONDS)) throw RuntimeException("JS eval timeout")
        return result[0] ?: ""
    }
}
