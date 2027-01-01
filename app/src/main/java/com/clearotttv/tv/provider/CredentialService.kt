package com.clearotttv.tv.provider

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap

/**
 * 局域网凭据管理后端，对应 NestJS src/credential/credential.service.ts。
 * 凤凰秀：账号/密码换取 FHD 播放 token（访问票据由客户端自动生成）。
 * 中国广电：短信验证码登录保存 uId/token，解锁完整频道并用于播放鉴权。
 * 北京时间：短信验证码登录保存 uid/sid/token，解锁北京卫视与 BRTV 频道。
 * 天翼超高清：图形验证码 + 短信验证码登录保存 c_t_id 会话凭据，解锁卫视与轮播频道。
 * 四川观察：阿里云滑块 + 短信验证码登录保存 access_token/user_id 会话凭据，用于电视直播取流签名。
 */
object CredentialService {
    private const val VALIDITY_CACHE_TTL_MS = 30_000L

    private data class FieldDef(
        val key: String,
        val env: String,
        val label: String,
        val required: Boolean,
        val secret: Boolean,
        val description: String? = null
    )

    private data class ProviderDef(
        val id: String,
        val name: String,
        val description: String,
        val degradeType: String,
        val whenMissing: String,
        val whenConfigured: String,
        val fields: List<FieldDef>
    )

    private data class CachedValidity(
        val signature: String,
        val valid: Boolean,
        val message: String,
        val token: String,
        val checkedAt: String,
        val expiresAt: Long
    )

    private data class Validity(
        val valid: Boolean,
        val message: String,
        val token: String,
        val checkedAt: String?
    )

    private data class VerifyResult(val valid: Boolean, val message: String, val token: String = "")

    private val PROVIDERS = listOf(
        ProviderDef(
            id = "fhx",
            name = "凤凰秀",
            description = "账号密码模式：凭据用于换取凤凰秀登录 token；未配置或无效时降级为 HD 清晰度，有效时请求 FHD 清晰度",
            degradeType = "quality",
            whenMissing = "HD",
            whenConfigured = "FHD",
            fields = listOf(
                FieldDef("user", "FHX_USER", "账号", true, false),
                FieldDef("password", "FHX_PASSWORD", "密码", true, true)
            )
        ),
        ProviderDef(
            id = "cbn",
            name = "中国广电",
            description = "验证码模式：短信验证码登录后保存 uId/token，用于播放鉴权请求头；未配置或无效时仅保留免登录频道，有效后解锁看电视 CCTV/卫视频道",
            degradeType = "channels",
            whenMissing = "${CbnProvider.ANON_CHANNELS.size} 个频道（免登录）",
            whenConfigured = "${CbnProvider.ANON_CHANNELS.size + CbnProvider.AUTH_CHANNELS.size} 个频道（含 CCTV/卫视）",
            fields = listOf(
                FieldDef("phone", "CBN_PHONE", "手机号", false, true, "短信登录成功后自动保存，仅用于展示当前登录手机号"),
                FieldDef("uid", "CBN_UID", "用户 ID (uId)", true, false),
                FieldDef("token", "CBN_TOKEN", "登录 Token", true, true)
            )
        ),
        ProviderDef(
            id = "btime",
            name = "北京时间",
            description = "验证码模式：短信验证码登录后保存 uid/sid/token，用于电视台直播播放鉴权；未配置或无效时不展示北京时间频道，有效后解锁北京卫视、BRTV 等频道",
            degradeType = "channels",
            whenMissing = "0 个频道（需登录）",
            whenConfigured = "${BtimeProvider.CHANNEL_SOURCE.size} 个频道（北京卫视 / BRTV）",
            fields = listOf(
                FieldDef("phone", "BTIME_PHONE", "手机号", false, true, "短信登录成功后自动保存，仅用于展示当前登录手机号"),
                FieldDef("uid", "BTIME_UID", "用户 ID (uid)", true, false),
                FieldDef("sid", "BTIME_SID", "会话 ID (sid)", true, false),
                FieldDef("token", "BTIME_TOKEN", "登录 Token", true, true)
            )
        ),
        ProviderDef(
            id = "tianyi",
            name = "天翼超高清",
            description = "验证码模式：图形验证码 + 短信验证码登录后保存 c_t_id 会话凭据，用于频道直播播放鉴权；未配置或无效时不展示天翼超高清频道，有效后解锁卫视、教育等频道",
            degradeType = "channels",
            whenMissing = "0 个频道（需登录）",
            whenConfigured = "${TianyiProvider.CHANNEL_SOURCE.size} 个频道（卫视 / 教育 / 轮播）",
            fields = listOf(
                FieldDef("phone", "TIANYI_PHONE", "手机号", false, true, "短信登录成功后自动保存，仅用于展示当前登录手机号"),
                FieldDef("ctId", "TIANYI_CT_ID", "会话凭据 (c_t_id)", true, true)
            )
        ),
        ProviderDef(
            id = "sichuan",
            name = "四川观察",
            description = "验证码模式：阿里云滑块 + 短信验证码登录后保存 access_token/user_id 会话凭据，用于电视直播取流签名；未配置或无效时不展示四川频道，有效后解锁四川卫视等电视",
            degradeType = "channels",
            whenMissing = "0 个频道（需登录）",
            whenConfigured = "${SichuanProvider.CHANNEL_SOURCE.size} 个频道（四川卫视 / 新闻 / 4K 等）",
            fields = listOf(
                FieldDef("phone", "SICHUAN_PHONE", "手机号", false, true, "短信登录成功后自动保存，仅用于展示当前登录手机号"),
                FieldDef("token", "SICHUAN_TOKEN", "会话凭据 (access_token)", true, true),
                FieldDef("userId", "SICHUAN_USER_ID", "用户 ID", true, false),
                FieldDef("refreshToken", "SICHUAN_REFRESH_TOKEN", "刷新凭据 (refresh_token)", false, true)
            )
        )
    )

