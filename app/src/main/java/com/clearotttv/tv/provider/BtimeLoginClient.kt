package com.clearotttv.tv.provider

import org.json.JSONObject
import java.net.SocketTimeoutException

/**
 * 北京时间 App 短信验证码登录，对应 NestJS src/btime/btime-login.client.ts。
 * 登录成功后得到可用于播放鉴权的 uid、sid 与 token。
 */
internal object BtimeLoginClient {
    private const val USER_API_HOST = "api.btime.com"
    private const val USER_API_UA = "okhttp/4.10.0"

    class BtimeLoginError(message: String, val errno: String = "") : RuntimeException(message)

    data class LoginResult(
        val uid: String,
        val realUid: String,
        val sid: String,
        val token: String,
        val phone: String,
        val message: String,
    )

    private data class HttpResponse(val status: Int, val body: String)

    fun sendVerifyCode(phone: String): String {
        val params = BtimeAuth.createUserApiParams(
            "1",
            linkedMapOf(
                "rtime" to "",
                "mobile" to phone,
                "imgcode" to "",
                "vcode" to "",
                "ac" to "login",
            ),
        )
        val res = requestUserApi("/user/rcode", params)
        parseResponse(res, "验证码")
        return "验证码已发送"
    }

    fun loginBySms(phone: String, code: String): LoginResult {
        val params = BtimeAuth.createUserApiParams(
            "2",
            linkedMapOf(
                "mobile" to phone,
                "password" to "",
                "imgcode" to "",
                "vcode" to "",
                "code" to code,
                "invitation_code" to "",
                "flash_token" to "",
            ),
        )
        val res = requestUserApi("/user/login", params)
        val json = parseResponse(res, "登录")
        val result = extractUser(json, phone)
        return result.copy(phone = result.phone.ifEmpty { phone }, message = "登录成功")
    }

    fun getUserInfo(credentials: CredentialStore.BtimeCredentials, phone: String = ""): LoginResult {
        val params = BtimeAuth.createUserApiParams(
            "1",
            linkedMapOf(
                "sid" to credentials.sid,
                "real_uid" to credentials.realUid.ifEmpty { credentials.uid },
            ),
            BtimeAuth.Credentials(sid = credentials.sid, token = credentials.token),
        )
        val res = requestUserApi("/user/getinfo", params)
        val json = parseResponse(res, "用户信息")
        val rawData = json.opt("data")
        if (rawData !is JSONObject) throw BtimeLoginError("北京时间用户信息响应缺少用户数据")
        val data = rawData.opt("user") as? JSONObject ?: rawData
        return LoginResult(
            uid = textField(data, "uid").ifEmpty { textField(data, "user_id") }
                .ifEmpty { textField(data, "id") }.ifEmpty { credentials.uid },
            realUid = textField(data, "real_uid").ifEmpty { textField(data, "realUid") }
                .ifEmpty { credentials.realUid.ifEmpty { credentials.uid } },
            sid = textField(data, "sid").ifEmpty { credentials.sid },
            token = textField(data, "token").ifEmpty { credentials.token },
            phone = textField(data, "mobile").ifEmpty { phone },
            message = "凭据有效",
        )
    }

    /** 与 NestJS extractBtimeUser 一致：优先取 data.user，字段缺失即视为登录失败 */
    private fun extractUser(json: JSONObject, fallbackPhone: String): LoginResult {
        val rawData = json.opt("data")
        if (rawData !is JSONObject) throw BtimeLoginError("北京时间响应缺少用户信息")
        val data = rawData.opt("user") as? JSONObject ?: rawData
        val uid = textField(data, "uid").ifEmpty { textField(data, "user_id") }
            .ifEmpty { textField(data, "id") }
        val token = textField(data, "token")
        val sid = textField(data, "sid")
        if (uid.isEmpty() || token.isEmpty() || sid.isEmpty()) {
            throw BtimeLoginError("北京时间登录响应缺少 uid、token 或 sid")
        }
        return LoginResult(
            uid = uid,
            realUid = textField(data, "real_uid").ifEmpty { textField(data, "realUid") }.ifEmpty { uid },
            sid = sid,
            token = token,
            phone = textField(data, "mobile").ifEmpty { fallbackPhone },
            message = "登录成功",
        )
    }

    private fun requestUserApi(apiPath: String, params: Map<String, String>): HttpResponse {
        val url = "https://$USER_API_HOST$apiPath?${BtimeAuth.encodeQuery(params)}"
        val res = try {
            HttpUtil.request(
                url,
                "GET",
                linkedMapOf("User-Agent" to USER_API_UA, "Connection" to "Keep-Alive"),
                null,
                15000,
            )
        } catch (e: SocketTimeoutException) {
            throw BtimeLoginError("北京时间接口请求超时")
        } catch (e: Exception) {
            throw BtimeLoginError(e.message ?: "北京时间接口请求失败")
        }
        return HttpResponse(res.status, res.text())
    }

    private fun parseResponse(res: HttpResponse, stage: String): JSONObject {
        val json = try {
            JSONObject(res.body)
        } catch (e: Exception) {
            throw BtimeLoginError("北京时间${stage}接口返回异常（HTTP ${res.status}）")
        }
        if (res.status !in 200..299) {
            throw BtimeLoginError(
                textField(json, "errmsg").ifEmpty { "北京时间${stage}接口返回异常（HTTP ${res.status}）" },
                textField(json, "errno"),
            )
        }
        val errno = textField(json, "errno")
        if (errno != "0") {
            throw BtimeLoginError(
                textField(json, "errmsg").ifEmpty { "北京时间${stage}失败" },
                errno,
            )
        }
        return json
    }

    private fun textField(json: JSONObject, key: String): String {
        if (!json.has(key) || json.isNull(key)) return ""
        return when (val value = json.opt(key)) {
            is String -> value.trim()
            is Number -> value.toString()
            else -> ""
        }
    }
}
