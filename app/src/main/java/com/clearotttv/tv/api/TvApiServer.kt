package com.clearotttv.tv.api

import com.clearotttv.tv.provider.HndjForbiddenException
import com.clearotttv.tv.provider.HndjProvider
import fi.iki.elonen.NanoHTTPD
import java.io.ByteArrayInputStream

/**
 * 内置清流 HTTP 服务（路线 B 第一层）
 * 路由与现有 NestJS 服务保持一致：
 *   GET /api/hndj/video?vodId=xxx   -> 本地 m3u8（分片已改写为 /api/hndj/ts）
 *   GET /api/hndj/ts?tsurl=xxx      -> 分片代理，支持 Range
 *   GET /api/channels               -> 频道清单 JSON
 */
class TvApiServer(port: Int) : NanoHTTPD(port) {

    private val hndj = HndjProvider()

    override fun serve(session: IHTTPSession): Response {
        val uri = session.uri
        val params = session.parameters
        return try {
            when (uri) {
                "/api/hndj/video", "/api/hndj/video.m3u8" -> {
                    val base = "http://" + (session.headers["host"] ?: "127.0.0.1:$listeningPort")
                    val text = hndj.getPlaylist(
                        base,
                        params["channelId"]?.firstOrNull(),
                        params["vodId"]?.firstOrNull(),
                    )
                    val res = newFixedLengthResponse(
                        Response.Status.OK,
                        "application/vnd.apple.mpegurl; charset=utf-8",
                        text,
                    )
                    res.addHeader("Cache-Control", "no-cache, no-store, must-revalidate")
                    res.addHeader("Access-Control-Allow-Origin", "*")
                    res
                }

                "/api/hndj/ts" -> {
                    val result = hndj.getSegment(
                        params["tsurl"]?.firstOrNull(),
                        session.headers["range"],
                    )
                    val status = if (result.status == 206) {
                        Response.Status.PARTIAL_CONTENT
                    } else {
                        Response.Status.OK
                    }
                    val res = newFixedLengthResponse(
                        status,
                        "video/mp2t",
                        ByteArrayInputStream(result.body),
                        result.body.size.toLong(),
                    )
                    res.addHeader("Accept-Ranges", "bytes")
                    if (result.contentRange != null) {
                        res.addHeader("Content-Range", result.contentRange)
                    }
                    res.addHeader("Cache-Control", "public, max-age=60")
                    res.addHeader("Access-Control-Allow-Origin", "*")
                    res
                }

                "/api/channels" -> {
                    val json = HndjProvider.CHANNELS.joinToString(
                        prefix = "[", postfix = "]"
                    ) {
                        """{"vodId":"${it.vodId}","name":"${it.name}"}"""
                    }
                    newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", json)
                }

                else -> newFixedLengthResponse(
                    Response.Status.NOT_FOUND,
                    MIME_PLAINTEXT,
                    "not found",
                )
            }
        } catch (e: HndjForbiddenException) {
            errorJson(403, e.message ?: "forbidden")
        } catch (e: Exception) {
            errorJson(502, e.message ?: "API not available")
        }
    }

    private fun errorJson(statusCode: Int, message: String): Response {
        val body = """{"statusCode":$statusCode,"message":"$message"}"""
        val status = object : Response.IStatus {
            override fun getDescription(): String = "Status $statusCode"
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
}
