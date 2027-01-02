package com.clearotttv.tv.api

import android.util.Log
import com.clearotttv.tv.provider.AdyProvider
import com.clearotttv.tv.provider.AnhuiProvider
import com.clearotttv.tv.provider.ApiError
import com.clearotttv.tv.provider.BtimeProvider
import com.clearotttv.tv.provider.CbnProvider
import com.clearotttv.tv.provider.CctvProvider
import com.clearotttv.tv.provider.ChengduProvider
import com.clearotttv.tv.provider.ChongqingProvider
import com.clearotttv.tv.provider.CitytvProvider
import com.clearotttv.tv.provider.Diagnostics
import com.clearotttv.tv.provider.ChannelCatalog
import com.clearotttv.tv.provider.CredentialService
import com.clearotttv.tv.provider.CredentialStore
import com.clearotttv.tv.provider.CsstProvider
import com.clearotttv.tv.provider.CztvProvider
import com.clearotttv.tv.provider.DalianProvider
import com.clearotttv.tv.provider.FhxProvider
import com.clearotttv.tv.provider.FjtvProvider
import com.clearotttv.tv.provider.GansuProvider
import com.clearotttv.tv.provider.GdtvProvider
import com.clearotttv.tv.provider.GuangxiProvider
import com.clearotttv.tv.provider.GzstvProvider
import com.clearotttv.tv.provider.HttpUtil
import com.clearotttv.tv.provider.HainanProvider
import com.clearotttv.tv.provider.HebeiProvider
import com.clearotttv.tv.provider.HeilongjiangProvider
import com.clearotttv.tv.provider.HubeiProvider
import com.clearotttv.tv.provider.HndjForbiddenException
import com.clearotttv.tv.provider.HndjProvider
import com.clearotttv.tv.provider.HnProvider
import com.clearotttv.tv.provider.JlntvProvider
import com.clearotttv.tv.provider.JstvProvider
import com.clearotttv.tv.provider.JxntvProvider
import com.clearotttv.tv.provider.KankanProvider
import com.clearotttv.tv.provider.LiaoningProvider
import com.clearotttv.tv.provider.MiguProvider
import com.clearotttv.tv.provider.NmtvProvider
import com.clearotttv.tv.provider.PlaylistResult
import com.clearotttv.tv.provider.QtvProvider
import com.clearotttv.tv.provider.QinghaiProvider
import com.clearotttv.tv.provider.ShaanxiProvider
import com.clearotttv.tv.provider.ShandongProvider
import com.clearotttv.tv.provider.ShanxiProvider
import com.clearotttv.tv.provider.SichuanCitiesProvider
import com.clearotttv.tv.provider.SichuanProvider
import com.clearotttv.tv.provider.SztvProvider
import com.clearotttv.tv.provider.TianjinProvider
import com.clearotttv.tv.provider.TianyiProvider
import com.clearotttv.tv.provider.TvProvider
import com.clearotttv.tv.provider.XhncProvider
import com.clearotttv.tv.provider.XinjiangProvider
import com.clearotttv.tv.provider.XizangProvider
import com.clearotttv.tv.provider.XuexiProvider
import com.clearotttv.tv.provider.YspProvider
import com.clearotttv.tv.provider.YunnanProvider
import fi.iki.elonen.NanoHTTPD
import java.io.ByteArrayInputStream
import org.json.JSONObject

/**
 * 内置清流 HTTP 服务（路线 B 第一层）
 * 路由与 NestJS 服务保持一致：
 *   GET /api/{module}/video?vodId=xxx -> m3u8 或 302 直链
 *   GET /api/{module}/seg?u=xxx       -> 分片代理，支持 Range（hndj 为 /api/hndj/ts?tsurl=xxx）
 *   GET /api/migu/info?vodId=xxx      -> 咪咕频道信息
 *   GET /api/m3u?groups=央视,卫视      -> 聚合 m3u（央视/卫视/全国公共/数字付费/各省/电影/电视剧/少儿/其它）
 *   GET /api/channels                 -> 聚合频道清单 JSON
 */
class TvApiServer(port: Int) : NanoHTTPD(port) {

    /** 滑块反代的阿里云 acw_tc 会话 Cookie（进程内共享） */
    @Volatile
    private var captchaCookie: String? = null

