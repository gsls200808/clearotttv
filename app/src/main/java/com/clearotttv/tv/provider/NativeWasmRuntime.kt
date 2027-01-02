package com.clearotttv.tv.provider

import android.content.Context
import android.os.Build
import android.util.Base64
import android.util.Log
import com.bu.cc.tv.NativeH5eDecryptor
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Comparator
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 面向 Android 4.x（无 WebAssembly 的 WebView）的原生 wasm 运行时（wasm3）。
 *
 * 仅用于 liteWasm 制品：覆盖咪咕 p83 / gateway 解密 / mgprtcl replay、央视频 keygen 签名与 CMG 分片解密，
 * 其余 handler 不支持时快速抛错，不再启动隐藏 WebView。
 */
object NativeWasmRuntime {
    private const val KIND_P83 = 1
    private const val KIND_GATEWAY = 2
    private const val KIND_MGPRTCL = 3
    private const val KIND_KEYGEN = 4
    private const val KIND_CMG = 5
    private const val TAG = "YspPerf"

    private const val ASSET_P83 = "js/migu/p83.wasm"
    private const val ASSET_GATEWAY = "js/migu/gateway-crypto.wasm"
    private const val ASSET_MGPRTCL = "js/migu/mgprtcl.wasm"
    private const val ASSET_MG_PATCH = "js/migu/mgprtcl-patch.json"
    private const val ASSET_KEYGEN = "js/ysp/keygen_bg.wasm"
    private const val ASSET_CMG = "js/ysp/cmg.wasm"
    private const val ASSET_CMG_JSON = "js/ysp/CMGPlayer.json"
    private const val ASSET_CMG_DATA = "js/ysp/cmg_data.bin"

    private val lock = Any()
    @Volatile private var appContext: Context? = null
    private var libraryReady = false
    private var libraryError: String? = null
    private var loaded = false
    @Volatile private var initError: String? = null

    private var p83Handle = 0L
    private var gatewayHandle = 0L
    private var mgHandle = 0L
    private var keygenHandle = 0L
    private var cmgHandle = 0L

    fun attach(context: Context) {
        appContext = context.applicationContext
    }

    fun engineName(): String = "wasm3 原生运行时"

    fun lastInitError(): String? = initError ?: libraryError

    fun probeJson(): String {
        val ok = selfTest()
        return JSONObject()
            .put("native", true)
            .put("wasm", ok)
            .put("wasmCompile", ok)
            .put("textEncoder", ok)
            .put("textDecoder", ok)
            .put("promise", ok)
            .put("asyncAwait", ok)
            .put("arrowFunction", ok)
            .put("objectAssign", ok)
            .put("ua", "wasm3 native (Android ${Build.VERSION.RELEASE})")
            .put("error", lastInitError() ?: "")
            .toString()
    }

    fun selfTest(): Boolean = synchronized(lock) {
        try {
            val context = appContext ?: throw RuntimeException("native wasm runtime not attached")
            ensureLoadedLocked(context)
            val out = p83CallLocked(p83Handle, "a91f", arrayOf("selftest-client", "", "h5", "prd"))
            if (out.isEmpty()) throw RuntimeException("p83 self-test returned empty result")
            gatewayDecryptLocked(gatewayHandle, "")
            val sig = keygenSignLocked(keygenHandle, arrayOf("selftest-app", "selftest-guid", "selftest-token", "selftest-input", "1700000000000"))
            if (sig.isEmpty()) throw RuntimeException("keygen self-test returned empty result")
            if (!NativeH5eDecryptor.supportsStreamingTransportStream()) {
                throw RuntimeException("h5e decryptor unavailable")
            }
            initError = null
            true
        } catch (t: Throwable) {
            initError = t.message ?: t.javaClass.simpleName
            false
        }
    }

    private inline fun <T> withLockWait(handler: String, block: () -> T): T {
        val t0 = System.nanoTime()
        return synchronized(lock) {
            val waitMs = (System.nanoTime() - t0) / 1_000_000
            if (waitMs >= 50) Log.i(TAG, "wasm lock wait ${waitMs}ms handler=$handler")
            block()
        }
    }

