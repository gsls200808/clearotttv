package com.clearotttv.tv.provider

import org.json.JSONObject

/** 凤凰秀账号登录，用于凭据校验以及换取 FHD 播放 token。 */
internal object FhxAuth {
    private const val LOGIN_URL = "http://m.fengshows.com/user/oauth/login"

    data class LoginResult(val token: String, val message: String)

    fun login(user: String, password: String, ticket: String): LoginResult {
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