    private val validityCache = ConcurrentHashMap<String, CachedValidity>()

    fun getCredentialsJson(refresh: Boolean): String = credentialsJson(refresh, null)

    fun updateFhxJson(body: JSONObject): String {
        val updates = LinkedHashMap<String, String>()
        val provider = PROVIDERS.first { it.id == "fhx" }
        for (field in provider.fields) {
            if (!body.has(field.key)) continue
            val value = toEnvValue(body.opt(field.key), "fhx.${field.key}")
            if (value.isNotEmpty()) updates[field.env] = value
        }
        if (updates.isEmpty()) throw ApiError(400, "请至少填写一项要更新的凭据")
        CredentialStore.saveFhx(
            user = updates["FHX_USER"],
            password = updates["FHX_PASSWORD"]
        )
        validityCache.remove("fhx")
        return credentialsJson(false, updates.keys.toList())
    }

    fun sendCbnVerifyCodeJson(body: JSONObject): String {
        val phone = readPhone(body)
        val message = try {
            CbnLoginClient.sendVerifyCode(phone)
        } catch (e: CbnLoginClient.CbnLoginError) {
            throw ApiError(400, e.message ?: "验证码发送失败")
        } catch (e: Exception) {
            throw ApiError(502, e.message ?: "验证码发送失败")
        }
        return JSONObject().put("message", message).toString()
    }

    fun loginCbnBySmsJson(body: JSONObject): String {
        val phone = readPhone(body)
        val code = toEnvValue(body.opt("code"), "cbn.code").replace(Regex("\\s+"), "")
        if (!Regex("^\\d{4,8}$").matches(code)) throw ApiError(400, "请输入短信验证码")
        val result = try {
            CbnLoginClient.loginBySms(phone, code)
        } catch (e: CbnLoginClient.CbnLoginError) {
            throw ApiError(400, e.message ?: "中国广电登录失败")
        } catch (e: Exception) {
            throw ApiError(502, e.message ?: "中国广电登录失败")
        }
        CredentialStore.saveCbn(phone, result.uid, result.token)
        validityCache.remove("cbn")
        return credentialsJson(false, listOf("CBN_UID", "CBN_TOKEN", "CBN_PHONE"))
    }

    fun sendBtimeVerifyCodeJson(body: JSONObject): String {
        val phone = readPhone(body)
        val message = try {
            BtimeLoginClient.sendVerifyCode(phone)
        } catch (e: BtimeLoginClient.BtimeLoginError) {
            throw ApiError(400, e.message ?: "验证码发送失败")
        } catch (e: Exception) {
            throw ApiError(502, e.message ?: "验证码发送失败")
        }
        return JSONObject().put("message", message).toString()
    }