    private val providers: Map<String, TvProvider> by lazy {
        listOf(
            HndjProvider(),
            HnProvider(),
            FhxProvider(),
            CztvProvider(),
            FjtvProvider(),
            JstvProvider(),
            JxntvProvider(),
            QtvProvider(),
            TianjinProvider(),
            HeilongjiangProvider(),
            JlntvProvider(),
            NmtvProvider(),
            LiaoningProvider(),
            DalianProvider(),
            SztvProvider(),
            XhncProvider(),
            KankanProvider(),
            XuexiProvider(),
            MiguProvider(),
            CctvProvider(),
            CbnProvider(),
            CsstProvider(),
            BtimeProvider(),
            TianyiProvider(),
            GdtvProvider(),
            YspProvider(),
            AdyProvider(),
            ChongqingProvider(),
            ChengduProvider(),
            SichuanCitiesProvider(),
            SichuanProvider(),
            GzstvProvider(),
            GansuProvider(),
            YunnanProvider(),
            ShanxiProvider(),
            ShaanxiProvider(),
            QinghaiProvider(),
            AnhuiProvider(),
            XinjiangProvider(),
            XizangProvider(),
            GuangxiProvider(),
            HainanProvider(),
            HebeiProvider(),
            ShandongProvider(),
            HubeiProvider(),
            CitytvProvider("gz"), CitytvProvider("hz"), CitytvProvider("nc"),
            CitytvProvider("xa"), CitytvProvider("sjz"), CitytvProvider("nb"),
        ).associateBy { it.module }
    }