    fun call(context: Context, handler: String, argsJson: String): String = withLockWait(handler) {
        try {
            ensureLoadedLocked(context)
            when (handler) {
                "migu_p83" -> {
                    val arr = JSONArray(argsJson)
                    val name = jsString(arr.opt(0))
                    val argc = arr.length() - 1
                    val args = Array(maxOf(argc, 0)) { i -> jsString(arr.opt(i + 1)) }
                    p83CallLocked(p83Handle, name, args)
                }
                "migu_gateway_decrypt" -> {
                    val arr = JSONArray(argsJson)
                    gatewayDecryptLocked(gatewayHandle, jsString(arr.opt(0)))
                }
                "migu_mg_replay" -> {
                    val arr = JSONArray(argsJson)
                    val obj = arr.optJSONObject(0) ?: JSONObject()
                    val fields = Array(7) { i -> fieldText(obj, MG_FIELDS[i]) }
                    val bytes = Array(7) { i -> fields[i].toByteArray(Charsets.UTF_8) }
                    val out = NativeWasm.nativeMgReplay(mgHandle, bytes)
                        ?: throw RuntimeException("mg_replay returned null")
                    String(out, Charsets.UTF_8)
                }
                "ysp_sign" -> {
                    val arr = JSONArray(argsJson)
                    val appid = jsString(arr.opt(0))
                    val guid = jsString(arr.opt(1))
                    val token = jsString(arr.opt(2))
                    val input = jsString(arr.opt(3))
                    val ts = System.currentTimeMillis().toString()
                    val sig = keygenSignLocked(keygenHandle, arrayOf(appid, guid, token, input, ts))
                    "$sig-$input"
                }
                "ysp_sign_locale_string" -> {
                    val arr = JSONArray(argsJson)
                    val obj = arr.optJSONObject(0) ?: JSONObject()
                    localeString(obj)
                }
                "gdtv_sign" -> {
                    val arr = JSONArray(argsJson)
                    val method = jsString(arr.opt(0)).ifEmpty { "GET" }.uppercase(Locale.ROOT)
                    val url = jsString(arr.opt(1))
                    val deviceId = jsString(arr.opt(2))
                    val client = jsString(arr.opt(3)).ifEmpty { "WEB_PC" }
                    val ts = System.currentTimeMillis()
                    val mac = Mac.getInstance("HmacSHA256")
                    mac.init(SecretKeySpec(GDTV_CA_SECRET.toByteArray(Charsets.UTF_8), "HmacSHA256"))
                    val signText = "$method\n$url\n$ts\n"
                    val signature = Base64.encodeToString(
                        mac.doFinal(signText.toByteArray(Charsets.UTF_8)),
                        Base64.NO_WRAP
                    )
                    JSONObject()
                        .put("Content-Type", "application/json")
                        .put("X-ITOUCHTV-Ca-Timestamp", ts)
                        .put("X-ITOUCHTV-Ca-Signature", signature)
                        .put("X-ITOUCHTV-Ca-Key", GDTV_CA_KEY)
                        .put("X-ITOUCHTV-CLIENT", client)
                        .put("X-ITOUCHTV-DEVICE-ID", deviceId)
                        .toString()
                }
                else -> throw RuntimeException("原生 wasm 运行时不支持 handler: $handler")
            }
        } catch (t: Throwable) {
            throw RuntimeException("native wasm error($handler): ${t.message ?: t.javaClass.simpleName}")
        }
    }

    fun callBytes(context: Context, handler: String, input: ByteArray): ByteArray = withLockWait(handler) {
        if (handler == "cctv_decrypt") {
            if (input.isEmpty()) return input
            try {
                NativeH5eDecryptor.setSpsCompatibilityMode(true)
                var out = NativeH5eDecryptor.decryptTransportStream(input)
                if (out == null) {
                    NativeH5eDecryptor.releaseThreadContext()
                    out = NativeH5eDecryptor.decryptTransportStream(input)
                }
                if (out == null || out.isEmpty()) {
                    throw RuntimeException("h5e decrypt rejected transport stream")
                }
                out
            } catch (t: Throwable) {
                throw RuntimeException("native h5e error($handler): ${t.message ?: t.javaClass.simpleName}", t)
            } finally {
                try {
                    NativeH5eDecryptor.releaseThreadContext()
                } catch (_: Throwable) {
                }
            }
        } else if (handler == "ysp_cmg_decrypt") {
            if (input.isEmpty()) return input
            try {
                val out = NativeCmg.nativeDecrypt(input)
                if (out == null || out.isEmpty()) input else out
            } catch (t: Throwable) {
                throw RuntimeException("native cmg error($handler): ${t.message ?: t.javaClass.simpleName}", t)
            }
        } else {
            try {
                ensureLoadedLocked(context)
            } catch (t: Throwable) {
                throw RuntimeException("native wasm error($handler): ${t.message ?: t.javaClass.simpleName}")
            }
            throw RuntimeException("原生 wasm 运行时不支持二进制 handler: $handler")
        }
    }