    fun loginBtimeBySmsJson(body: JSONObject): String {
        val phone = readPhone(body)
        val code = toEnvValue(body.opt("code"), "btime.code").replace(Regex("\\s+"), "")
        if (!Regex("^\\d{4,8}$").matches(code)) throw ApiError(400, "请输入短信验证码")
        val result = try {
            BtimeLoginClient.loginBySms(phone, code)
        } catch (e: BtimeLoginClient.BtimeLoginError) {
            throw ApiError(400, e.message ?: "北京时间登录失败")
        } catch (e: Exception) {
            throw ApiError(502, e.message ?: "北京时间登录失败")
        }
        CredentialStore.saveBtime(phone, result.uid, result.realUid, result.sid, result.token)
        validityCache.remove("btime")
        return credentialsJson(
            false,
            listOf("BTIME_UID", "BTIME_REAL_UID", "BTIME_SID", "BTIME_TOKEN", "BTIME_PHONE"),
        )
    }

    fun getTianyiCaptchaJson(): String {
        val result = try {
            TianyiLoginClient.getCaptcha()
        } catch (e: TianyiLoginClient.TianyiLoginError) {
            throw ApiError(400, e.message ?: "图形验证码获取失败")
        } catch (e: Exception) {
            throw ApiError(502, e.message ?: "图形验证码获取失败")
        }
        return JSONObject()
            .put("captchaId", result.captchaId)
            .put("salt", result.salt)
            .put("image", result.image)
            .toString()
    }

    fun sendTianyiVerifyCodeJson(body: JSONObject): String {
        val phone = readPhone(body)
        val imgcode = toEnvValue(body.opt("imgcode"), "tianyi.imgcode").trim()
        val salt = toEnvValue(body.opt("salt"), "tianyi.salt").trim()
        val captchaId = toEnvValue(body.opt("captchaId"), "tianyi.captchaId").trim()
        if (captchaId.isEmpty() || salt.isEmpty()) throw ApiError(400, "请先获取图形验证码")
        val message = try {
            TianyiLoginClient.sendVerifyCode(phone, imgcode, salt, captchaId)
        } catch (e: TianyiLoginClient.TianyiLoginError) {
            throw ApiError(400, e.message ?: "验证码发送失败")
        } catch (e: TianyiBff.TianyiBffError) {
            throw ApiError(400, e.message ?: "验证码发送失败")
        } catch (e: Exception) {
            throw ApiError(502, e.message ?: "验证码发送失败")
        }
        return JSONObject().put("message", message).toString()
    }

    fun loginTianyiBySmsJson(body: JSONObject): String {
        val phone = readPhone(body)
        val code = toEnvValue(body.opt("code"), "tianyi.code").replace(Regex("\\s+"), "")
        if (!Regex("^\\d{4,8}$").matches(code)) throw ApiError(400, "请输入短信验证码")
        val ctId = toEnvValue(body.opt("ctId"), "tianyi.ctId").trim()
        val result = try {
            TianyiLoginClient.loginBySms(phone, code, ctId)
        } catch (e: TianyiLoginClient.TianyiLoginError) {
            throw ApiError(400, e.message ?: "天翼超高清登录失败")
        } catch (e: TianyiBff.TianyiBffError) {
            throw ApiError(400, e.message ?: "天翼超高清登录失败")
        } catch (e: Exception) {
            throw ApiError(502, e.message ?: "天翼超高清登录失败")
        }
        CredentialStore.saveTianyi(phone, result.ctId)
        validityCache.remove("tianyi")
        return credentialsJson(false, listOf("TIANYI_CT_ID", "TIANYI_PHONE"))
    }

    fun sendSichuanVerifyCodeJson(body: JSONObject): String {
        val phone = readPhone(body)
        val captchaVerifyParam = toEnvValue(body.opt("captchaVerifyParam"), "sichuan.captchaVerifyParam").trim()
        if (captchaVerifyParam.isEmpty()) {
            throw ApiError(400, "四川观察发码需先完成滑块安全验证（服务端强制），请稍后在页面完成滑块后重试")
        }
        val message = try {
            SichuanLoginClient.sendVerifyCode(phone, captchaVerifyParam)
        } catch (e: SichuanLoginClient.SichuanLoginError) {
            throw ApiError(400, e.message ?: "验证码发送失败")
        } catch (e: Exception) {
            throw ApiError(502, e.message ?: "验证码发送失败")
        }
        return JSONObject().put("message", message).toString()
    }