    override fun serve(session: IHTTPSession): Response {
        val uri = session.uri
        Log.i("YspPerf", "srv req ${session.method} $uri")
        val params = HashMap<String, String>()
        for ((k, v) in session.parameters) {
            if (v.isEmpty()) continue
            params[k] = if (k == "groups" || k == "group") v.joinToString(",") else v[0]
        }
        val host = session.headers["host"] ?: "127.0.0.1:$listeningPort"
        val base = "http://$host"

        return try {
            when {
                // 四川观察凭据页的阿里云滑块反代（需在通用 OPTIONS 之前，带 Origin/Cookie 语义）
                uri == "/api/al" || uri.startsWith("/api/al/") -> handleCaptchaProxy(session, uri)

                session.method == Method.OPTIONS -> {
                    val res = newFixedLengthResponse(Response.Status.NO_CONTENT, MIME_PLAINTEXT, "")
                    res.addHeader("Access-Control-Allow-Origin", "*")
                    res.addHeader("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
                    res.addHeader("Access-Control-Allow-Headers", "*")
                    res
                }

                uri == "/api/m3u" || uri == "/api/m3u.m3u8" ||
                    uri == "/m3u" || uri == "/m3u.m3u8" ||
                    uri == "/api/all.m3u" || uri == "/all.m3u" ||
                    uri == "/api/all.m3u8" || uri == "/all.m3u8" -> {
                    val text = ChannelCatalog.buildM3u(base, params["groups"] ?: params["group"])
                    val res = newFixedLengthResponse(
                        Response.Status.OK,
                        "audio/x-mpegurl; charset=utf-8",
                        text,
                    )
                    res.addHeader("Content-Disposition", "inline; filename=\"clearotttv.m3u\"")
                    res.addHeader("Cache-Control", "no-cache")
                    res.addHeader("Access-Control-Allow-Origin", "*")
                    res
                }

                uri == "/api/channels" -> {
                    val json = ChannelCatalog.channelsJson(base)
                    val res = newFixedLengthResponse(
                        Response.Status.OK,
                        "application/json; charset=utf-8",
                        json,
                    )
                    res.addHeader("Cache-Control", "no-cache")
                    res.addHeader("Access-Control-Allow-Origin", "*")
                    res
                }

                uri == "/diag.html" -> diagPage()

                uri == "/diag.txt" -> {
                    val res = newFixedLengthResponse(
                        Response.Status.OK,
                        "text/plain; charset=utf-8",
                        Diagnostics.lastReport,
                    )
                    res.addHeader("Cache-Control", "no-store")
                    res.addHeader("Access-Control-Allow-Origin", "*")
                    res
                }

                uri == "/credential" -> credentialPage()

                uri == "/api/credential" -> handleCredentialRoot(params, session)

                uri == "/api/credential/fhx" -> handleCredentialPost(session) { body ->
                    CredentialService.updateFhxJson(body)
                }

                uri == "/api/credential/cbn/sms/send" -> handleCredentialPost(session) { body ->
                    CredentialService.sendCbnVerifyCodeJson(body)
                }

                uri == "/api/credential/cbn/sms/login" -> handleCredentialPost(session) { body ->
                    CredentialService.loginCbnBySmsJson(body)
                }

                uri == "/api/credential/btime/sms/send" -> handleCredentialPost(session) { body ->
                    CredentialService.sendBtimeVerifyCodeJson(body)
                }

                uri == "/api/credential/btime/sms/login" -> handleCredentialPost(session) { body ->
                    CredentialService.loginBtimeBySmsJson(body)
                }

                uri == "/api/credential/tianyi/sms/captcha" -> handleCredentialPost(session) {
                    CredentialService.getTianyiCaptchaJson()
                }

                uri == "/api/credential/tianyi/sms/send" -> handleCredentialPost(session) { body ->
                    CredentialService.sendTianyiVerifyCodeJson(body)
                }

                uri == "/api/credential/tianyi/sms/login" -> handleCredentialPost(session) { body ->
                    CredentialService.loginTianyiBySmsJson(body)
                }

                uri == "/api/credential/sichuan/sms/send" -> handleCredentialPost(session) { body ->
                    CredentialService.sendSichuanVerifyCodeJson(body)
                }

                uri == "/api/credential/sichuan/sms/login" -> handleCredentialPost(session) { body ->
                    CredentialService.loginSichuanBySmsJson(body)
                }

                uri.startsWith("/api/") -> handleApi(uri, params, session, base)

                else -> newFixedLengthResponse(
                    Response.Status.NOT_FOUND,
                    MIME_PLAINTEXT,
                    "not found",
                )
            }
        } catch (e: ApiError) {
            Log.w("YspPerf", "srv err $uri ApiError(${e.status}): ${e.message}")
            errorJson(e.status, e.message ?: "API not available")
        } catch (e: HndjForbiddenException) {
            Log.w("YspPerf", "srv err $uri forbidden: ${e.message}")
            errorJson(403, e.message ?: "forbidden")
        } catch (e: Exception) {
            Log.w("YspPerf", "srv err $uri ${e.javaClass.simpleName}: ${e.message}")
            errorJson(502, e.message ?: "API not available")
        }
    }

    private fun handleApi(
        uri: String,
        params: Map<String, String>,
        session: IHTTPSession,
        base: String,
    ): Response {
        val parts = uri.split('/').filter { it.isNotEmpty() }
        if (parts.size < 3 || parts[0] != "api") throw ApiError(404, "not found")
        val module = parts[1].lowercase()
        val action = parts[2].lowercase()
        val provider = providers[module] ?: throw ApiError(404, "unknown module")
        if (!CredentialStore.isProviderEnabled(module)) throw ApiError(403, "provider disabled")

        if (module == "migu" && action == "info") {
            val json = (provider as MiguProvider).getInfo(params["vodId"])
            val res = newFixedLengthResponse(
                Response.Status.OK,
                "application/json; charset=utf-8",
                json,
            )
            res.addHeader("Cache-Control", "no-cache")
            res.addHeader("Access-Control-Allow-Origin", "*")
            return res
        }

        return when (action) {
            "video", "video.m3u8", "playlist", "playlist.m3u8" ->
                handlePlaylist(provider, base, params)

            "seg", "ts" ->
                handleSegment(provider, params, session.headers["range"])

            else -> throw ApiError(404, "not found")
        }
    }

    private fun handlePlaylist(
        provider: TvProvider,
        base: String,
        params: Map<String, String>,
    ): Response {
        return when (val result = provider.getPlaylist(base, params)) {
            is PlaylistResult.M3u8 -> {
                val res = newFixedLengthResponse(
                    Response.Status.OK,
                    "application/vnd.apple.mpegurl; charset=utf-8",
                    result.text,
                )
                res.addHeader("Cache-Control", "no-cache, no-store, must-revalidate")
                res.addHeader("Access-Control-Allow-Origin", "*")
                res
            }

            is PlaylistResult.Redirect -> {
                val res = newFixedLengthResponse(STATUS_FOUND, MIME_PLAINTEXT, "")
                res.addHeader("Location", result.url)
                res.addHeader("Cache-Control", "no-cache, no-store, must-revalidate")
                res.addHeader("Access-Control-Allow-Origin", "*")
                res
            }
        }
    }

    private fun handleSegment(
        provider: TvProvider,
        params: Map<String, String>,
        range: String?,
    ): Response {
        val result = provider.getSegment(params, range)
        val status = if (result.status == 206) {
            Response.Status.PARTIAL_CONTENT
        } else {
            Response.Status.OK
        }
        val res = newFixedLengthResponse(
            status,
            result.contentType,
            ByteArrayInputStream(result.body),
            result.body.size.toLong(),
        )
        res.addHeader("Accept-Ranges", "bytes")
        if (result.contentRange != null) {
            res.addHeader("Content-Range", result.contentRange)
        }
        res.addHeader("Cache-Control", "no-cache")
        res.addHeader("Access-Control-Allow-Origin", "*")
        return res
    }

    private fun errorJson(statusCode: Int, message: String): Response {
        val escaped = message
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", " ")
            .replace("\r", " ")
        val body = """{"statusCode":$statusCode,"message":"$escaped"}"""
        val status = object : Response.IStatus {
            override fun getDescription(): String = when (statusCode) {
                400 -> "400 Bad Request"
                401 -> "401 Unauthorized"
                403 -> "403 Forbidden"
                404 -> "404 Not Found"
                405 -> "405 Method Not Allowed"
                429 -> "429 Too Many Requests"
                500 -> "500 Internal Server Error"
                502 -> "502 Bad Gateway"
                503 -> "503 Service Unavailable"
                else -> "$statusCode Error"
            }
            override fun getRequestStatus(): Int = statusCode
        }
        val res = newFixedLengthResponse(
            status,
            "application/json; charset=utf-8",
            body,
        )
        res.addHeader("Access-Control-Allow-Origin", "*")
        return res
    }

    private fun credentialPage(): Response {
        val res = newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", CredentialPage.html)
        res.addHeader("Cache-Control", "no-store")
        return res
    }

    private fun handleCredentialRoot(params: Map<String, String>, session: IHTTPSession): Response {
        if (session.method != Method.GET) throw ApiError(405, "method not allowed")
        val accept = session.headers["accept"].orEmpty()
        if (accept.contains("text/html", ignoreCase = true)) return credentialPage()
        val refresh = params["refresh"] == "1" || params["refresh"].equals("true", ignoreCase = true)
        return jsonResponse(CredentialService.getCredentialsJson(refresh))
    }

    private fun handleCredentialPost(session: IHTTPSession, handler: (JSONObject) -> String): Response {
        if (session.method != Method.POST) throw ApiError(405, "method not allowed")
        val files = HashMap<String, String>()
        try {
            session.parseBody(files)
        } catch (e: Exception) {
            throw ApiError(400, "request body must be a JSON object")
        }
        val raw = files["postData"].orEmpty().trim()
        if (raw.isEmpty()) throw ApiError(400, "request body must be a JSON object")
        val body = try {
            JSONObject(raw)
        } catch (e: Exception) {
            throw ApiError(400, "request body must be a JSON object")
        }
        return jsonResponse(handler(body))
    }

    /**
     * 四川观察凭据页的阿里云滑块反代，对应 NestJS captcha-proxy.controller.ts：
     * 页面经 XHR 钩子把 {prefix}.captcha-open.aliyuncs.com 的请求改写到本地 /api/al 前缀，
     * 这里转发真实主机并把 Origin/Referer 改写为 sctv.com 官方页（阿里云风控拒绝 localhost 等非官方来源），
     * 同时维护 acw_tc 会话 Cookie。
     */
    private fun handleCaptchaProxy(session: IHTTPSession, uri: String): Response {
        val pageOrigin = session.headers["origin"].orEmpty()
        if (session.method == Method.OPTIONS) {
            val res = newFixedLengthResponse(Response.Status.NO_CONTENT, MIME_PLAINTEXT, "")
            if (pageOrigin.isNotEmpty()) res.addHeader("Access-Control-Allow-Origin", pageOrigin)
            res.addHeader("Access-Control-Allow-Credentials", "true")
            res.addHeader("Access-Control-Allow-Headers", "*")
            res.addHeader("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
            return res
        }
        if (session.method != Method.GET && session.method != Method.POST) {
            throw ApiError(405, "method not allowed")
        }
        val query = session.queryParameterString.orEmpty()
        var path = uri.removePrefix("/api/al")
        if (path.isEmpty()) path = "/"
        if (!path.startsWith("/")) path = "/$path"
        if (query.isNotEmpty()) path = "$path?$query"

        val body = readRequestBody(session)
        val headers = LinkedHashMap<String, String>()
        val dropped = setOf(
            "host", "origin", "referer", "cookie", "connection",
            "content-length", "accept-encoding", "keep-alive",
        )
        for ((key, value) in session.headers) {
            if (key.lowercase() in dropped) continue
            headers[key] = value
        }
        headers["Origin"] = CAPTCHA_UPSTREAM_ORIGIN
        headers["Referer"] = CAPTCHA_UPSTREAM_REFERER
        captchaCookie?.let { headers["Cookie"] = it }
        if (body.isNotEmpty()) headers["Content-Length"] = body.size.toString()

        val upstream = HttpUtil.request(
            "https://$CAPTCHA_UPSTREAM_HOST$path",
            session.method.name,
            headers,
            if (body.isEmpty()) null else body,
            15000,
            false,
        )
        upstream.header("Set-Cookie")?.let { raw ->
            val parsed = parseCookieHeader(raw)
            if (parsed.isNotEmpty()) captchaCookie = parsed
        }

        val res = newFixedLengthResponse(
            captchaStatus(upstream.status),
            upstream.header("Content-Type") ?: "application/json; charset=utf-8",
            ByteArrayInputStream(upstream.body),
            upstream.body.size.toLong(),
        )
        if (pageOrigin.isNotEmpty()) res.addHeader("Access-Control-Allow-Origin", pageOrigin)
        res.addHeader("Access-Control-Allow-Credentials", "true")
        res.addHeader("Access-Control-Expose-Headers", "X-AUTH-MSG")
        return res
    }

    /** 直接读取请求体（NanoHTTPD 仅在 parseBody 时才消费输入流，此处保持字节原样转发） */
    private fun readRequestBody(session: IHTTPSession): ByteArray {
        val length = session.headers["content-length"]?.toIntOrNull() ?: return ByteArray(0)
        if (length <= 0) return ByteArray(0)
        val buffer = ByteArray(length)
        var offset = 0
        val input = session.inputStream
        while (offset < length) {
            val read = input.read(buffer, offset, length - offset)
            if (read < 0) break
            offset += read
        }
        return if (offset == length) buffer else buffer.copyOf(offset)
    }

    private fun parseCookieHeader(raw: String): String {
        val out = LinkedHashMap<String, String>()
        for (block in raw.split(Regex(""",\s*(?=[A-Za-z0-9_-]+=)"""))) {
            val pair = block.substringBefore(';').trim()
            val idx = pair.indexOf('=')
            if (idx > 0) out[pair.substring(0, idx).trim()] = pair.substring(idx + 1).trim()
        }
        return out.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    private fun captchaStatus(code: Int): Response.IStatus {
        val known = when (code) {
            200 -> "OK"
            201 -> "Created"
            204 -> "No Content"
            301 -> "Moved Permanently"
            302 -> "Found"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            429 -> "Too Many Requests"
            500 -> "Internal Server Error"
            502 -> "Bad Gateway"
            503 -> "Service Unavailable"
            else -> "Error"
        }
        return object : Response.IStatus {
            override fun getDescription(): String = "$code $known"
            override fun getRequestStatus(): Int = code
        }
    }

    private fun jsonResponse(body: String): Response {
        val res = newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", body)
        res.addHeader("Cache-Control", "no-store")
        res.addHeader("Access-Control-Allow-Origin", "*")
        return res
    }

    private fun diagPage(): Response {
        val html = """
<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>clearOTTTV 诊断信息</title>
<style>body{font-family:system-ui,sans-serif;margin:20px;background:#111;color:#eee}pre{white-space:pre-wrap;background:#1c1c1c;padding:12px;border-radius:8px}button{font-size:18px;padding:10px 20px}</style>
</head><body><h3>clearOTTTV 诊断信息</h3><pre id="diag">加载中...</pre>
<button onclick="copyDiag()">复制诊断信息</button>
<script>
fetch('/diag.txt').then(function(r){return r.text()}).then(function(t){document.getElementById('diag').textContent=t});
function copyDiag(){var t=document.getElementById('diag').textContent||'';if(navigator.clipboard){navigator.clipboard.writeText(t).then(function(){alert('已复制')})}else{var a=document.createElement('textarea');a.value=t;document.body.appendChild(a);a.select();document.execCommand('copy');document.body.removeChild(a);alert('已复制')}}
</script></body></html>
""".trimIndent()
        val res = newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", html)
        res.addHeader("Cache-Control", "no-store")
        return res
    }

    companion object {
        /** 四川观察滑块反代目标（固定前缀 misuh3，与 NestJS captcha-proxy 一致） */
        private const val CAPTCHA_UPSTREAM_HOST = "misuh3.captcha-open.aliyuncs.com"
        private const val CAPTCHA_UPSTREAM_ORIGIN = "https://kscgc.sctv.com"
        private const val CAPTCHA_UPSTREAM_REFERER = "https://kscgc.sctv.com/sctv/h5/scgc_captcha/v2/"

        private val STATUS_FOUND: Response.IStatus = object : Response.IStatus {
            override fun getDescription(): String = "302 Found"
            override fun getRequestStatus(): Int = 302
        }
    }
}
