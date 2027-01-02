package com.clearotttv.tv.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import com.clearotttv.tv.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/** 检查 GitHub Release 并下载当前版本对应的 APK，直连失败时依次尝试镜像 */
class AppUpdater(context: Context) {

    interface Listener {
        fun onUpdateState(state: State)
        fun onUpdateAvailable(info: UpdateInfo)
    }

    data class State(val busy: Boolean, val message: String, val progress: Int = -1)

    data class UpdateInfo(val tag: String, val version: String, val currentVersion: String)

    private val appContext = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    @Volatile
    private var busy = false
    private var pendingApk: File? = null
    private var waitingPermission = false
    private var availableRelease: ReleaseInfo? = null
    @Volatile
    private var downloadedTag: String? = null

    @Volatile
    var listener: Listener? = null

    @Volatile
    var currentState: State = State(false, "")
        private set

    fun checkForUpdate() {
        if (busy) return
        busy = true
        availableRelease = null
        publish(State(true, "正在检查更新..."))
        Thread {
            try {
                val release = fetchLatestRelease()
                if (!isNewerVersion(release.version, BuildConfig.VERSION_NAME)) {
                    busy = false
                    publish(State(false, "当前已是最新版本（v${BuildConfig.VERSION_NAME}）"))
                    return@Thread
                }
                availableRelease = release
                busy = false
                publish(State(false, "发现新版本 ${release.tag}，可点击“立即更新”或“先预下载后更新”"))
                handler.post {
                    listener?.onUpdateAvailable(
                        UpdateInfo(release.tag, release.version, BuildConfig.VERSION_NAME),
                    )
                }
            } catch (e: Exception) {
                busy = false
                publish(State(false, "检查更新失败：${e.message ?: e.javaClass.simpleName}"))
            }
        }.apply { isDaemon = true }.start()
    }

    /** 用户点击“立即更新”：已有预下载包则直接安装，否则下载并安装 */
    fun downloadAndInstallUpdate() {
        val release = availableRelease ?: run {
            publish(State(false, "没有可用的更新信息，请重新检查更新"))
            return
        }
        if (busy) return
        val file = apkFile()
        if (downloadedTag == release.tag && file.exists()) {
            publish(State(false, "使用已预下载的安装包，正在打开安装器..."))
            finishWithInstall(file)
            return
        }
        downloadRelease(release, installAfter = true)
    }

    /** 用户选择“先预下载后更新”：仅下载安装包，稍后点击“立即更新”直接安装 */
    fun downloadUpdateOnly() {
        val release = availableRelease ?: run {
            publish(State(false, "没有可用的更新信息，请重新检查更新"))
            return
        }
        if (busy) return
        downloadRelease(release, installAfter = false)
    }

    private fun downloadRelease(release: ReleaseInfo, installAfter: Boolean) {
        busy = true
        downloadedTag = null
        publish(State(true, "准备下载 ${release.tag}..."))
        Thread {
            try {
                val file = apkFile()
                if (file.exists()) file.delete()
                downloadWithFallback(release.asset, file) { progress, downloaded, total ->
                    val message = if (progress >= 0) {
                        "正在下载 ${release.tag}：$progress%"
                    } else if (total > 0) {
                        "正在下载 ${release.tag}：${downloaded / 1024}KB / ${total / 1024}KB"
                    } else {
                        "正在下载 ${release.tag}：${downloaded / 1024}KB"
                    }
                    publish(State(true, message, progress))
                }
                downloadedTag = release.tag
                if (installAfter) {
                    handler.post { finishWithInstall(file) }
                } else {
                    busy = false
                    publish(State(false, "已预下载 ${release.tag}，点击“立即更新”即可安装"))
                }
            } catch (e: Exception) {
                busy = false
                publish(State(false, "更新失败：${e.message ?: e.javaClass.simpleName}"))
            }
        }.apply { isDaemon = true }.start()
    }

    /** 从“安装未知应用”设置页返回后，若权限已授予则继续安装 */
    fun resumePendingInstall() {
        if (!waitingPermission) return
        val file = pendingApk ?: return
        if (Build.VERSION.SDK_INT >= 26 && !appContext.packageManager.canRequestPackageInstalls()) return
        waitingPermission = false
        pendingApk = null
        startInstall(file)
    }