    fun loginSichuanBySmsJson(body: JSONObject): String {
        val phone = readPhone(body)
        val code = toEnvValue(body.opt("code"), "sichuan.code").replace(Regex("\\s+"), "")
        if (!Regex("^\\d{4,8}$").matches(code)) throw ApiError(400, "请输入短信验证码")
        val result = try {
            SichuanLoginClient.loginBySms(phone, code)
        } catch (e: SichuanLoginClient.SichuanLoginError) {
            throw ApiError(400, e.message ?: "四川观察登录失败")
        } catch (e: Exception) {
            throw ApiError(502, e.message ?: "四川观察登录失败")
        }
        CredentialStore.saveSichuan(phone, result.token, result.userId, result.refreshToken)
        validityCache.remove("sichuan")
        return credentialsJson(
            false,
            listOf("SICHUAN_TOKEN", "SICHUAN_USER_ID", "SICHUAN_REFRESH_TOKEN", "SICHUAN_PHONE"),
        )
    }

    private fun readPhone(body: JSONObject): String {
        val phone = toEnvValue(body.opt("phone"), "cbn.phone").replace(Regex("\\s+"), "")
        if (!Regex("^1\\d{10}$").matches(phone)) throw ApiError(400, "请输入正确的 11 位手机号")
        return phone
    }

    private fun toEnvValue(raw: Any?, label: String): String = when (raw) {
        null, JSONObject.NULL -> ""
        is String -> raw.trim()
        is Number, is Boolean -> raw.toString()
        else -> throw ApiError(400, "$label must be a string")
    }

    private fun credentialsJson(refresh: Boolean, updated: List<String>?): String {
        val providers = JSONArray()
        for (provider in PROVIDERS) providers.put(providerStatusJson(provider, refresh))
        val root = JSONObject().put("providers", providers)
        if (updated != null) {
            val arr = JSONArray()
            for (key in updated) arr.put(key)
            root.put("updated", arr)
        }
        return root.toString()
    }

    private fun providerStatusJson(provider: ProviderDef, refresh: Boolean): JSONObject {
        val fields = JSONArray()
        var configured = true
        for (field in provider.fields) {
            val raw = rawCredential(field.env)
            val fieldConfigured = raw.isNotEmpty()
            val value = when {
                !fieldConfigured -> ""
                field.key == "password" -> "" // 密码永不回显
                else -> maskCredentialValue(raw, field.key == "phone")
            }
            val item = JSONObject()
                .put("key", field.key)
                .put("env", field.env)
                .put("label", field.label)
                .put("required", field.required)
                .put("secret", field.secret)
                .put("value", value)
                .put("configured", fieldConfigured)
            if (field.description != null) item.put("description", field.description)
            fields.put(item)
            if (field.required && !fieldConfigured) configured = false
        }
        val validity = resolveValidity(provider, refresh)
        return JSONObject()
            .put("id", provider.id)
            .put("name", provider.name)
            .put("description", provider.description)
            .put(
                "degrade",
                JSONObject()
                    .put("type", provider.degradeType)
                    .put("whenMissing", provider.whenMissing)
                    .put("whenConfigured", provider.whenConfigured)
            )
            .put("configured", configured)
            .put("degraded", !configured)
            .put("fields", fields)
            .put("valid", validity.valid)
            .put("validMessage", validity.message)
            .put("checkedAt", validity.checkedAt ?: JSONObject.NULL)
            .put("token", if (validity.token.isNotEmpty()) maskCredentialValue(validity.token, false) else "")
    }

    private fun rawCredential(env: String): String = when (env) {
        "FHX_USER" -> CredentialStore.fhxCredentials().user
        "FHX_PASSWORD" -> CredentialStore.fhxCredentials().password
        "CBN_PHONE" -> CredentialStore.cbnPhone()
        "CBN_UID" -> CredentialStore.cbnCredentials().uid
        "CBN_TOKEN" -> CredentialStore.cbnCredentials().token
        "BTIME_PHONE" -> CredentialStore.btimePhone()
        "BTIME_UID" -> CredentialStore.btimeCredentials().uid
        "BTIME_SID" -> CredentialStore.btimeCredentials().sid
        "BTIME_TOKEN" -> CredentialStore.btimeCredentials().token
        "TIANYI_PHONE" -> CredentialStore.tianyiPhone()
        "TIANYI_CT_ID" -> CredentialStore.tianyiCredentials().ctId
        "SICHUAN_PHONE" -> CredentialStore.sichuanPhone()
        "SICHUAN_TOKEN" -> CredentialStore.sichuanCredentials().token
        "SICHUAN_USER_ID" -> CredentialStore.sichuanCredentials().userId
        "SICHUAN_REFRESH_TOKEN" -> CredentialStore.sichuanCredentials().refreshToken
        else -> ""
    }.trim()

