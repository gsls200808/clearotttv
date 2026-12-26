package com.clearotttv.tv.provider

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.net.SocketTimeoutException
import java.security.KeyFactory
import java.security.spec.X509EncodedKeySpec
import java.util.UUID
import javax.crypto.Cipher

/**
 * 中国广电 App 短信验证码登录，对应 NestJS src/cbn/cbn-login.client.ts。
 * 登录成功后得到可用于播放鉴权请求头的 uId 与加盐 token。
 */
internal object CbnLoginClient {
    private const val LOGIN_HOST = "app.10099.com.cn"
    private const val LOGIN_BASE_PATH = "/contact-web"
    private const val APP_SIGN = "28d64596131187ece3d44c8a79d39cd2"
    private const val APP_VERSION = "2.3.4"
    private const val APP_VERSION_CODE = 234
    private const val TF_CHANNEL_ID = "1006"
    private const val CHANNEL_ID = "cd_20220516_503441"
    private const val APP_UA = "okhttp/3.14.9"
    private const val RSA_CHUNK_BYTES = 245

    private const val AAA_HOST = "aaa.5gtv.com.cn"
    private const val AAA_LOGIN_PATH = "/v1/user/outer_user_login"
    private const val AAA_LOGIN_SIGN_KEY = "zk7NtsWt2tHrS5nFcXCy"
    private const val CBN_TOKEN_SALT_KEY = "01234ibcp901234ibcp901234ibcp901"
    private const val CBN_TOKEN_SALT_SUFFIX = "832mn8\$jx105>ic=\"ct<"

    private const val PUBLIC_KEY_B64 =
        "MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEA4QJmWsYFtBbd/yoySbBAy7pBbfrgHr2SGSOGoBukd65IUqQ9uWhvzCN9r0nWESIXWW6FR2A5adHUFFeETucXGjU61BZxbLLf0ARL4F1NkkFMUF/D3GMY401+6TK8jVMxy4vLb6EKzlyZaI8jKBJ9jh0HMli6U7JHydsXstGRUnyx8Mu11bJ3+ZMUcKe51Zi+85Ez756EdZhGTXSY7pUAvh8/0Fea6mtsOs9OLMHbGMKAOE0alN1QdfqE3QMKgB58MVwlPY7uljelSocjNxCIS58CLvu1iWFrLvsCp8t3DavyA1OD/PPcXRrNLYZgzG5304/LAqfurOpU35AaB5tOnwIDAQAB"

    class CbnLoginError(message: String) : RuntimeException(message)

    data class LoginResult(val uid: String, val token: String, val message: String)

    private data class GwLoginData(
        val sessionId: String,
        val phone: String,
        val isGd: String,
        val provinceCode: String,
        val cityCode: String
    )

    fun sendVerifyCode(phone: String): String {
        val res = requestCbnLoginApi(
            "/api/login/getVerifyCode",
            linkedMapOf("type" to "1", "recieveNum" to phone)
        )
        val json = parseCbnResponse(res, "验证码")
        val data = json.optJSONObject("data")
        val respCode = textField(data, "respCode")
        val ok = json.opt("status")?.toString() == "000000" && (respCode.isEmpty() || respCode == "0000")
        if (!ok) {
            val message = textField(data, "respDesc").ifEmpty { textField(json, "message") }
                .ifEmpty { "验证码发送失败" }
            throw CbnLoginError(message)
        }
        return textField(data, "respDesc").ifEmpty { textField(json, "message") }.ifEmpty { "验证码已发送" }
    }

    fun loginBySms(phone: String, code: String): LoginResult {
        val res = requestCbnLoginApi(
            "/api/login/gwLogin",
            linkedMapOf(
                "loginType" to "1",
                "loginPhone" to phone,
                "loginPassWord" to code,
                "channelType" to "1"
            )
        )
        val json = parseCbnResponse(res, "登录")
        val ok = json.opt("status")?.toString() == "000000" && json.optBoolean("ok", true)
        if (!ok) {
            val message = textField(json, "message").ifEmpty { "中国广电登录失败" }
            throw CbnLoginError(message)
        }
        val gw = extractGwLoginData(json)
        if (gw.isGd.isEmpty()) throw CbnLoginError("中国广电登录响应缺少 isGd")
        val aaaRes = requestAaaLogin(gw, phone)
        val aaaJson = parseCbnResponse(aaaRes, "用户登录")
        return extractAaaLoginResult(aaaJson)
    }

