package com.clearotttv.tv.provider

import android.util.Base64
import java.security.KeyFactory
import java.security.spec.X509EncodedKeySpec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import javax.crypto.Cipher

/**
 * 天翼超高清 H5（h5.nty.tv189.com）参数签名与登录态封装，
 * 对应 NestJS src/tianyi/tianyi-auth.ts。
 */
internal object TianyiAuth {
    const val BASE_URL = "https://h5.nty.tv189.com"
    const val APP_ID = "115010310149"
    const val CHANNEL_ID = "01833310"
    const val H5_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    const val REFERER = "$BASE_URL/cgq/"

    /** 天翼超高清 H5 登录 RSA 公钥（PKCS#1 v1.5，JSEncrypt 格式） */
    private const val RSA_PUBLIC_KEY = """-----BEGIN PUBLIC KEY-----
MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAwWIDoeH/mqK8BDTy+dq0
SeLkjq6cpqnjVlcQAYqKEGEhX0PwOGsudcU/kiNMJNVzTj6aJaLcOIF1q+tMGu6+
G6aJdiI8VNPois1N5U97V5X1J0Ur/MCS1eiSC0+qlMq3J9PDLYSsXogEDzK97Cqzh
+ssPOmkNmNcaqI1X1hFmKmsd33w8aXjExzlK3bU2qzak3xkk0Uw8lX7rcvrjpceEH
qpeDArQEPxfP1EK7lMY6u50PXAuQYgSbvhEHyQh4ybGgv80/kEMV92T6sljVcWBZ
QXQ+DM1odt6+gaQlKjnAz4D3WFvtO8LJ9APagdOFSYgMC5+oOXLl8LHnESAhy7vwI
DAQAB
-----END PUBLIC KEY-----"""

    /** 服务器接口统一使用北京时间（UTC+8） */
    fun formatCltts(date: Date = Date()): String = format("yyyyMMddHHmmss", date)

    fun formatDateTime(date: Date = Date()): String = format("yyyy-MM-dd HH:mm:ss", date)

    private fun format(pattern: String, date: Date): String =
        SimpleDateFormat(pattern, Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("GMT+08:00") }
            .format(date)

    /**
     * 与 H5 客户端 Be()/Ve() 一致：
     * cltkey = MD5(sorted(params 不含 cltts) 的 k=v 拼接 + "&cltts=" + cltts + "&")，secret 为空。
     */
    fun signedParams(extra: Map<String, String> = emptyMap(), date: Date = Date()): LinkedHashMap<String, String> {
        val params = LinkedHashMap<String, String>()
        params["cltrid"] = UUID.randomUUID().toString()
        for ((key, value) in extra) params[key] = value
        val joined = params.keys.sorted().joinToString("&") { "$it=${params[it]}" }
        val cltts = formatCltts(date)
        params["cltts"] = cltts
        params["cltkey"] = HttpUtil.md5Hex("$joined&cltts=$cltts&")
        return params
    }

    /** H5 登录前用 RSA(PKCS#1 v1.5) 加密手机号 */
    fun encryptPhone(phone: String): String {
        val body = RSA_PUBLIC_KEY
            .replace("-----BEGIN PUBLIC KEY-----", "")
            .replace("-----END PUBLIC KEY-----", "")
            .replace(Regex("\\s+"), "")
        val spec = X509EncodedKeySpec(Base64.decode(body, Base64.NO_WRAP))
        val key = KeyFactory.getInstance("RSA").generatePublic(spec)
        val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        return Base64.encodeToString(
            cipher.doFinal(phone.toByteArray(Charsets.UTF_8)),
            Base64.NO_WRAP,
        )
    }

    /** 登录态凭据 c_t_id 作为 Cookie 传给 BFF 接口 */
    fun cookie(ctId: String = ""): String {
        val parts = mutableListOf(
            "c_a_id=$APP_ID",
            "channelID=$CHANNEL_ID",
            "c_c_id=$CHANNEL_ID",
        )
        if (ctId.isNotEmpty()) parts.add("c_t_id=$ctId")
        return parts.joinToString("; ")
    }

    fun extractCtId(setCookie: String?): String {
        if (setCookie.isNullOrBlank()) return ""
        return CT_ID_RE.find(setCookie)?.groupValues?.get(1)?.trim().orEmpty()
    }

    private val CT_ID_RE = Regex("(?:^|[,;]\\s*)c_t_id=([^;,]+)")
}