    private fun ensureLibraryLocked(): Boolean {
        if (libraryReady) return true
        val err = libraryError
        if (err != null) throw RuntimeException(err)
        return try {
            System.loadLibrary("clearwasm")
            libraryReady = true
            true
        } catch (t: Throwable) {
            val msg = "加载原生 wasm 库 libclearwasm.so 失败: ${t.message ?: t.javaClass.simpleName}"
            libraryError = msg
            throw RuntimeException(msg)
        }
    }

    private fun ensureLoadedLocked(context: Context) {
        if (loaded) return
        ensureLibraryLocked()
        try {
            val ctx = context.applicationContext
            val p83 = readAsset(ctx, ASSET_P83)
            val gateway = readAsset(ctx, ASSET_GATEWAY)
            val mg = readAsset(ctx, ASSET_MGPRTCL)
            val patch = buildPatch(readAsset(ctx, ASSET_MG_PATCH))
            val keygen = readAsset(ctx, ASSET_KEYGEN)
            val cmg = readAsset(ctx, ASSET_CMG)
            val cmgPatch = buildCmgPatch(
                readAsset(ctx, ASSET_CMG_JSON),
                readAsset(ctx, ASSET_CMG_DATA)
            )

            p83Handle = loadOrThrow(KIND_P83, p83, null, "p83")
            gatewayHandle = loadOrThrow(KIND_GATEWAY, gateway, null, "gateway")
            mgHandle = loadOrThrow(KIND_MGPRTCL, mg, patch, "mgprtcl")
            keygenHandle = loadOrThrow(KIND_KEYGEN, keygen, null, "keygen")
            cmgHandle = loadOrThrow(KIND_CMG, cmg, cmgPatch, "cmg")
            loaded = true
            initError = null
        } catch (t: Throwable) {
            initError = t.message ?: t.javaClass.simpleName
            throw RuntimeException(initError)
        }
    }

    private fun readAsset(context: Context, path: String): ByteArray {
        return context.assets.open(path).use { it.readBytes() }
    }

