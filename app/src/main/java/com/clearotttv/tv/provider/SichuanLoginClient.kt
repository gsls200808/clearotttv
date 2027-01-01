package com.clearotttv.tv.provider

import org.json.JSONObject

/**
 * 四川观察（长江云网关 gw.scgchc.com）登录客户端，对应 NestJS src/sichuan/sichuan-login.client.ts：
 * - 网关需先调 configs/main 拿 WAF Cookie；
 * - 发码走 v2（v1 已废弃），且服务端强制阿里云滑块票据 captchaVerifyParam；
 * - 短信登录换取 access_token/userId/refreshToken；
 * - 取流签名接口校验凭据有效性。
 */
object SichuanLoginClient {
    private const val GW_BASE = "https://gw.scgchc.com"
    private const val APP_UA = "scgc-app-android/10.6.1"
    private const val APP_DEVICE_TYPE = "android"
    private const val APP_VERSION = "10.6.1"
    private const val DEVICE_ID = "clearotttv-sichuan-credential"
    private const val VERIFY_STREAM_NAME = "sctv1.m3u8"

    class SichuanLoginError(message: String) : Exception(message)

    data class LoginResult(
        val token: String,
        val userId: String,
        val refreshToken: String,
        val phone: String,
    )

    private class GatewayResponse(val status: Int, val json: JSONObject)

    @Volatile
    private var cookie = ""

    private fun parseCookies(raw: String): String {
        val out = LinkedHashMap<String, String>()
        for (block in raw.split(Regex(""",\s*(?=[A-Za-z0-9_-]+=)"""))) {
            val pair = block.substringBefore(';').trim()
            val idx = pair.indexOf('=')
            if (idx > 0) out[pair.substring(0, idx).trim()] = pair.substring(idx + 1).trim()
        }
        return out.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    private fun request(
        path: String,
        method: String = "GET",
        body: ByteArray? = null,
        contentType: String? = null,
        token: String? = null,
        userId: String? = null,
    ): GatewayResponse {
        val headers = linkedMapOf(
            "User-Agent" to APP_UA,
            "deviceType" to APP_DEVICE_TYPE,
            "appVersion" to APP_VERSION,
            "deviceId" to DEVICE_ID,
        )
        if (!token.isNullOrEmpty()) {
            headers["Authorization"] = if (token.startsWith("Bearer ")) token else "Bearer $token"
        }
        if (!userId.isNullOrEmpty()) headers["userId"] = userId
        if (cookie.isNotEmpty()) headers["Cookie"] = cookie
        if (body != null && contentType != null) headers["Content-Type"] = contentType
        val res = HttpUtil.request(
            GW_BASE + path,
            method,
            headers,
            body,
            15000,
            false,
        )
        res.header("Set-Cookie")?.let { raw ->
            val parsed = parseCookies(raw)
            if (parsed.isNotEmpty()) cookie = parsed
        }
        val json = try {
            JSONObject(res.text())
        } catch (e: Exception) {
            JSONObject().put("rs", -1).put("error", res.text().take(200))
        }
        return GatewayResponse(res.status, json)
    }

    private fun errorText(json: JSONObject): String {
        for (key in listOf("error", "message")) {
            if (json.has(key) && !json.isNull(key)) {
                val text = json.opt(key)?.toString()?.trim().orEmpty()
                if (text.isNotEmpty()) return text
            }
        }
        return json.toString().take(160)
    }

    private fun check(json: JSONObject, status: Int, fallback: String) {
        if (status == 401 || json.opt("rs") == 401) {
            throw SichuanLoginError("暂未登录或 token 已经过期")
        }
        if (json.opt("rs") != 200) {
            throw SichuanLoginError(errorText(json).ifEmpty { fallback })
        }
    }

    /** 该网关要求先调 configs/main 拿 WAF cookie */
    private fun ensureWafCookie() {
        if (cookie.isNotEmpty()) return
        request("/app/v1/agent/configs/main")
    }

    /**
     * 发码：v1 已废弃（返回成功但不发短信），App 实际走 v2，且服务端 imageCaptchaStatus=1
     * 强制先过阿里云滑块，captchaVerifyParam 为滑块通过后的票据（由凭据页前端滑块提供）。
     */
    fun sendVerifyCode(phone: String, captchaVerifyParam: String): String {
        ensureWafCookie()
        val query = listOf(
            "mobile" to phone,
            "intentUrl" to "/v1/login/mobile",
            "requestMethod" to "POST",
            "captchaVerifyParam" to captchaVerifyParam,
        ).joinToString("&") { "${it.first}=${HttpUtil.urlEncode(it.second)}" }
        val res = request("/app/v2/captcha?$query")
        check(res.json, res.status, "验证码发送失败")
        return "验证码已发送"
    }

    fun loginBySms(phone: String, code: String): LoginResult {
        ensureWafCookie()
        val payload = JSONObject().put("mobile", phone).put("captcha", code).toString()
        val res = request(
            "/app/v1/login/mobile",
            "POST",
            payload.toByteArray(Charsets.UTF_8),
            "application/json",
        )
        check(res.json, res.status, "四川观察登录失败")
        val data = res.json.optJSONObject("data")
        val token = data?.optString("access_token").orEmpty()
        val userId = data?.optString("userId").orEmpty()
        val refreshToken = data?.optString("refresh_token").orEmpty()
        if (token.isEmpty() || userId.isEmpty() || refreshToken.isEmpty()) {
            throw SichuanLoginError("登录成功但网关响应缺少 token，请稍后重试")
        }
        return LoginResult(token, userId, refreshToken, phone)
    }

    /** 与 NestJS verifySichuanToken 一致：调用取流签名接口校验 access_token 是否有效 */
    fun verifyCredentials(credentials: CredentialStore.SichuanCredentials): String {
        val txTime = (System.currentTimeMillis() / 1000).toString()
        val query = "txTime=$txTime&streamName=${HttpUtil.urlEncode(VERIFY_STREAM_NAME)}"
        val res = request(
            "/app/v1/anti/getLiveSecret?$query",
            token = credentials.token,
            userId = credentials.userId,
        )
        check(res.json, res.status, "四川观察凭据校验失败")
        return "取流签名接口校验通过，凭据有效"
    }
}