    private fun finishWithInstall(file: File) {
        if (Build.VERSION.SDK_INT >= 26 && !appContext.packageManager.canRequestPackageInstalls()) {
            pendingApk = file
            waitingPermission = true
            busy = false
            publish(State(false, "请允许“安装未知应用”，返回后自动继续安装"))
            try {
                val intent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${appContext.packageName}"),
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                appContext.startActivity(intent)
            } catch (e: Exception) {
                pendingApk = null
                waitingPermission = false
                publish(State(false, "无法打开安装权限设置：${e.message ?: e.javaClass.simpleName}"))
            }
            return
        }
        busy = false
        startInstall(file)
    }

    private fun startInstall(file: File) {
        try {
            val uri = ApkFileProvider.uriFor(appContext, file)
            val intent = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            appContext.startActivity(intent)
            publish(State(false, "已打开系统安装器，请确认安装"))
        } catch (e: Exception) {
            publish(State(false, "无法打开安装器：${e.message ?: e.javaClass.simpleName}"))
        }
    }

    private fun apkFile(): File {
        val dir = File(appContext.filesDir, "update")
        if (!dir.exists()) dir.mkdirs()
        return File(dir, "clearotttv-update.apk")
    }

    private fun publish(state: State) {
        currentState = state
        handler.post { listener?.onUpdateState(state) }
    }

    private data class ReleaseAsset(val name: String, val url: String, val size: Long)

    private data class ReleaseInfo(val tag: String, val version: String, val asset: ReleaseAsset)