    private fun buildPatch(jsonBytes: ByteArray): ByteArray {
        val arr = JSONArray(String(jsonBytes, Charsets.UTF_8))
        val entries = ArrayList<Pair<Int, ByteArray>>()
        var total = 4
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            val start = obj.getInt("start")
            val data = Base64.decode(obj.getString("data"), Base64.DEFAULT)
            entries.add(start to data)
            total += 8 + data.size
        }
        val buf = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(entries.size)
        for ((start, data) in entries) {
            buf.putInt(start)
            buf.putInt(data.size)
            buf.put(data)
        }
        return buf.array()
    }

    private fun buildCmgPatch(jsonBytes: ByteArray, dataBytes: ByteArray): ByteArray {
        val buf = ByteBuffer.allocate(4 + jsonBytes.size + dataBytes.size).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(jsonBytes.size)
        buf.put(jsonBytes)
        buf.put(dataBytes)
        return buf.array()
    }

    private fun loadOrThrow(kind: Int, wasm: ByteArray, patches: ByteArray?, name: String): Long {
        val h = NativeWasm.nativeLoad(kind, wasm, patches)
        if (h == 0L) {
            throw RuntimeException("加载 $name 模块失败: ${NativeWasm.nativeLastError()}")
        }
        return h
    }

    private fun p83CallLocked(handle: Long, funcName: String, args: Array<String>): String {
        val fnBytes = funcName.toByteArray(Charsets.UTF_8)
        val argBytes = Array(args.size) { i -> args[i].toByteArray(Charsets.UTF_8) }
        val out = NativeWasm.nativeP83Call(handle, fnBytes, argBytes)
            ?: throw RuntimeException("p83 $funcName returned null")
        return String(out, Charsets.UTF_8)
    }

    private fun gatewayDecryptLocked(handle: Long, input: String): String {
        val out = NativeWasm.nativeGatewayDecrypt(handle, input.toByteArray(Charsets.UTF_8))
            ?: throw RuntimeException("gateway_decrypt returned null")
        return String(out, Charsets.UTF_8)
    }

    private fun keygenSignLocked(handle: Long, fields: Array<String>): String {
        val bytes = Array(fields.size) { i -> fields[i].toByteArray(Charsets.UTF_8) }
        val out = NativeWasm.nativeKeygenSign(handle, bytes)
            ?: throw RuntimeException("keygen sign returned null")
        return String(out, Charsets.UTF_8)
    }

    private fun localeString(obj: JSONObject): String {
        val keys = ArrayList<String>()
        val it = obj.keys()
        while (it.hasNext()) keys.add(it.next())
        keys.sortWith(Comparator<String> { a, b ->
            val c = a.compareTo(b, ignoreCase = true)
            if (c != 0) c else a.compareTo(b)
        })
        val sb = StringBuilder()
        for ((idx, k) in keys.withIndex()) {
            if (idx > 0) sb.append('&')
            sb.append(k).append('=').append(decodeUri(jsString(obj.opt(k))))
        }
        return sb.toString()
    }

    private fun fieldText(obj: JSONObject, key: String): String {
        val v = obj.opt(key)
        if (v == null || v === JSONObject.NULL) return ""
        return jsString(v)
    }

    private fun jsString(v: Any?): String = when (v) {
        null, JSONObject.NULL -> ""
        is String -> v
        is Boolean -> if (v) "true" else "false"
        is Double -> {
            if (!v.isNaN() && !v.isInfinite() && v == Math.floor(v) && Math.abs(v) < 1e15) {
                v.toLong().toString()
            } else {
                v.toString()
            }
        }
        is Float -> {
            val d = v.toDouble()
            if (!d.isNaN() && !d.isInfinite() && d == Math.floor(d) && Math.abs(d) < 1e15) {
                d.toLong().toString()
            } else {
                v.toString()
            }
        }
        is Number -> v.toString()
        else -> v.toString()
    }

    private fun hexVal(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }

    private fun decodeUri(value: String): String {
        if (value.indexOf('%') < 0) return value
        val sb = StringBuilder(value.length)
        val reserved = ";/?:@&=+$,#"
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            if (ch != '%' || i + 2 >= value.length) {
                sb.append(ch)
                i++
                continue
            }
            val hi = hexVal(value[i + 1])
            val lo = hexVal(value[i + 2])
            if (hi < 0 || lo < 0) {
                sb.append(ch)
                i++
                continue
            }
            val b = (hi shl 4) or lo
            if (b < 0x80) {
                val c = b.toChar()
                if (reserved.indexOf(c) >= 0) {
                    sb.append(value, i, i + 3)
                } else {
                    sb.append(c)
                }
                i += 3
            } else {
                val start = i
                val bytes = ArrayList<Byte>()
                while (i + 2 < value.length && value[i] == '%') {
                    val h = hexVal(value[i + 1])
                    val l = hexVal(value[i + 2])
                    if (h < 0 || l < 0) break
                    val bb = (h shl 4) or l
                    if (bb < 0x80) break
                    bytes.add((bb and 0xff).toByte())
                    i += 3
                }
                if (bytes.isEmpty()) {
                    sb.append(ch)
                    i = start + 1
                } else {
                    sb.append(String(bytes.toByteArray(), Charsets.UTF_8))
                }
            }
        }
        return sb.toString()
    }

    private const val GDTV_CA_KEY = "89541943007407288657755311868534"
    private const val GDTV_CA_SECRET = "dfkcY1c3sfuw1Cii9DWj8UO3iQy2hqlDxyvDXd1oVMxwYVDSgeB6phO9eW1dfuwX"

    private val MG_FIELDS = arrayOf(
        "ProgramID", "timestamp", "userid", "puData", "Channel_ID", "factor", "mode",
    )
}
