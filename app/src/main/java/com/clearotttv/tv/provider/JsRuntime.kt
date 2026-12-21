package com.clearotttv.tv.provider

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.ContextThemeWrapper
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * 基于隐藏 WebView 的 JS/WASM 运行时，用于复用原 NestJS 项目中的 wasm 加密/解密逻辑。
 * 需在设置 WebView 前在主线程创建；所有调用为同步阻塞。
 */
object JsRuntime {
    private const val ASSET_PAGE = "file:///android_asset/js/runtime.html"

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
    @Volatile private var webView: WebView? = null
    @Volatile private var initError: String? = null
    @Volatile private var appContext: Context? = null
    private val readyLatch = CountDownLatch(1)
    private val initLock = Any()
    @Volatile private var initialized = false

    fun attach(context: Context) {
        if (appContext == null) appContext = context.applicationContext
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
            val appCtx = context.applicationContext
            val done = CountDownLatch(1)
            mainHandler.post {
                try {
                    val ctx = ContextThemeWrapper(appCtx, android.R.style.Theme_DeviceDefault)
                    val wv = WebView(ctx)
                    val settings = wv.settings
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = false
                    settings.allowFileAccess = true
                    @Suppress("DEPRECATION")
                    settings.allowFileAccessFromFileURLs = true
                    @Suppress("DEPRECATION")
                    settings.allowUniversalAccessFromFileURLs = true
                    wv.setBackgroundColor(0)
                    wv.webViewClient = object : WebViewClient() {
                        override fun onReceivedError(
                            view: WebView?,
                            errorCode: Int,
                            description: String?,
                            failingUrl: String?,
                        ) {
                            android.util.Log.e("JsRuntime", "webview error $errorCode $description @ $failingUrl")
                        }
                    }
                    wv.webChromeClient = object : android.webkit.WebChromeClient() {
                        override fun onConsoleMessage(msg: android.webkit.ConsoleMessage?): Boolean {
                            if (msg != null) {
                                android.util.Log.w(
                                    "JsRuntime",
                                    "console ${msg.messageLevel()} ${msg.message()} @${msg.sourceId()}:${msg.lineNumber()}",
                                )
                            }
                            return true
                        }
                    }
                    wv.addJavascriptInterface(Bridge(), "AndroidBridge")
                    webView = wv
                    wv.loadUrl(ASSET_PAGE)
                } catch (e: Throwable) {
                    initError = e.message ?: e.javaClass.simpleName
                    readyLatch.countDown()
                } finally {
                    done.countDown()
                }
            }
            done.await(15, TimeUnit.SECONDS)
            if (readyLatch.await(25, TimeUnit.SECONDS)) {
                if (initError == null && webView == null) initError = "WebView unavailable"
            } else if (initError == null) {
                initError = "JS runtime init timeout"
            }
            // 给模块初始加载留出短暂缓冲
            Thread.sleep(200)
            initialized = true
            if (initError != null) throw RuntimeException("JS runtime unavailable: $initError")
        }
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
        ensureInit()
        val id = "b${ids.incrementAndGet()}"
        val p = BytePending(input.size)
        bytePending[id] = p
        byteInputs[id] = input
        try {
            val code = "window.__invokeBytes(${JSONObject.quote(id)}, ${JSONObject.quote(handler)}, ${input.size});"
            val posted = CountDownLatch(1)
            mainHandler.post {
                val wv = webView
                if (wv == null) {
                    p.error = "WebView not initialized"
                    p.latch.countDown()
                } else {
                    try {
                        if (Build.VERSION.SDK_INT >= 19) {
                            wv.evaluateJavascript(code, null)
                        } else {
                            wv.loadUrl("javascript:$code")
                        }
                    } catch (e: Throwable) {
                        p.error = e.message ?: e.javaClass.simpleName
                        p.latch.countDown()
                    }
                }
                posted.countDown()
            }
            if (!posted.await(15, TimeUnit.SECONDS)) {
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
        ensureInit()
        val id = "j${ids.incrementAndGet()}"
        val p = Pending()
        pending[id] = p
        val code = "window.__invoke(${JSONObject.quote(id)}, ${JSONObject.quote(handler)}, ${JSONObject.quote(argsJson)});"
        val posted = CountDownLatch(1)
        mainHandler.post {
            val wv = webView
            if (wv == null) {
                p.error = "WebView not initialized"
                p.latch.countDown()
            } else {
                try {
                    if (Build.VERSION.SDK_INT >= 19) {
                        wv.evaluateJavascript(code, null)
                    } else {
                        wv.loadUrl("javascript:$code")
                    }
                } catch (e: Throwable) {
                    p.error = e.message ?: e.javaClass.simpleName
                    p.latch.countDown()
                }
            }
            posted.countDown()
        }
        if (!posted.await(15, TimeUnit.SECONDS)) {
            pending.remove(id)
            throw RuntimeException("JS dispatch timeout: $handler")
        }
        if (!p.latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            pending.remove(id)
            throw RuntimeException("JS call timeout: $handler")
        }
        p.error?.let { throw RuntimeException("JS error($handler): $it") }
        return p.result ?: ""
    }

    /** 直接执行诊断脚本，不走 __invoke handler */
    fun evaluate(script: String, timeoutMs: Long = 5000L): String {
        ensureInit()
        val result = arrayOf<String?>(null)
        val done = CountDownLatch(1)
        val posted = CountDownLatch(1)
        mainHandler.post {
            val wv = webView
            if (wv == null) {
                done.countDown()
            } else {
                try {
                    wv.evaluateJavascript(script) { value ->
                        result[0] = value
                        done.countDown()
                    }
                } catch (e: Throwable) {
                    result[0] = "error: ${e.message ?: e.javaClass.simpleName}"
                    done.countDown()
                }
            }
            posted.countDown()
        }
        if (!posted.await(10, TimeUnit.SECONDS)) throw RuntimeException("JS eval dispatch timeout")
        if (!done.await(timeoutMs, TimeUnit.MILLISECONDS)) throw RuntimeException("JS eval timeout")
        return result[0] ?: ""
    }
}