    private fun resolveValidity(provider: ProviderDef, refresh: Boolean): Validity {
        val configured = when (provider.id) {
            "fhx" -> CredentialStore.fhxCredentials().configured
            "btime" -> CredentialStore.btimeCredentials().configured
            "tianyi" -> CredentialStore.tianyiCredentials().configured
            "sichuan" -> CredentialStore.sichuanCredentials().configured
            else -> CredentialStore.cbnCredentials().configured
        }
        if (!configured) {
            return Validity(false, "未配置凭据，当前处于降级状态", "", null)
        }
        val signature = credentialSignature(provider.id)
        val now = System.currentTimeMillis()
        val cached = validityCache[provider.id]
        if (!refresh && cached != null && cached.signature == signature && cached.expiresAt > now) {
            return Validity(cached.valid, cached.message, cached.token, cached.checkedAt)
        }
        val result = when (provider.id) {
            "fhx" -> {
                val creds = CredentialStore.fhxCredentials()
                val login = FhxAuth.login(creds.user, creds.password)
                VerifyResult(login.token.isNotEmpty(), login.message, login.token)
            }
            "btime" -> verifyBtimeToken(CredentialStore.btimeCredentials(), CredentialStore.btimePhone())
            "tianyi" -> verifyTianyiToken(CredentialStore.tianyiCredentials())
            "sichuan" -> verifySichuanToken(CredentialStore.sichuanCredentials())
            else -> {
                val creds = CredentialStore.cbnCredentials()
                verifyCbnToken(creds.uid, creds.token)
            }
        }
        val checkedAt = isoNow()
        validityCache[provider.id] = CachedValidity(
            signature = signature,
            valid = result.valid,
            message = result.message,
            token = result.token,
            checkedAt = checkedAt,
            expiresAt = now + VALIDITY_CACHE_TTL_MS
        )
        return Validity(result.valid, result.message, result.token, checkedAt)
    }

    private fun credentialSignature(providerId: String): String = when (providerId) {
        "fhx" -> {
            val creds = CredentialStore.fhxCredentials()
            HttpUtil.sha256Hex("${creds.user}\n${creds.password}")
        }
        "btime" -> {
            val creds = CredentialStore.btimeCredentials()
            HttpUtil.sha256Hex("${creds.uid}\n${creds.realUid}\n${creds.sid}\n${creds.token}")
        }
        "tianyi" -> HttpUtil.sha256Hex(CredentialStore.tianyiCredentials().ctId)
        "sichuan" -> {
            val creds = CredentialStore.sichuanCredentials()
            HttpUtil.sha256Hex("${creds.token}\n${creds.userId}\n${creds.refreshToken}")
        }
        else -> {
            val creds = CredentialStore.cbnCredentials()
            HttpUtil.sha256Hex("${creds.uid}\n${creds.token}")
        }
    }

    /** 与 NestJS verifyBtimeToken 一致：调用用户信息接口校验 uid/sid/token 是否有效 */
    private fun verifyBtimeToken(
        creds: CredentialStore.BtimeCredentials,
        phone: String,
    ): VerifyResult {
        return try {
            val result = BtimeLoginClient.getUserInfo(creds, phone)
            VerifyResult(true, result.message.ifEmpty { "用户信息接口校验通过，凭据有效" })
        } catch (e: BtimeLoginClient.BtimeLoginError) {
            val suffix = if (e.errno.isEmpty()) "" else "（errno ${e.errno}）"
            VerifyResult(false, (e.message ?: "北京时间凭据校验失败") + suffix)
        } catch (e: Exception) {
            VerifyResult(false, e.message ?: "北京时间凭据校验请求失败")
        }
    }