    private fun requestCbnLoginApi(apiPath: String, payload: Map<String, Any>): HttpUtil.Response {
        val signed = LinkedHashMap<String, Any>(payload)
        signed["appSign"] = APP_SIGN
        signed["timestamp"] = System.currentTimeMillis()
        signed["tfChannelId"] = TF_CHANNEL_ID
        signed["v"] = APP_VERSION
        signed["vCode"] = APP_VERSION_CODE
        signed["channelId"] = CHANNEL_ID

        val access = HttpUtil.md5Hex(
            signed.keys.sorted().joinToString("&") { key -> "$key=${signed[key]}" }
        )
        val signedJson = JSONObject()
        for ((key, value) in signed) signedJson.put(key, value)
        val encrypted = encryptCbnAppPayload(signedJson.toString())
        val body = JSONObject().put("data", encrypted).toString()
        val headers = linkedMapOf(
            "Access" to access,
            "Content-Type" to "application/json; charset=utf-8",
            "User-Agent" to APP_UA
        )
        return try {
            HttpUtil.request(
                "https://$LOGIN_HOST$LOGIN_BASE_PATH$apiPath",
                "POST",
                headers,
                body.toByteArray(Charsets.UTF_8),
                15_000
            )
        } catch (e: SocketTimeoutException) {
            throw CbnLoginError("中国广电登录接口请求超时")
        } catch (e: Exception) {
            throw CbnLoginError(e.message ?: "中国广电登录接口请求失败")
        }
    }

    private fun encryptCbnAppPayload(json: String): String {
        val publicKey = KeyFactory.getInstance("RSA")
            .generatePublic(X509EncodedKeySpec(HttpUtil.b64Decode(PUBLIC_KEY_B64)))
        val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        val bytes = json.toByteArray(Charsets.UTF_8)
        val sb = StringBuilder()
        var offset = 0
        while (offset < bytes.size) {
            val end = minOf(offset + RSA_CHUNK_BYTES, bytes.size)
            val chunk = bytes.copyOfRange(offset, end)
            cipher.init(Cipher.ENCRYPT_MODE, publicKey)
            val encrypted = cipher.doFinal(chunk)
            sb.append(Base64.encodeToString(encrypted, Base64.NO_WRAP or Base64.NO_PADDING))
            offset = end
        }
        return sb.toString()
    }

    private fun parseCbnResponse(res: HttpUtil.Response, stage: String): JSONObject {
        val text = res.text()
        val json = try {
            JSONObject(text)
        } catch (e: Exception) {
            throw CbnLoginError("中国广电${stage}接口返回异常（HTTP ${res.status}）")
        }
        if (res.status !in 200..299) {
            val message = textField(json, "message")
            throw CbnLoginError(message.ifEmpty { "中国广电${stage}接口返回异常（HTTP ${res.status}）" })
        }
        return json
    }

    private fun textField(json: JSONObject?, key: String): String {
        if (json == null || !json.has(key) || json.isNull(key)) return ""
        return when (val value = json.opt(key)) {
            is String -> value.trim()
            is Number -> value.toString()
            else -> ""
        }
    }

    private fun extractGwLoginData(json: JSONObject): GwLoginData {
        val data = json.optJSONObject("data") ?: throw CbnLoginError("中国广电登录响应缺少会话信息")
        val sessionId = textField(data, "sessionId")
        if (sessionId.isEmpty()) throw CbnLoginError("中国广电登录成功但响应中缺少 sessionId")
        val addresses: JSONArray? = data.optJSONArray("consumerAddressList")
        val address = addresses?.optJSONObject(0)
        return GwLoginData(
            sessionId = sessionId,
            phone = textField(data, "loginPhone"),
            isGd = textField(data, "isGd"),
            provinceCode = textField(address, "provinceCode"),
            cityCode = textField(address, "cityCode")
        )
    }

