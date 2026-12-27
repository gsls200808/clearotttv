package com.clearotttv.tv.provider

/** 频道条目：module 对应路由 /api/<module>/video，group 为来源名，kind/region 可显式指定电视广播与省份 */
data class TvChannel(
    val module: String,
    val vodId: String,
    val name: String,
    val group: String,
    val kind: ChannelKind? = null,
    val region: String? = null,
)

/** 统一业务错误，status 为返回给播放器的 HTTP 状态码 */
class ApiError(val status: Int, message: String) : RuntimeException(message)

sealed class PlaylistResult {
    /** 返回改写后的 m3u8 文本 */
    data class M3u8(val text: String) : PlaylistResult()

    /** 返回 302 重定向到直接流地址 */
    data class Redirect(val url: String) : PlaylistResult()
}

data class SegmentResult(
    val status: Int,
    val body: ByteArray,
    val contentRange: String? = null,
    val contentType: String = "video/mp2t",
)

/** 分片 Range 切片（仅在服务端已拿到完整分片时使用） */
object SegmentRange {
    fun slice(full: ByteArray, rangeHeader: String?): SegmentResult {
        val total = full.size
        if (rangeHeader.isNullOrEmpty() || total <= 0) return SegmentResult(200, full, null)
        val m = Regex("^bytes=(\\d*)-(\\d*)$").find(rangeHeader.trim())
            ?: return SegmentResult(200, full, null)
        val s = m.groupValues[1]
        val e = m.groupValues[2]
        if (s.isEmpty() && e.isEmpty()) return SegmentResult(200, full, null)
        val start: Int
        val end: Int
        if (s.isEmpty()) {
            val suffix = e.toIntOrNull() ?: return SegmentResult(200, full, null)
            if (suffix <= 0) return SegmentResult(200, full, null)
            start = maxOf(0, total - suffix)
            end = total - 1
        } else {
            start = s.toIntOrNull() ?: return SegmentResult(200, full, null)
            if (start < 0 || start >= total) return SegmentResult(200, full, null)
            val parsedEnd = e.toIntOrNull() ?: (total - 1)
            end = minOf(parsedEnd, total - 1)
        }
        if (start > end) return SegmentResult(200, full, null)
        return SegmentResult(
            206,
            full.copyOfRange(start, end + 1),
            "bytes $start-$end/$total",
        )
    }
}

/**
 * 各源统一接口（与 NestJS 版 controller 行为对应）：
 * - getPlaylist 对应 GET /api/<module>/video
 * - getSegment  对应 GET /api/<module>/seg
 * params 为已解码的 query 参数（取第一个值）
 */
interface TvProvider {
    val module: String

    fun getPlaylist(baseUrl: String, params: Map<String, String>): PlaylistResult

    fun getSegment(params: Map<String, String>, range: String?): SegmentResult =
        throw ApiError(404, "segment not supported")
}
