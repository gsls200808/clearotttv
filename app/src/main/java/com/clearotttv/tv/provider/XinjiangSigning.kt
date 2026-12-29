package com.clearotttv.tv.provider

import java.net.URL
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.spec.X509EncodedKeySpec
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import javax.crypto.Cipher

data class XinjiangSigningMaterial(
    val date: String,
    val randomString: String,
    val randomNumber: Int,
    val publicKey: String,
)

/** 新疆广电官网 Nuxt 包的静态签名解析：只解析字符串数组与当日配置，不执行任何下载到的 JS，对应 NestJS src/xinjiang/signing.ts */
object XinjiangSigning {
    private const val IDENTIFIER = "[A-Za-z_\$][\\w\$]*"
    private val PUBLIC_KEY_RE = Regex("-----BEGIN PUBLIC KEY-----\\r?\\n(?:[A-Za-z0-9+/=]{1,80}\\r?\\n)+-----END PUBLIC KEY-----")
    private val ARRAY_FUNCTION_RE = Regex(
        """function\s+($IDENTIFIER)\(\)\{const\s+($IDENTIFIER)=(\[[\s\S]*?\]);return\s+\1=function\(\)\{return\s+\2\},\1\(\)\}""",
    )
    private val CHECK_PATTERN = Regex(
        """\(function\(($IDENTIFIER),($IDENTIFIER)\)\{const ($IDENTIFIER)=($IDENTIFIER),($IDENTIFIER)=\1\(\);""" +
            """(?:for\(;;\)|while\(!!\[\]\))\{?try\{if\(([\s\S]*?)\)break;""" +
            """($IDENTIFIER)\.push\(\7\.shift\(\)\)\}catch\($IDENTIFIER\)\{\7\.push\(\7\.shift\(\)\)\}\}\)\)""" +
            """\(($IDENTIFIER),(-?\d+(?:\.\d+)?)\)""",
    )
    private val ALIAS_PATTERN = Regex("""(?:const|let|var)\s+($IDENTIFIER)=($IDENTIFIER)[,;]""")
    private val CONFIG_KEYS = setOf("date", "random_string", "random_number")
    private val STRING_ESCAPES = mapOf(
        'n' to '\n', 't' to '\t', 'r' to '\r', 'b' to '\b',
        'f' to 12.toChar(), 'v' to 11.toChar(), '0' to 0.toChar(),
    )
    private const val NUMBER_SOURCE = "-?(?:0[xX][0-9a-fA-F]+|\\d+(?:\\.\\d+)?(?:[eE][+-]?\\d+)?)"
    private val ARRAY_ITEM_RE = Regex(
        """\s*(?:"((?:\\.|[^"\\])*)"|'((?:\\.|[^'\\])*)'|`((?:\\.|[^`\\])*)`|($NUMBER_SOURCE)|(true|false|null))""",
    )
    private val STRIP_TAIL_RE = Regex("[=!]==?\\s*$IDENTIFIER\\s*$")
    private val PARSE_INT_RE = Regex("""parseInt\(\s*$IDENTIFIER\s*\(\s*(\d+)\s*\)\s*\)""")
    private val TOKENIZE_RE = Regex("""\s*([()+\-*/]|NaN|\d+)""")
    private val ENDPOINT_RE = Regex("^/api/[A-Za-z0-9/]+$")
    private val STAMP_RE = Regex("^\\d{10,16}$")
    private val SCRIPT_RE = Regex("""<script\b[^>]*\bsrc=["']([^"']+)["'][^>]*>""", RegexOption.IGNORE_CASE)
    private val NUXT_PATH_RE = Regex("^/_nuxt/[A-Za-z0-9_-]+\\.js$")
    private val DATE_RE = Regex("^\\d{4}-\\d{2}-\\d{2}$")
    private val TOKEN_RE = Regex("^[A-Za-z0-9]+$")

    private data class Config(val date: String, val token: String, val number: Int)
    private data class DecodedArray(val decode: (Int) -> Any?, val names: Set<String>)