    /** 与 NestJS verifyTianyiToken 一致：调用用户信息接口校验 c_t_id 是否有效 */
    private fun verifyTianyiToken(creds: CredentialStore.TianyiCredentials): VerifyResult {
        return try {
            val result = TianyiLoginClient.getUserInfo(creds.ctId, creds.phone)
            VerifyResult(true, result.message.ifEmpty { "用户信息接口校验通过，凭据有效" })
        } catch (e: TianyiLoginClient.TianyiLoginError) {
            val suffix = if (e.code.isEmpty()) "" else "（code ${e.code}）"
            VerifyResult(false, (e.message ?: "天翼超高清凭据校验失败") + suffix)
        } catch (e: TianyiBff.TianyiBffError) {
            val suffix = if (e.code.isEmpty()) "" else "（code ${e.code}）"
            VerifyResult(false, (e.message ?: "天翼超高清凭据校验失败") + suffix)
        } catch (e: Exception) {
            VerifyResult(false, e.message ?: "天翼超高清凭据校验请求失败")
        }
    }

    /** 与 NestJS verifySichuanToken 一致：调用取流签名接口校验 access_token 是否有效 */
    private fun verifySichuanToken(creds: CredentialStore.SichuanCredentials): VerifyResult {
        return try {
            val message = SichuanLoginClient.verifyCredentials(creds)
            VerifyResult(true, message.ifEmpty { "取流签名接口校验通过，凭据有效" })
        } catch (e: SichuanLoginClient.SichuanLoginError) {
            VerifyResult(false, e.message ?: "四川观察凭据校验失败")
        } catch (e: Exception) {
            VerifyResult(false, e.message ?: "四川观察凭据校验请求失败")
        }
    }

    private fun verifyCbnToken(uid: String, token: String): VerifyResult {
        val body = JSONObject().put("resId", "30013").put("resourceStreamId", "30013").toString()
        val headers = CbnAuth.appHeaders(CbnAuth.AUTH_PATH, uid, token, "1")
        val response = try {
            HttpUtil.request(
                CbnAuth.AUTH_API,
                "POST",
                headers,
                body.toByteArray(Charsets.UTF_8),
                10_000
            )
        } catch (e: Exception) {
            return VerifyResult(false, e.message ?: "鉴权请求失败")
        }
        if (response.status !in 200..299) {
            return VerifyResult(false, "鉴权接口返回异常（HTTP ${response.status}）")
        }
        val json = try {
            JSONObject(response.text())
        } catch (e: Exception) {
            return VerifyResult(false, "鉴权接口返回非 JSON 数据")
        }
        val url = json.optJSONObject("data")?.optString("url").orEmpty()
        if (json.opt("code")?.toString() == "0" && url.isNotEmpty()) {
            return VerifyResult(true, "鉴权通过，token 有效")
        }
        val message = optText(json, "tip")
            .ifEmpty { optText(json, "msg") }
            .ifEmpty { optText(json, "message") }
            .ifEmpty { "鉴权失败（code ${json.opt("code") ?: "unknown"}）" }
        return VerifyResult(false, message)
    }

    private fun optText(json: JSONObject, key: String): String {
        if (!json.has(key) || json.isNull(key)) return ""
        return when (val value = json.opt(key)) {
            is String -> value.trim()
            is Number -> value.toString()
            else -> ""
        }
    }

    fun maskCredentialValue(value: String, phoneKind: Boolean = false): String {
        val text = value.trim()
        if (text.isEmpty()) return ""
        if (phoneKind && Regex("^1\\d{10}$").matches(text)) {
            return text.substring(0, 3) + "****" + text.substring(text.length - 4)
        }
        val chars = text.toList()
        val sb = StringBuilder()
        when {
            chars.size <= 2 -> {
                repeat(chars.size) { sb.append('*') }
            }
            chars.size <= 6 -> sb.append(chars[0]).append("***").append(chars[chars.size - 1])
            chars.size <= 10 -> sb.append(chars[0]).append(chars[1]).append("****")
                .append(chars[chars.size - 2]).append(chars[chars.size - 1])
            else -> {
                for (i in 0 until 4) sb.append(chars[i])
                sb.append("****")
                for (i in chars.size - 4 until chars.size) sb.append(chars[i])
            }
        }
        return sb.toString()
    }

    private fun isoNow(): String {
        val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        format.timeZone = TimeZone.getTimeZone("UTC")
        return format.format(Date())
    }
}
