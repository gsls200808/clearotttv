package com.clearotttv.tv.provider

import org.json.JSONObject
import java.net.URL

/**
 * 天翼超高清 H5 HTTP 与 BFF 接口请求，对应 NestJS src/tianyi/tianyi-bff.ts。
 * BFF 接口地址带 cltrid/cltts/cltkey 签名参数，登录态通过 Cookie 传递。
 */
internal object TianyiBff {
    class TianyiBffError(message: String, val code: String = "") : RuntimeException(message)

    data class BffResult(
        val status: Int,
        val body: String,
        val json: JSONObject?,
        val setCookie: String,
    )

    private val REDIRECT_STATUS = setOf(301, 302, 303, 307, 308)

    /** 手动跟随重定向（最多 4 次），与 NestJS 版一致，返回最终响应与最终地址 */
    fun httpRequest(
        url: String,
        method: String = "GET",
        headers: Map<String, String> = emptyMap(),
        body: ByteArray? = null,
        timeoutMs: Int = 15000,
        redirects: Int = 4,
    ): HttpUtil.Response {
        var currentUrl = url
        var remaining = redirects
        while (true) {
            val res = HttpUtil.request(
                currentUrl, method, headers, body, timeoutMs,
                followRedirects = false,
            )
            if (res.status in REDIRECT_STATUS && remaining > 0) {
                val location = res.header("Location")
                if (!location.isNullOrBlank()) {
                    currentUrl = try {
                        URL(URL(currentUrl), location).toString()
                    } catch (e: Exception) {
                        throw TianyiBffError("invalid redirect")
                    }
                    remaining--
                    continue
                }
            }
            return res.copy(finalUrl = currentUrl)
        }
    }

    fun encodeQuery(params: Map<String, String>): String =
        params.entries.joinToString("&") {
            "${HttpUtil.encodeURIComponent(it.key)}=${HttpUtil.encodeURIComponent(it.value)}"
        }

    fun bffRequest(
        apiPath: String,
        params: Map<String, String> = emptyMap(),
        method: String = "GET",
        jsonBody: String? = null,
        ctId: String = "",
        timeoutMs: Int = 20000,
    ): BffResult {
        val signed = TianyiAuth.signedParams(params)
        val url = "${TianyiAuth.BASE_URL}$apiPath?${encodeQuery(signed)}"
        val headers = linkedMapOf(
            "Cookie" to TianyiAuth.cookie(ctId),
            "Referer" to TianyiAuth.REFERER,
            "Accept" to "application/json, text/plain, */*",
            "User-Agent" to TianyiAuth.H5_UA,
        )
        val body = jsonBody?.toByteArray(Charsets.UTF_8)
        if (body != null) headers["Content-Type"] = "application/json"
        val res = httpRequest(url, method, headers, body, timeoutMs)
        val text = res.text()
        val json = try {
            JSONObject(text)
        } catch (e: Exception) {
            null
        }
        return BffResult(res.status, text, json, res.header("Set-Cookie").orEmpty())
    }

    fun parseJson(result: BffResult, stage: String): JSONObject {
        if (result.status !in 200..299) {
            throw TianyiBffError("天翼${stage}接口返回异常（HTTP ${result.status}）")
        }
        val json = result.json ?: throw TianyiBffError("天翼${stage}接口返回非 JSON 数据")
        return json
    }

    /** 与 NestJS parseResult 一致：code 为 0 或 "0" 才算成功 */
    fun checkResult(json: JSONObject, stage: String) {
        val code = json.opt("code")
        val ok = (code is Number && code.toInt() == 0) || (code is String && code == "0")
        if (!ok) {
            val codeText = code?.toString().orEmpty()
            val message = textField(json, "msg").ifEmpty {
                if (codeText.isEmpty()) "天翼${stage}失败" else "天翼${stage}失败（code $codeText）"
            }
            throw TianyiBffError(message, codeText)
        }
    }

    fun textField(json: JSONObject, key: String): String {
        if (!json.has(key) || json.isNull(key)) return ""
        return when (val value = json.opt(key)) {
            is String -> value.trim()
            is Number -> value.toString()
            else -> ""
        }
    }

    fun infoOf(json: JSONObject): JSONObject = json.opt("info") as? JSONObject ?: JSONObject()
}
