package com.clearotttv.tv.provider

import android.util.Base64
import org.json.JSONObject
import java.security.KeyFactory
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher

/** 凤凰秀账号登录，用于凭据校验以及换取 FHD 播放 token。 */
internal object FhxAuth {
    private const val LOGIN_URL = "http://m.fengshows.com/user/oauth/login"
    // 凤凰秀客户端访问票据：用内置 RSA 公钥对固定明文做 PKCS1 加密，服务端解密校验
    private const val TICKET_PUBLIC_KEY =
        "MIGfMA0GCSqGSIb3DQEBAQUAA4GNADCBiQKBgQCsMwDFK9QtawzMO7Df8clvO/gmVbpJ10CRz8uvq2pH4+700yURMgHWiMsIsUza0MPEgIffCAFtn4n0wk+arEcm2/vQd+5ebe0urgpGjl64SST0BxMSNgOWHCmKe7jVNWx6OusSUasDD+ieXChjjMDAaoH0Qx2g2Lg5Zu00abJv+QIDAQAB"
    private const val TICKET_PLAIN = "\$2k4Yk84Mo0O!"

    @Volatile
    private var cachedTicket: String? = null

    data class LoginResult(val token: String, val message: String)

    fun login(user: String, password: String): LoginResult {
        val ticket = accessTicket()
        if (ticket.isEmpty()) return LoginResult("", "无法生成凤凰秀访问票据")
        val body = JSONObject()
            .put("phone", user)
            .put("password", password)
            .put("code", "86")
            .put("ticket", ticket)
            .toString()
        val response = try {
            HttpUtil.postJson(LOGIN_URL, body, emptyMap(), 10_000)
        } catch (e: Exception) {
            return LoginResult("", e.message ?: "凤凰秀登录请求失败")
        }
        val text = response.text()
        val json = try {
            JSONObject(text)
        } catch (e: Exception) {
            null
        }
        if (response.status !in 200..299) {
            val message = json?.let { firstNonEmpty(it, "message", "msg", "error") }
                ?: "凤凰秀登录接口返回异常（HTTP ${response.status}）"
            return LoginResult("", message)
        }
        val token = optString(json?.optJSONObject("data"), "token")
        if (token.isNotEmpty()) {
            return LoginResult(token, "登录成功，已获取 token")
        }
        val message = json?.let { firstNonEmpty(it, "message", "msg", "error") }
            ?: (if (json == null && text.isNotBlank()) text else null)
            ?: "凤凰秀登录未返回 token"
        return LoginResult("", message)
    }

    private fun accessTicket(): String {
        val cached = cachedTicket
        if (cached != null) return cached
        synchronized(this) {
            val again = cachedTicket
            if (again != null) return again
            val ticket = try {
                val keyBytes = Base64.decode(TICKET_PUBLIC_KEY, Base64.DEFAULT)
                val publicKey = KeyFactory.getInstance("RSA")
                    .generatePublic(X509EncodedKeySpec(keyBytes))
                val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
                cipher.init(Cipher.ENCRYPT_MODE, publicKey)
                Base64.encodeToString(
                    cipher.doFinal(TICKET_PLAIN.toByteArray(Charsets.US_ASCII)),
                    Base64.NO_WRAP
                )
            } catch (e: Exception) {
                ""
            }
            if (ticket.isNotEmpty()) cachedTicket = ticket
            return ticket
        }
    }

    private fun optString(json: JSONObject?, key: String): String {
        if (json == null || !json.has(key) || json.isNull(key)) return ""
        return json.opt(key)?.toString()?.trim().orEmpty()
    }

    private fun firstNonEmpty(json: JSONObject, vararg keys: String): String? {
        for (key in keys) {
            val value = optString(json, key)
            if (value.isNotEmpty()) return value
        }
        return null
    }
}
