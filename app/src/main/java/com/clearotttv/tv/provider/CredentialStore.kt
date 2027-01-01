package com.clearotttv.tv.provider

import android.content.Context
import android.content.SharedPreferences

data class FhxCredentials(
    val user: String = "",
    val password: String = ""
) {
    val configured: Boolean get() = user.isNotEmpty() && password.isNotEmpty()
}

data class CbnCredentials(
    val uid: String = "",
    val token: String = ""
) {
    val configured: Boolean get() = uid.isNotEmpty() && token.isNotEmpty()
}

/** 四川观察短信登录凭据：access_token/user_id 用于取流签名接口 */
data class SichuanCredentials(
    val token: String = "",
    val userId: String = "",
    val refreshToken: String = "",
    val phone: String = ""
) {
    val configured: Boolean get() = token.isNotEmpty() && userId.isNotEmpty()
}

/**
 * 局域网凭据配置（凤凰秀账号密码，中国广电、北京时间、天翼超高清、四川观察短信登录凭据）的本地持久化。
 * 进程内缓存 + SharedPreferences，凭据变化时递增 [version]，频道目录据此重建缓存。
 */
object CredentialStore {
    private const val PREFS_NAME = "clearotttv_credentials"
    private const val KEY_FHX_USER = "FHX_USER"
    private const val KEY_FHX_PASSWORD = "FHX_PASSWORD"
    private const val KEY_CBN_PHONE = "CBN_PHONE"
    private const val KEY_CBN_UID = "CBN_UID"
    private const val KEY_CBN_TOKEN = "CBN_TOKEN"
    private const val KEY_BTIME_PHONE = "BTIME_PHONE"
    private const val KEY_BTIME_UID = "BTIME_UID"
    private const val KEY_BTIME_REAL_UID = "BTIME_REAL_UID"
    private const val KEY_BTIME_SID = "BTIME_SID"
    private const val KEY_BTIME_TOKEN = "BTIME_TOKEN"
    private const val KEY_TIANYI_PHONE = "TIANYI_PHONE"
    private const val KEY_TIANYI_CT_ID = "TIANYI_CT_ID"
    private const val KEY_SICHUAN_PHONE = "SICHUAN_PHONE"
    private const val KEY_SICHUAN_TOKEN = "SICHUAN_TOKEN"
    private const val KEY_SICHUAN_USER_ID = "SICHUAN_USER_ID"
    private const val KEY_SICHUAN_REFRESH_TOKEN = "SICHUAN_REFRESH_TOKEN"
    private const val KEY_DISABLED_PROVIDERS = "DISABLED_PROVIDERS"

    /** 默认仅禁用中国视听（频道与后加源重复且数量大），其余提供商全部启用 */
    private val DEFAULT_DISABLED_PROVIDERS = setOf("csst")

    /** 北京时间短信登录凭据：uid/sid/token 用于播放接口鉴权 */
    data class BtimeCredentials(
        val uid: String = "",
        val realUid: String = "",
        val sid: String = "",
        val token: String = ""
    ) {
        val configured: Boolean get() = uid.isNotEmpty() && sid.isNotEmpty() && token.isNotEmpty()
    }

    /** 天翼超高清短信登录凭据：c_t_id 会话凭据用于 BFF 播放鉴权 */
    data class TianyiCredentials(
        val ctId: String = "",
        val phone: String = ""
    ) {
        val configured: Boolean get() = ctId.isNotEmpty()
    }