    private fun fetchLatestRelease(): ReleaseInfo {
        val apiUrl = "https://api.github.com/repos/gsls200808/clearotttv/releases/latest"
        val urls = listOf(
            apiUrl,
            "https://gh-proxy.com/$apiUrl",
            "https://katch.ggnb.top/$apiUrl",
        )
        var lastError: Exception? = null
        for (url in urls) {
            try {
                val json = getText(url)
                val obj = JSONObject(json)
                val tag = obj.optString("tag_name").trim()
                if (tag.isEmpty()) throw IOException("未找到最新版本信息")
                val version = tag.removePrefix("v")
                val assets = obj.optJSONArray("assets") ?: JSONArray()
                val asset = findAsset(assets, version, deviceAbi())
                    ?: throw IOException("未找到适配当前设备的安装包（${expectedAssetName(version, deviceAbi())}）")
                return ReleaseInfo(tag, version, asset)
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw IOException(lastError?.message ?: "无法连接更新服务器")
    }

    private fun findAsset(assets: JSONArray, version: String, abi: String): ReleaseAsset? {
        val expected = expectedAssetName(version, abi)
        val prefix = when (BuildConfig.EDITION) {
            "x5" -> "clearotttv-x5-"
            "lite" -> "clearotttv-lite-"
            "wasm3" -> "clearotttv-lite-wasm3-"
            else -> "clearotttv-$version-"
        }
        var fallback: ReleaseAsset? = null
        for (i in 0 until assets.length()) {
            val item = assets.optJSONObject(i) ?: continue
            val name = item.optString("name")
            val url = item.optString("browser_download_url")
            if (name.isEmpty() || url.isEmpty()) continue
            val asset = ReleaseAsset(name, url, item.optLong("size", 0L))
            if (name == expected) return asset
            if (fallback == null && name.startsWith(prefix) && name.endsWith("-$abi.apk")) {
                fallback = asset
            }
        }
        return fallback
    }

    private fun expectedAssetName(version: String, abi: String): String = when (BuildConfig.EDITION) {
        "x5" -> "clearotttv-x5-$version-$abi.apk"
        "lite" -> "clearotttv-lite-$version-$abi.apk"
        "wasm3" -> "clearotttv-lite-wasm3-$version-$abi.apk"
        else -> "clearotttv-$version-$abi.apk"
    }

    @Suppress("DEPRECATION")
    private fun deviceAbi(): String {
        val abis: List<String> = if (Build.VERSION.SDK_INT >= 21) {
            Build.SUPPORTED_ABIS.toList()
        } else {
            listOf(Build.CPU_ABI, Build.CPU_ABI2)
        }
        for (abi in abis) {
            when {
                abi == "arm64-v8a" -> return "arm64-v8a"
                abi.startsWith("armeabi") || abi.startsWith("armv7") -> return "armeabi-v7a"
                abi.startsWith("x86") -> return "x86"
            }
        }
        return "armeabi-v7a"
    }

    private fun isNewerVersion(latest: String, current: String): Boolean {
        val a = parseVersion(latest)
        val b = parseVersion(current)
        val size = maxOf(a.size, b.size)
        for (i in 0 until size) {
            val av = a.getOrElse(i) { 0 }
            val bv = b.getOrElse(i) { 0 }
            if (av != bv) return av > bv
        }
        return false
    }

    private fun parseVersion(value: String): List<Int> =
        value.trim().removePrefix("v").split('.', '-', '_').mapNotNull { it.toIntOrNull() }

    private fun getText(url: String): String {
        val conn = openFollowing(url, 8000, 12000, "application/vnd.github+json")
        try {
            return conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        } finally {
            conn.disconnect()
        }
    }

    private fun downloadWithFallback(
        asset: ReleaseAsset,
        target: File,
        onProgress: (Int, Long, Long) -> Unit,
    ) {
        val urls = listOf(
            "GitHub 直连" to asset.url,
            "gh-proxy.com 镜像" to "https://gh-proxy.com/${asset.url}",
            "katch.ggnb.top 镜像" to "https://katch.ggnb.top/${asset.url}",
        )
        var lastError: Exception? = null
        for ((index, entry) in urls.withIndex()) {
            val (label, url) = entry
            if (index > 0) {
                publish(State(true, "下载中断，正在尝试 $label..."))
            }
            val temp = File(target.parentFile, target.name + ".part")
            try {
                if (temp.exists()) temp.delete()
                val conn = openFollowing(url, 8000, 15000, "*/*")
                try {
                    val headerLength = conn.getHeaderField("Content-Length")?.trim()?.toLongOrNull() ?: -1L
                    val total = if (headerLength > 0) headerLength else asset.size
                    onProgress(0, 0, total)
                    conn.inputStream.use { input ->
                        FileOutputStream(temp).use { output ->
                            val buffer = ByteArray(64 * 1024)
                            var downloaded = 0L
                            var lastPercent = -1
                            while (true) {
                                val read = input.read(buffer)
                                if (read < 0) break
                                output.write(buffer, 0, read)
                                downloaded += read
                                val percent = if (total > 0) ((downloaded * 100) / total).toInt().coerceIn(0, 100) else -1
                                if (percent >= 0 && percent != lastPercent) {
                                    lastPercent = percent
                                    onProgress(percent, downloaded, total)
                                }
                            }
                            output.flush()
                            if (downloaded <= 0L) throw IOException("下载内容为空")
                            if (asset.size > 0 && downloaded != asset.size) {
                                throw IOException("下载不完整（$downloaded/${asset.size}）")
                            }
                            val head = ByteArray(2)
                            val got = FileInputStream(temp).use { it.read(head) }
                            if (got < 2 || head[0] != 'P'.code.toByte() || head[1] != 'K'.code.toByte()) {
                                throw IOException("下载内容不是有效 APK")
                            }
                        }
                    }
                } finally {
                    conn.disconnect()
                }
                if (target.exists()) target.delete()
                if (!temp.renameTo(target)) throw IOException("保存安装包失败")
                return
            } catch (e: Exception) {
                if (temp.exists()) temp.delete()
                lastError = e
            }
        }
        throw IOException("直连和 2 个镜像均下载失败：${lastError?.message ?: "未知错误"}")
    }

    private fun openFollowing(
        rawUrl: String,
        connectTimeout: Int,
        readTimeout: Int,
        accept: String,
    ): HttpURLConnection {
        var current = URL(rawUrl)
        repeat(6) {
            val conn = current.openConnection() as? HttpURLConnection
                ?: throw IOException("不支持的地址")
            if (conn is HttpsURLConnection) conn.sslSocketFactory = UpdateTrust.socketFactory
            conn.connectTimeout = connectTimeout
            conn.readTimeout = readTimeout
            conn.instanceFollowRedirects = false
            conn.requestMethod = "GET"
            conn.setRequestProperty("User-Agent", "clearotttv-updater/${BuildConfig.VERSION_NAME}")
            conn.setRequestProperty("Accept", accept)
            val code = try {
                conn.responseCode
            } catch (e: IOException) {
                conn.disconnect()
                throw e
            }
            if (code in 300..399) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (!location.isNullOrBlank()) {
                    current = URL(current, location)
                    return@repeat
                }
                throw IOException("HTTP $code")
            }
            if (code !in 200..299) {
                conn.disconnect()
                throw IOException("HTTP $code")
            }
            return conn
        }
        throw IOException("重定向次数过多")
    }
}
