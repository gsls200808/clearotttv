package com.clearotttv.tv.provider

import android.content.Context
import android.content.SharedPreferences

data class FhxCredentials(
    val user: String = "",
    val password: String = "",
    val ticket: String = ""
) {
    val configured: Boolean get() = user.isNotEmpty() && password.isNotEmpty() && ticket.isNotEmpty()
}

data class CbnCredentials(
    val uid: String = "",
    val token: String = ""
) {
    val configured: Boolean get() = uid.isNotEmpty() && token.isNotEmpty()
}

/**
 * 局域网凭据配置（凤凰秀账号密码、中国广电短信登录 token）的本地持久化。
 * 进程内缓存 + SharedPreferences，凭据变化时递增 [version]，频道目录据此重建缓存。
 */
object CredentialStore {
    private const val PREFS_NAME = "clearotttv_credentials"
    private const val KEY_FHX_USER = "FHX_USER"
    private const val KEY_FHX_PASSWORD = "FHX_PASSWORD"
    private const val KEY_FHX_TICKET = "FHX_TICKET"
    private const val KEY_CBN_PHONE = "CBN_PHONE"
    private const val KEY_CBN_UID = "CBN_UID"
    private const val KEY_CBN_TOKEN = "CBN_TOKEN"

    private data class State(
        val fhxUser: String = "",
        val fhxPassword: String = "",
        val fhxTicket: String = "",
        val cbnPhone: String = "",
        val cbnUid: String = "",
        val cbnToken: String = ""
    )

    @Volatile
    private var prefs: SharedPreferences? = null

    @Volatile
    private var state = State()

    @Volatile
    var version: Int = 0
        private set

    @Synchronized
    fun init(context: Context) {
        if (prefs != null) return
        val p = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        state = State(
            fhxUser = p.getString(KEY_FHX_USER, "").orEmpty(),
            fhxPassword = p.getString(KEY_FHX_PASSWORD, "").orEmpty(),
            fhxTicket = p.getString(KEY_FHX_TICKET, "").orEmpty(),
            cbnPhone = p.getString(KEY_CBN_PHONE, "").orEmpty(),
            cbnUid = p.getString(KEY_CBN_UID, "").orEmpty(),
            cbnToken = p.getString(KEY_CBN_TOKEN, "").orEmpty()
        )
        prefs = p
        // 初始化加载可能改变已缓存频道目录（若在此前已访问），强制重建一次
        version++
    }

    fun fhxCredentials(): FhxCredentials {
        val s = state
        return FhxCredentials(s.fhxUser, s.fhxPassword, s.fhxTicket)
    }

    fun cbnCredentials(): CbnCredentials {
        val s = state
        return CbnCredentials(s.cbnUid, s.cbnToken)
    }

    fun cbnPhone(): String = state.cbnPhone

    @Synchronized
    fun saveFhx(user: String?, password: String?, ticket: String?) {
        val s = state
        val next = s.copy(
            fhxUser = user ?: s.fhxUser,
            fhxPassword = password ?: s.fhxPassword,
            fhxTicket = ticket ?: s.fhxTicket
        )
        if (next == s) return
        state = next
        prefs?.edit()
            ?.putString(KEY_FHX_USER, next.fhxUser)
            ?.putString(KEY_FHX_PASSWORD, next.fhxPassword)
            ?.putString(KEY_FHX_TICKET, next.fhxTicket)
            ?.apply()
        version++
    }

    @Synchronized
    fun saveCbn(phone: String, uid: String, token: String) {
        val s = state
        val next = s.copy(cbnPhone = phone, cbnUid = uid, cbnToken = token)
        if (next == s) return
        state = next
        prefs?.edit()
            ?.putString(KEY_CBN_PHONE, next.cbnPhone)
            ?.putString(KEY_CBN_UID, next.cbnUid)
            ?.putString(KEY_CBN_TOKEN, next.cbnToken)
            ?.apply()
        version++
    }
}