    private fun extractAaaLoginResult(json: JSONObject): LoginResult {
        if (json.opt("code")?.toString() != "0") {
            val message = textField(json, "msg").ifEmpty { textField(json, "tip") }
                .ifEmpty { "中国广电用户登录失败" }
            throw CbnLoginError(message)
        }
        val data = json.optJSONObject("data") ?: throw CbnLoginError("中国广电登录成功但响应中缺少用户信息")
        val uid = textField(data, "UserId")
            .ifEmpty { textField(data, "userId") }
            .ifEmpty { textField(data, "uid") }
            .ifEmpty { textField(data, "id") }
        val rawToken = textField(data, "token").ifEmpty { textField(data, "Token") }
        if (uid.isEmpty() || rawToken.isEmpty()) throw CbnLoginError("中国广电登录成功但响应中缺少 uid 或 token")
        return LoginResult(uid, saltCbnToken(rawToken), "登录成功")
    }

    private fun requestAaaLogin(gw: GwLoginData, phone: String): HttpUtil.Response {
        val timestamp = System.currentTimeMillis().toString()
        val nonstr = UUID.randomUUID().toString()
        val loginSign = createLoginSign(phone, nonstr, timestamp)
        val payload = LinkedHashMap<String, String>()
        payload["isGd"] = gw.isGd
        payload["loginSign"] = loginSign
        payload["mobile"] = phone
        payload["source"] = "ZGGD"
        if (gw.provinceCode.isNotEmpty()) payload["provinceCode"] = gw.provinceCode
        if (gw.cityCode.isNotEmpty()) payload["cityCode"] = gw.cityCode
        val bodyJson = JSONObject()
        for ((key, value) in payload) bodyJson.put(key, value)
        val body = bodyJson.toString()
        val headers = linkedMapOf(
            "locInfo" to "{\"country\":\"\",\"province\":\"\",\"city\":\"\"}",
            "Content-Type" to "application/json; charset=UTF-8",
            "Accept" to "application/json",
            "channelId" to "cbn",
            "deviceType" to "2048",
            "releaseVersion" to "2.3.4",
            "releaseVersionCode" to "234",
            "sign" to CbnAuth.createSign(AAA_LOGIN_PATH),
            "uId" to "",
            "os" to "Android",
            "deviceId" to "110c1873b6584ccc",
            "API-VERSION" to "2",
            "orgCode" to "",
            "token" to "",
            "isGd" to "",
            "uisdk" to "1.8.4_1.3.7",
            "unionDeviceType" to "20481",
            "User-Agent" to APP_UA,
            "charset" to "utf-8",
            "timestamp" to timestamp,
            "nonstr" to nonstr
        )
        return try {
            HttpUtil.request(
                "https://$AAA_HOST$AAA_LOGIN_PATH",
                "POST",
                headers,
                body.toByteArray(Charsets.UTF_8),
                15_000
            )
        } catch (e: SocketTimeoutException) {
            throw CbnLoginError("中国广电用户登录接口请求超时")
        } catch (e: Exception) {
            throw CbnLoginError(e.message ?: "中国广电用户登录接口请求失败")
        }
    }

    /** 与 App 的 CBNLive.f 一致：MD5 后按 Java BigInteger(1, digest).toString(16) 去掉前导 0 */
    private fun createLoginSign(phone: String, nonstr: String, timestamp: String): String {
        val digest = HttpUtil.md5Hex(
            "mobile=$phone&nonstr=$nonstr&timestamp=$timestamp&key=$AAA_LOGIN_SIGN_KEY"
        )
        return digest.trimStart('0').ifEmpty { "0" }
    }

    /** 与 App 的 libsign Sign.salt(token, userId) 一致：固定后缀拼接后与 32 字节密钥循环异或再 base64 */
    private fun saltCbnToken(rawToken: String): String {
        val plain = (rawToken + CBN_TOKEN_SALT_SUFFIX).toByteArray(Charsets.UTF_8)
        val key = CBN_TOKEN_SALT_KEY.toByteArray(Charsets.ISO_8859_1)
        val encrypted = ByteArray(plain.size)
        for (i in plain.indices) {
            encrypted[i] = (plain[i].toInt() xor key[i % key.size].toInt()).toByte()
        }
        return Base64.encodeToString(encrypted, Base64.NO_WRAP)
    }
}
