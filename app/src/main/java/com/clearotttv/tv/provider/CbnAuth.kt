package com.clearotttv.tv.provider

import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** 中国广电 App 接口签名与公共请求头，播放与凭据校验共用。 */
internal object CbnAuth {
    const val APP_UA = "okhttp/3.14.9"
    const val AUTH_API = "https://saleservice.5gtv.com.cn/v1/resourceProductRightsAuth"
    const val AUTH_PATH = "/v1/resourceProductRightsAuth"

    // App 内置 libsign 默认 appId=65463 派生出的 HMAC 密钥与签名常量
    private const val SIGN_KEY = "5975dcA1%6ADE4F\$A163670ed54F!2A46"
    private const val SIGN_CONST =
        "784c31c29f5888975442cfda784a95a5933e9c443807bb351183ff6757829a23"
    private const val NONCE_ALPHABET =
        "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
    private val RANDOM = SecureRandom()

    fun createNonce(): String {
        val length = 4 + RANDOM.nextInt(4)
        val sb = StringBuilder(length)
        for (i in 0 until length) sb.append(NONCE_ALPHABET[RANDOM.nextInt(NONCE_ALPHABET.length)])
        return sb.toString()
    }

    fun createSign(pathAndQuery: String): String {
        val timestamp = System.currentTimeMillis() / 1000
        val nonce = createNonce()
        val message = "$pathAndQuery-$timestamp-$nonce-$SIGN_CONST"
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(SIGN_KEY.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val digest = HttpUtil.hex(mac.doFinal(message.toByteArray(Charsets.UTF_8)))
        return "$timestamp-$nonce-$digest"
    }

    fun appHeaders(pathAndQuery: String, uid: String, token: String, isGd: String): Map<String, String> =
        linkedMapOf(
            "locInfo" to "{\"country\":\"\",\"province\":\"\",\"city\":\"\"}",
            "Content-Type" to "application/json; charset=UTF-8",
            "Accept" to "application/json",
            "channelId" to "cbn",
            "deviceType" to "2048",
            "releaseVersion" to "2.3.4",
            "releaseVersionCode" to "234",
            "sign" to createSign(pathAndQuery),
            "uId" to uid,
            "os" to "Android",
            "deviceId" to "110c1873b6584ccc",
            "API-VERSION" to "2",
            "orgCode" to "",
            "token" to token,
            "isGd" to isGd,
            "uisdk" to "1.8.4_1.3.7",
            "unionDeviceType" to "20481",
            "User-Agent" to APP_UA
        )
}
