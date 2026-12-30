package com.clearotttv.tv.api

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
        val params = HashMap<String, String>()
        for ((k, v) in session.parameters) {
            if (v.isEmpty()) continue
            params[k] = if (k == "groups" || k == "group") v.joinToString(",") else v[0]
        }
        val host = session.headers["host"] ?: "127.0.0.1:$listeningPort"
        val base = "http://$host"

        return try {
            when {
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

                uri.startsWith("/api/") -> handleApi(uri, params, session, base)

                else -> newFixedLengthResponse(
                    Response.Status.NOT_FOUND,
                    MIME_PLAINTEXT,
                    "not found",
                )
            }
        } catch (e: ApiError) {
            errorJson(e.status, e.message ?: "API not available")
        } catch (e: HndjForbiddenException) {
            errorJson(403, e.message ?: "forbidden")
        } catch (e: Exception) {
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
        private val STATUS_FOUND: Response.IStatus = object : Response.IStatus {
            override fun getDescription(): String = "302 Found"
            override fun getRequestStatus(): Int = 302
        }
    }
}