    private data class State(
        val fhxUser: String = "",
        val fhxPassword: String = "",
        val cbnPhone: String = "",
        val cbnUid: String = "",
        val cbnToken: String = "",
        val btimePhone: String = "",
        val btimeUid: String = "",
        val btimeRealUid: String = "",
        val btimeSid: String = "",
        val btimeToken: String = "",
        val tianyiPhone: String = "",
        val tianyiCtId: String = "",
        val sichuanPhone: String = "",
        val sichuanToken: String = "",
        val sichuanUserId: String = "",
        val sichuanRefreshToken: String = "",
        val disabledProviders: Set<String> = DEFAULT_DISABLED_PROVIDERS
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
            cbnPhone = p.getString(KEY_CBN_PHONE, "").orEmpty(),
            cbnUid = p.getString(KEY_CBN_UID, "").orEmpty(),
            cbnToken = p.getString(KEY_CBN_TOKEN, "").orEmpty(),
            btimePhone = p.getString(KEY_BTIME_PHONE, "").orEmpty(),
            btimeUid = p.getString(KEY_BTIME_UID, "").orEmpty(),
            btimeRealUid = p.getString(KEY_BTIME_REAL_UID, "").orEmpty(),
            btimeSid = p.getString(KEY_BTIME_SID, "").orEmpty(),
            btimeToken = p.getString(KEY_BTIME_TOKEN, "").orEmpty(),
            tianyiPhone = p.getString(KEY_TIANYI_PHONE, "").orEmpty(),
            tianyiCtId = p.getString(KEY_TIANYI_CT_ID, "").orEmpty(),
            sichuanPhone = p.getString(KEY_SICHUAN_PHONE, "").orEmpty(),
            sichuanToken = p.getString(KEY_SICHUAN_TOKEN, "").orEmpty(),
            sichuanUserId = p.getString(KEY_SICHUAN_USER_ID, "").orEmpty(),
            sichuanRefreshToken = p.getString(KEY_SICHUAN_REFRESH_TOKEN, "").orEmpty(),
            disabledProviders = p.getStringSet(KEY_DISABLED_PROVIDERS, null)?.toSet()
                ?: DEFAULT_DISABLED_PROVIDERS,
        )
        prefs = p
        // 初始化加载可能改变已缓存频道目录（若在此前已访问），强制重建一次
        version++
    }

    fun fhxCredentials(): FhxCredentials {
        val s = state
        return FhxCredentials(s.fhxUser, s.fhxPassword)
    }

    fun cbnCredentials(): CbnCredentials {
        val s = state
        return CbnCredentials(s.cbnUid, s.cbnToken)
    }

    fun cbnPhone(): String = state.cbnPhone

    fun btimeCredentials(): BtimeCredentials {
        val s = state
        return BtimeCredentials(s.btimeUid, s.btimeRealUid, s.btimeSid, s.btimeToken)
    }

    fun btimePhone(): String = state.btimePhone

    fun tianyiCredentials(): TianyiCredentials {
        val s = state
        return TianyiCredentials(s.tianyiCtId, s.tianyiPhone)
    }

    fun tianyiPhone(): String = state.tianyiPhone

    fun sichuanCredentials(): SichuanCredentials {
        val s = state
        return SichuanCredentials(s.sichuanToken, s.sichuanUserId, s.sichuanRefreshToken, s.sichuanPhone)
    }

    fun sichuanPhone(): String = state.sichuanPhone

    @Synchronized
    fun isProviderEnabled(module: String): Boolean = module !in state.disabledProviders

    @Synchronized
    fun setProviderEnabled(module: String, enabled: Boolean) {
        val s = state
        val next = if (enabled) s.disabledProviders - module else s.disabledProviders + module
        if (next == s.disabledProviders) return
        state = s.copy(disabledProviders = next)
        prefs?.edit()?.putStringSet(KEY_DISABLED_PROVIDERS, HashSet(next))?.apply()
        version++
    }

    @Synchronized
    fun saveFhx(user: String?, password: String?) {
        val s = state
        val next = s.copy(
            fhxUser = user ?: s.fhxUser,
            fhxPassword = password ?: s.fhxPassword
        )
        if (next == s) return
        state = next
        prefs?.edit()
            ?.putString(KEY_FHX_USER, next.fhxUser)
            ?.putString(KEY_FHX_PASSWORD, next.fhxPassword)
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

    @Synchronized
    fun saveBtime(phone: String, uid: String, realUid: String, sid: String, token: String) {
        val s = state
        val next = s.copy(
            btimePhone = phone,
            btimeUid = uid,
            btimeRealUid = realUid,
            btimeSid = sid,
            btimeToken = token
        )
        if (next == s) return
        state = next
        prefs?.edit()
            ?.putString(KEY_BTIME_PHONE, next.btimePhone)
            ?.putString(KEY_BTIME_UID, next.btimeUid)
            ?.putString(KEY_BTIME_REAL_UID, next.btimeRealUid)
            ?.putString(KEY_BTIME_SID, next.btimeSid)
            ?.putString(KEY_BTIME_TOKEN, next.btimeToken)
            ?.apply()
        version++
    }

    @Synchronized
    fun saveSichuan(phone: String, token: String, userId: String, refreshToken: String) {
        val s = state
        val next = s.copy(
            sichuanPhone = phone,
            sichuanToken = token,
            sichuanUserId = userId,
            sichuanRefreshToken = refreshToken
        )
        if (next == s) return
        state = next
        prefs?.edit()
            ?.putString(KEY_SICHUAN_PHONE, next.sichuanPhone)
            ?.putString(KEY_SICHUAN_TOKEN, next.sichuanToken)
            ?.putString(KEY_SICHUAN_USER_ID, next.sichuanUserId)
            ?.putString(KEY_SICHUAN_REFRESH_TOKEN, next.sichuanRefreshToken)
            ?.apply()
        version++
    }

    @Synchronized
    fun saveTianyi(phone: String, ctId: String) {
        val s = state
        val next = s.copy(tianyiPhone = phone, tianyiCtId = ctId)
        if (next == s) return
        state = next
        prefs?.edit()
            ?.putString(KEY_TIANYI_PHONE, next.tianyiPhone)
            ?.putString(KEY_TIANYI_CT_ID, next.tianyiCtId)
            ?.apply()
        version++
    }
}
