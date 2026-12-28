package com.clearotttv.tv.provider

import java.security.SecureRandom

/**
 * 北京时间 App 的参数构造与签名，对应 NestJS src/btime/btime-auth.ts。
 * 用户接口（api.btime.com）与播放接口（app.api.btime.com）使用两套不同的签名算法。
 */
internal object BtimeAuth {
    const val APP_VERSION = "130100"
    const val APP_VERSION_NAME = "13.1.0"

    private const val APP_SECRET = "d1ebg72e85b817353de4e28efdc180d1"
    private const val API_SIGN_SALT = "shi!@#\$%^&*[xian!@#]*"

    /** 北京时间 App 的匿名设备 token（otoken），登录前用户接口 token 也使用该值 */
    const val DEVICE_TOKEN = "5c3f53b47f5d80145992c6d48a1aa2d7"
    private const val DEFAULT_API_TOKEN = "386d7cb2ea14889702f9ec7c2dcfda96"

    private const val OS_BUILD = "UQ1A.240205.12161153 release-keys"

    data class Credentials(
        val uid: String = "",
        val realUid: String = "",
        val sid: String = "",
        val token: String = "",
    )

    private val random = SecureRandom()

    /** 与 App 的 generateBtimeSalt 一致：4 字节随机数的 8 位小写十六进制 */
    private fun generateSalt(): String {
        val bytes = ByteArray(4)
        random.nextBytes(bytes)
        return HttpUtil.hex(bytes)
    }

    private fun nowSeconds(): String = (System.currentTimeMillis() / 1000L).toString()

    /**
     * api.btime.com 用户接口（验证码/登录/用户信息）公共参数。
     * 与 App 一致：登录前 token 使用匿名设备 token。
     */
    fun createUserParams(
        protocol: String,
        extra: Map<String, String> = emptyMap(),
        credentials: Credentials = Credentials(),
    ): LinkedHashMap<String, String> {
        val params = LinkedHashMap<String, String>()
        params["protocol"] = protocol
        params["ver"] = APP_VERSION
        params["carrier"] = "CHINA MOBILE"
        params["os_ver"] = "34"
        params["os"] = OS_BUILD
        params["src"] = "lx_android"
        params["push_id"] = ""
        params["os_type"] = "Android"
        params["net"] = "WIFI"
        params["pro"] = ""
        params["token"] = credentials.token.ifEmpty { DEVICE_TOKEN }
        params["sid"] = credentials.sid
        params["u_time"] = nowSeconds()
        for ((key, value) in extra) params[key] = value
        return params
    }

    /**
     * 与 App 的 retro_service_info/i 一致：
     * TreeMap 排序拼接参数（含随机 u_salt），追加 & + APP_SECRET 后 MD5，再拼上 u_salt。
     */
    fun signUserParams(params: Map<String, String>): LinkedHashMap<String, String> {
        val salt = generateSalt()
        val signed = LinkedHashMap(params)
        signed["u_salt"] = salt
        val joined = signed.keys.sorted().joinToString("&") { "$it=${signed[it]}" }
        signed["u_sign"] = HttpUtil.md5Hex("$joined&$APP_SECRET") + salt
        return signed
    }

    fun createUserApiParams(
        protocol: String,
        extra: Map<String, String> = emptyMap(),
        credentials: Credentials = Credentials(),
    ): LinkedHashMap<String, String> = signUserParams(createUserParams(protocol, extra, credentials))

    /** app.api.btime.com 播放接口公共参数 */
    fun createApiParams(
        extra: Map<String, String> = emptyMap(),
        credentials: Credentials = Credentials(),
    ): LinkedHashMap<String, String> {
        val params = LinkedHashMap<String, String>()
        params["protocol"] = "2"
        params["ver"] = APP_VERSION
        params["os_ver"] = "34"
        params["os"] = OS_BUILD
        params["device_model"] = "XIAOMI 2509FPN0BC"
        params["src"] = "lx_android"
        params["push_id"] = ""
        params["channel"] = "xiaomi"
        params["otoken"] = DEVICE_TOKEN
        params["os_release"] = "14"
        params["screen_resolution"] = "900x1600"
        params["total_ram_mb"] = "5944"
        params["token"] = credentials.token.ifEmpty { DEFAULT_API_TOKEN }
        params["sid"] = credentials.sid
        params["location_citycode"] = "local_110100_110000"
        params["carrier"] = "CHINA MOBILE"
        params["browse_mode"] = "1"
        params["webview_version"] = "146.0.7680.119"
        params["os_type"] = "Android"
        params["push_switch"] = "1"
        params["net"] = "WIFI"
        params["app_version_name"] = APP_VERSION_NAME
        params["timestamp"] = nowSeconds()
        params["is_emulator"] = "false"
        for ((key, value) in extra) params[key] = value
        params["sign"] = signApiParams(params)
        return params
    }

    /**
     * 与 App 的 retro_service_info/b 或 h 一致：
     * 参数按 key 排序拼接后追加盐，MD5 十六进制取 substring(3, 10)。
     */
    fun signApiParams(params: Map<String, String>): String {
        val joined = params.keys.filter { it != "sign" }.sorted()
            .joinToString("&") { "$it=${params[it]}" }
        return HttpUtil.md5Hex(joined + API_SIGN_SALT).substring(3, 10)
    }

    /** 与 JS 的 encodeURIComponent 一致：空格编码为 %20 而不是 + */
    fun encodeQuery(params: Map<String, String>): String =
        params.entries.joinToString("&") { "${encodeURIComponent(it.key)}=${encodeURIComponent(it.value)}" }

    private fun encodeURIComponent(value: String): String {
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
                sb.append(HEX[c ushr 4])
                sb.append(HEX[c and 0x0F])
            }
        }
        return sb.toString()
    }

    private const val HEX = "0123456789ABCDEF"
}