    fun shanghaiDate(now: Long = System.currentTimeMillis()): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("Asia/Shanghai")
        return fmt.format(java.util.Date(now))
    }

    private fun escapeRegExp(value: String): String = Regex.escape(value)

    private fun unescapeLiteral(raw: String): String? {
        val out = StringBuilder()
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (ch != '\\') {
                out.append(ch)
                i++
                continue
            }
            i++
            if (i >= raw.length) return null
            val next = raw[i]
            if (next == 'u' || next == 'x') {
                val width = if (next == 'u') 4 else 2
                if (i + width >= raw.length) return null
                val hex = raw.substring(i + 1, i + 1 + width)
                val re = if (width == 4) Regex("^[0-9a-fA-F]{4}$") else Regex("^[0-9a-fA-F]{2}$")
                if (!re.matches(hex)) return null
                out.append(hex.toInt(16).toChar())
                i += width + 1
                continue
            }
            if (next == '\n') {
                i++
                continue
            }
            if (next == '\r') {
                i++
                if (i < raw.length && raw[i] == '\n') i++
                continue
            }
            val mapped = STRING_ESCAPES[next] ?: next
            out.append(mapped)
            i++
        }
        return out.toString()
    }

    private fun parseNumber(raw: String): Double {
        return if (raw.startsWith("0x", ignoreCase = true)) {
            raw.substring(2).toLongOrNull(16)?.toDouble() ?: Double.NaN
        } else {
            raw.toDoubleOrNull() ?: Double.NaN
        }
    }

    /** 用 sticky 语义逐项解析 JS 数组字面量；含模板占位或不支持语法时返回 null */
    private fun parseArrayLiteral(text: String): List<Any?>? {
        var at = 0
        fun skipSpace() {
            while (at < text.length && text[at].isWhitespace()) at++
        }
        val values = ArrayList<Any?>()
        skipSpace()
        if (at >= text.length || text[at] != '[') return null
        at++
        skipSpace()
        if (at < text.length && text[at] == ']') {
            at++
            skipSpace()
            return if (at == text.length) values else null
        }
        while (true) {
            val m = ARRAY_ITEM_RE.find(text, at) ?: return null
            if (m.range.first != at) return null
            at = m.range.last + 1
            val literal = m.groups[1]?.value ?: m.groups[2]?.value ?: m.groups[3]?.value
            if (literal != null) {
                if (m.groups[3] != null && literal.contains("\${")) return null
                val value = unescapeLiteral(literal) ?: return null
                values.add(value)
            } else if (m.groups[4] != null) {
                values.add(parseNumber(m.groupValues[4]))
            } else if (m.groups[5] != null) {
                when (m.groupValues[5]) {
                    "null" -> values.add(null)
                    "true" -> values.add(true)
                    else -> values.add(false)
                }
            } else {
                return null
            }
            skipSpace()
            if (at < text.length && text[at] == ',') {
                at++
                skipSpace()
                if (at < text.length && text[at] == ']') {
                    at++
                    skipSpace()
                    return if (at == text.length) values else null
                }
                continue
            }
            if (at < text.length && text[at] == ']') {
                at++
                skipSpace()
                return if (at == text.length) values else null
            }
            return null
        }
    }

    private fun parseIntLike(value: Any?): Int {
        if (value is Number) return value.toInt()
        if (value is Boolean) return if (value) 1 else 0
        val s = (value?.toString() ?: return 0).trimStart()
        if (s.isEmpty()) return 0
        var i = 0
        if (s[i] == '+' || s[i] == '-') i++
        val start = i
        while (i < s.length && s[i].isDigit()) i++
        if (i == start) return 0
        return s.substring(0, i).toIntOrNull() ?: 0
    }

    private fun foldChecksum(expression: String, decode: (Int) -> Any?): String {
        val body = expression.replace(STRIP_TAIL_RE, "")
        return body.replace(PARSE_INT_RE) { m ->
            parseIntLike(decode(m.groupValues[1].toInt())).toString()
        }
    }

    private fun tokenizeArithmetic(source: String): List<String> {
        val tokens = ArrayList<String>()
        var at = 0
        while (at < source.length) {
            val m = TOKENIZE_RE.find(source, at) ?: throw RuntimeException("无法解析: ${source.substring(at, minOf(source.length, at + 24))}")
            if (m.range.first != at) throw RuntimeException("无法解析: ${source.substring(at, minOf(source.length, at + 24))}")
            tokens.add(m.groupValues[1])
            at = m.range.last + 1
        }
        return tokens
    }

    private class ArithmeticParser(private val tokens: List<String>) {
        private var at = 0

        private fun peek(): String? = tokens.getOrNull(at)
        private fun eat(): String = tokens[at++]

        private fun factor(): Double {
            if (peek() == "(") {
                eat()
                val value = sum()
                if (eat() != ")") throw RuntimeException("自检表达式括号不匹配")
                return value
            }
            val token = eat()
            if (token == "NaN") return Double.NaN
            if (!token.matches(Regex("^\\d+$"))) throw RuntimeException("自检表达式含非数字记号")
            return token.toDouble()
        }

        private fun unary(): Double {
            if (peek() == "-") { eat(); return -unary() }
            if (peek() == "+") { eat(); return unary() }
            return factor()
        }

        private fun product(): Double {
            var value = unary()
            while (peek() == "*" || peek() == "/") {
                val op = eat()
                val operand = unary()
                value = if (op == "*") value * operand else value / operand
            }
            return value
        }

        private fun sum(): Double {
            var value = product()
            while (peek() == "+" || peek() == "-") {
                val op = eat()
                val operand = product()
                value = if (op == "+") value + operand else value - operand
            }
            return value
        }

        fun parse(): Double {
            val value = sum()
            if (at != tokens.size) throw RuntimeException("自检表达式尾部残留")
            return value
        }
    }

    private fun evaluateArithmetic(tokens: List<String>): Double = ArithmeticParser(tokens).parse()

    private fun decoderPattern(arrayName: String): Regex {
        val name = escapeRegExp(arrayName)
        return Regex(
            """function\s+($IDENTIFIER)\(($IDENTIFIER)(?:,[^)]*)?\)\{(?:return\s+\2=\2-(\d+),$name\(\)\[\2\]""" +
                """|const\s+($IDENTIFIER)=$name\(\);return\s+\1=function\(($IDENTIFIER)(?:,[^)]*)?\)\{return\s+\5=\5-(\d+),\4\[\5\]\},\1\([^)]*\))""",
        )
    }

    private fun solveStringArray(bundle: String, arrayName: String, values: List<Any?>): DecodedArray? {
        val decoder = decoderPattern(arrayName).find(bundle) ?: return null
        val decoderName = decoder.groupValues[1]
        val offsetText = if (decoder.groupValues[3].isNotEmpty()) decoder.groupValues[3] else decoder.groupValues[6]
        val offset = offsetText.toIntOrNull() ?: return null

        val names = HashSet<String>()
        names.add(decoderName)
        for (m in ALIAS_PATTERN.findAll(bundle)) {
            if (m.groupValues[2] == decoderName) names.add(m.groupValues[1])
        }

        for (check in CHECK_PATTERN.findAll(bundle)) {
            if (check.groupValues[4] != decoderName || check.groupValues[8] != arrayName) continue
            val expression = check.groupValues[6]
            val target = check.groupValues[9].toDoubleOrNull() ?: continue
            val rotated = values.toMutableList()
            val decode: (Int) -> Any? = { index -> rotated.getOrNull(index - offset) ?: Double.NaN }
            for (rotation in 0..rotated.size) {
                var passed = false
                try {
                    passed = evaluateArithmetic(tokenizeArithmetic(foldChecksum(expression, decode))) == target
                } catch (e: Exception) {
                    // 旋转失败，继续下一种
                }
                if (passed) return DecodedArray(decode, names)
                rotated.add(rotated.removeAt(0))
            }
        }
        return null
    }

    private fun jsonQuote(value: String): String {
        val out = StringBuilder("\"")
        for (ch in value) {
            when (ch) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                else -> if (ch.code < 0x20) out.append("\\u%04x".format(ch.code)) else out.append(ch)
            }
        }
        return out.append('"').toString()
    }

    private fun decodeAssignments(block: String, decode: (Int) -> Any?, names: Set<String>): String {
        val call = names.map { escapeRegExp(it) }.joinToString("|")
        val assignmentPattern = Regex(
            """($IDENTIFIER)(?:\.($IDENTIFIER)|\[($call)\((\d+)\)\])=("((?:\\.|[^"\\])*)"|($call)\((\d+)\)|(-?\d+))""",
        )
        return assignmentPattern.replace(block) { m ->
            val name = m.groupValues[1]
            val key = if (m.groups[3] != null) {
                decode(m.groupValues[4].toInt())?.toString()
            } else {
                m.groupValues[2]
            }
            if (!CONFIG_KEYS.contains(key)) return@replace m.value
            val quoted = m.groups[5]
            val valueDecoder = m.groups[6]
            val plain = m.groups[8]
            when {
                quoted != null -> "$name.$key=${jsonQuote(quoted.value)}"
                valueDecoder != null -> {
                    val value = decode(m.groupValues[7].toInt())
                    if (value is String) "$name.$key=${jsonQuote(value)}" else m.value
                }
                plain != null -> "$name.$key=${plain.value}"
                else -> m.value
            }
        }
    }

    private fun collectConfigs(block: String): List<Config> {
        val merged = ArrayList<Config>()
        val records = LinkedHashMap<String, MutableMap<String, Any?>>()
        val entryPattern = Regex(
            """($IDENTIFIER)(?:\.(date|random_string|random_number)|\["(date|random_string|random_number)"\])=(?:"((?:\\.|[^"\\])*)"|(\d+))""",
        )
        fun flush(record: Map<String, Any?>?) {
            if (record == null) return
            val date = record["date"] as? String ?: return
            val token = record["token"] as? String ?: return
            val number = record["number"] as? Int ?: return
            if (!DATE_RE.matches(date)) return
            if (token.isEmpty() || !TOKEN_RE.matches(token) || token == date) return
            if (number < 0) return
            merged.add(Config(date, token, number))
        }
        for (m in entryPattern.findAll(block)) {
            val name = m.groupValues[1]
            val key = if (m.groups[2] != null) m.groupValues[2] else m.groupValues[3]
            if (key == "date") {
                flush(records[name])
                records[name] = mutableMapOf("date" to (unescapeLiteral(m.groupValues[4]) ?: m.groupValues[4]))
                continue
            }
            val record = records.getOrPut(name) { mutableMapOf() }
            if (key == "random_string") record["token"] = unescapeLiteral(m.groupValues[4]) ?: m.groupValues[4]
            else record["number"] = m.groupValues[5].toIntOrNull() ?: 0
        }
        for (record in records.values) flush(record)
        return merged
    }

    fun extractSigningMaterial(bundle: String, date: String = shanghaiDate()): XinjiangSigningMaterial {
        if (bundle.length > 4 * 1024 * 1024) throw RuntimeException("新疆广电签名脚本无效或过大")
        val publicKey = PUBLIC_KEY_RE.find(bundle)?.value ?: throw RuntimeException("新疆广电签名脚本缺少公钥")
        for (match in ARRAY_FUNCTION_RE.findAll(bundle)) {
            val values = parseArrayLiteral(match.groupValues[3]) ?: continue
            if (!values.contains("date") || !values.contains("random_string") || !values.contains("random_number")) continue
            val solved = solveStringArray(bundle, match.groupValues[1], values) ?: continue
            val start = maxOf(0, match.range.first - 40_000)
            val end = minOf(bundle.length, match.range.last + 1 + 40_000)
            val configs = collectConfigs(decodeAssignments(bundle.substring(start, end), solved.decode, solved.names))
            val config = configs.firstOrNull {
                it.date == date && it.token.length >= 32 && it.number < it.token.length
            }
            if (config != null) return XinjiangSigningMaterial(config.date, config.token, config.number, publicKey)
        }
        throw RuntimeException("新疆广电签名脚本没有 $date 的配置")
    }

    private fun md5Ascii(message: String): String {
        val md = MessageDigest.getInstance("MD5")
        val bytes = ByteArray(message.length)
        for (i in message.indices) bytes[i] = (message[i].code and 0xff).toByte()
        return bytesToHex(md.digest(bytes))
    }

    private fun sha256Ascii(message: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        val bytes = ByteArray(message.length)
        for (i in message.indices) bytes[i] = (message[i].code and 0xff).toByte()
        return bytesToHex(md.digest(bytes))
    }

    private fun bytesToHex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) sb.append("%02x".format(b.toInt() and 0xff))
        return sb.toString()
    }

    private fun randomPart(): String {
        val raw = (Math.random() * 7.205759403792793e16).toLong()
        return java.lang.Long.toString(raw, 36).takeLast(7).padStart(7, '0')
    }

    fun createSignedParams(
        endpoint: String,
        stamp: String,
        material: XinjiangSigningMaterial,
        now: Long = System.currentTimeMillis(),
    ): Map<String, String> {
        if (!ENDPOINT_RE.matches(endpoint) || !STAMP_RE.matches(stamp)) throw RuntimeException("新疆广电签名接口路径或时间戳无效")
        val randomString = material.randomString
        val randomNumber = material.randomNumber
        if (randomNumber < 0 || randomNumber >= randomString.length || !PUBLIC_KEY_RE.matches(material.publicKey)) {
            throw RuntimeException("新疆广电签名材料无效")
        }
        val guid = "${now.toString(36)}-${randomPart()}"
        val signGuid = guid.substring(0, 8) + "y" + guid.substring(9)
        val token = randomString.substring(0, randomNumber) + randomString.substring(randomNumber + 1)
        val message = token + (if (randomNumber >= 15) signGuid else "") + stamp + endpoint.substring(1)
        val digest = md5Ascii(message)
        val pem = material.publicKey
            .replace("-----BEGIN PUBLIC KEY-----", "")
            .replace("-----END PUBLIC KEY-----", "")
            .replace(Regex("\\s"), "")
        val publicKey = KeyFactory.getInstance("RSA")
            .generatePublic(X509EncodedKeySpec(HttpUtil.b64Decode(pem)))
        val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        cipher.init(Cipher.ENCRYPT_MODE, publicKey)
        val encrypted = HttpUtil.b64Encode(cipher.doFinal(token.toByteArray(Charsets.US_ASCII)))

        var x = 0
        var hash: String
        do {
            hash = sha256Ascii("$now$x")
            x++
        } while (!hash.startsWith("000"))
        return mapOf(
            "stamp" to stamp,
            "guid" to guid,
            "sign" to digest + encrypted,
            "x" to (x - 1).toString(),
            "ts" to now.toString(),
            "hash" to hash,
        )
    }

    fun scriptUrls(html: String, pageUrl: String): List<String> {
        if (html.length > 4 * 1024 * 1024) throw RuntimeException("新疆广电官网页面无效或过大")
        val host = URL(pageUrl).host.lowercase()
        val urls = LinkedHashSet<String>()
        for (m in SCRIPT_RE.findAll(html)) {
            val url = HttpUtil.resolveUrl(pageUrl, m.groupValues[1])
            try {
                val parsed = java.net.URL(url)
                if (parsed.protocol == "https" && parsed.port == -1 &&
                    parsed.host.lowercase() == host && NUXT_PATH_RE.matches(parsed.path)
                ) {
                    urls.add(url)
                }
            } catch (e: Exception) {
                // 忽略无效脚本地址
            }
        }
        return urls.take(32)
    }
}
