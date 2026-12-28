package com.clearotttv.tv.provider

import android.util.Base64
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 天翼超高清 H5 短信验证码登录：先取图形验证码，再发短信，最后用验证码登录换 c_t_id。
 * 对应 NestJS src/tianyi/tianyi-login.client.ts。
 */
internal object TianyiLoginClient {
    class TianyiLoginError(message: String, val code: String = "") : RuntimeException(message)

    data class CaptchaResult(val captchaId: String, val salt: String, val image: String)

    data class LoginResult(
        val uid: String,
        val ctId: String,
        val phone: String,
        val message: String,
    )

    private data class CaptchaSession(val ctId: String, val salt: String, val expiresAt: Long)

    private val captchaSessions = ConcurrentHashMap<String, CaptchaSession>()
    private val phoneSessions = ConcurrentHashMap<String, String>()

    /** 天翼发送短信前需要图形验证码，/bff/apis/gen/captcha 返回 SVG 并下发 c_t_id */
    fun getCaptcha(): CaptchaResult {
        val salt = System.currentTimeMillis().toString()
        val res = TianyiBff.httpRequest(
            "${TianyiAuth.BASE_URL}/bff/apis/gen/captcha?t=$salt",
            "GET",
            linkedMapOf("User-Agent" to TianyiAuth.H5_UA, "Accept" to "image/*,*/*"),
            null,
            15000,
        )
        if (res.status !in 200..299) {
            throw TianyiLoginError("图形验证码获取失败（HTTP ${res.status}）")
        }
        val ctId = TianyiAuth.extractCtId(res.header("Set-Cookie"))
        if (ctId.isEmpty()) throw TianyiLoginError("图形验证码响应缺少会话标识")
        val captchaId = UUID.randomUUID().toString()
        captchaSessions[captchaId] = CaptchaSession(ctId, salt, System.currentTimeMillis() + 5 * 60 * 1000)
        if (captchaSessions.size > 40) {
            val now = System.currentTimeMillis()
            for ((k, v) in captchaSessions) {
                if (v.expiresAt <= now || captchaSessions.size > 40) captchaSessions.remove(k, v)
            }
        }
        val image = "data:image/svg+xml;base64," + Base64.encodeToString(res.body, Base64.NO_WRAP)
        return CaptchaResult(captchaId, salt, image)
    }

    fun sendVerifyCode(phone: String, imgcode: String, salt: String, captchaId: String): String {
        val session = captchaSessions[captchaId]
        if (session == null || session.expiresAt <= System.currentTimeMillis() || session.salt != salt) {
            throw TianyiLoginError("图形验证码已过期，请重新获取")
        }
        val body = JSONObject()
            .put("phone", TianyiAuth.encryptPhone(phone))
            .put("imgcode", imgcode)
            .put("salt", salt)
            .toString()
        val result = TianyiBff.bffRequest(
            "/bff/apis/user/sendmsg",
            method = "POST",
            jsonBody = body,
            ctId = session.ctId,
        )
        val json = TianyiBff.parseJson(result, "验证码")
        TianyiBff.checkResult(json, "验证码")
        val ctId = TianyiAuth.extractCtId(result.setCookie).ifEmpty { session.ctId }
        phoneSessions[phone] = ctId
        return "验证码已发送"
    }

    fun loginBySms(phone: String, code: String, ctId: String = ""): LoginResult {
        val effectiveCtId = ctId.ifEmpty { phoneSessions[phone].orEmpty() }
        val body = JSONObject()
            .put("mobile", TianyiAuth.encryptPhone(phone))
            .put("msgcode", code)
            .toString()
        val result = TianyiBff.bffRequest(
            "/bff/apis/user/msglogin",
            method = "POST",
            jsonBody = body,
            ctId = effectiveCtId,
        )
        val json = TianyiBff.parseJson(result, "登录")
        TianyiBff.checkResult(json, "登录")
        val info = TianyiBff.infoOf(json)
        val ctIdFromResponse = TianyiAuth.extractCtId(result.setCookie)
            .ifEmpty { TianyiBff.textField(info, "c_t_id") }
            .ifEmpty { TianyiBff.textField(info, "token") }
            .ifEmpty { effectiveCtId }
        if (ctIdFromResponse.isEmpty()) throw TianyiLoginError("天翼登录响应缺少会话凭据 c_t_id")
        phoneSessions.remove(phone)
        return LoginResult(
            uid = TianyiBff.textField(info, "uid")
                .ifEmpty { TianyiBff.textField(info, "userId") }
                .ifEmpty { TianyiBff.textField(info, "user_id") },
            ctId = ctIdFromResponse,
            phone = TianyiBff.textField(info, "mobile")
                .ifEmpty { TianyiBff.textField(info, "phone") }
                .ifEmpty { phone },
            message = "登录成功",
        )
    }

    fun getUserInfo(ctId: String, phone: String = ""): LoginResult {
        val result = TianyiBff.bffRequest("/bff/apis/user/userinfo", ctId = ctId)
        val json = TianyiBff.parseJson(result, "用户信息")
        TianyiBff.checkResult(json, "用户信息")
        val info = TianyiBff.infoOf(json)
        return LoginResult(
            uid = TianyiBff.textField(info, "uid")
                .ifEmpty { TianyiBff.textField(info, "userId") }
                .ifEmpty { TianyiBff.textField(info, "user_id") },
            ctId = TianyiAuth.extractCtId(result.setCookie).ifEmpty { ctId },
            phone = TianyiBff.textField(info, "mobile")
                .ifEmpty { TianyiBff.textField(info, "phone") }
                .ifEmpty { phone },
            message = "凭据有效",
        )
    }
}
