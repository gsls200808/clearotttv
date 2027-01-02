package com.clearotttv.tv.provider

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.clearotttv.tv.BuildConfig
import com.tencent.smtt.export.external.TbsCoreSettings
import com.tencent.smtt.sdk.QbSdk
import com.tencent.smtt.sdk.TbsDownloader
import com.tencent.smtt.sdk.TbsListener
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 腾讯 TBS/X5 内核初始化与安装状态。
 *
 * clearOTTTV 的 JS/WASM 运行时优先使用 X5 WebView；X5 未就绪时回退系统 WebView。
 * 这里只负责内核下载/安装和状态分发，具体 WebView 切换在 [JsRuntime] 中完成。
 *
 * TBS 限制：每个进程最多只能发起一次内核下载（重复调用 startDownload 会回调 127），
 * QbSdk.reset 每个进程也最多调用一次。因此 initX5Environment 只调用一次，
 * 手动安装只在当前进程尚未发起过下载时才会触发。
 *
 * standardX5 安装包内置离线内核（assets 中以 jniLibs 形式按 ABI 分发），
 * 用于 Android 5.x 等 TBS 已停止在线下发内核的设备。
 */
object X5Runtime {
    private const val TAG = "X5Runtime"

    // TbsCommonCode
    private const val DOWNLOAD_SUCCESS = 100
    private const val NETWORK_UNAVAILABLE = 101
    private const val STARTDOWNLOAD_OUT_OF_MAXTIME = 127
    private const val DOWNLOAD_CANCEL_REQUESTING = 133
    private const val DOWNLOAD_NO_NEED_REQUEST = -122
    private const val DOWNLOAD_URL_EMPTY = -124
    private const val DOWNLOAD_FLOW_CANCEL = -134
    private const val INSTALL_SUCCESS = 200
    private const val INSTALL_FOR_PREINIT_CALLBACK = 243
    private const val INSTALL_ALREADY_LOCAL = -502

    // 兼容 Android 5.x 的离线内核版本（较新内核仅含 DT_GNU_HASH，Android 5.x linker 无法加载）
    private const val OFFLINE_CORE_VERSION_ARM64 = 45735
    private const val OFFLINE_CORE_VERSION_ARM = 45714
    private const val OFFLINE_CORE_FILE = "libx5core.so"
    private const val PREFS_NAME = "x5_runtime"
    private const val KEY_OFFLINE_INSTALLED = "offline_installed_version"

    data class Status(
        val active: Boolean,
        val initialized: Boolean,
        val downloading: Boolean,
        val installing: Boolean,
        val progress: Int,
        val version: Int,
        val installReady: Boolean,
        val needsRestart: Boolean,
        val message: String,
    )

    fun interface Listener {
        fun onStatus(status: Status)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<Listener>()

    @Volatile
    private var started = false

    /** initX5Environment 已调用，但尚未收到下载/失败回调。 */
    @Volatile
    private var requestPending = false

    /** 当前进程已经发起过 TBS 下载（TBS 每个进程只允许一次）。 */
    @Volatile
    private var downloadRequested = false

    @Volatile
    private var resetTried = false

    @Volatile
    private var offlineInstalling = false

    @Volatile
    private var x5InitStarted = false

    @Volatile
    var active: Boolean = false
        private set

    @Volatile
    var initialized: Boolean = false
        private set

    @Volatile
    var downloading: Boolean = false
        private set

    @Volatile
    var installing: Boolean = false
        private set

    @Volatile
    var progress: Int = 0
        private set

    @Volatile
    var version: Int = 0
        private set

    @Volatile
    var installReady: Boolean = false
        private set

    @Volatile
    var needsRestart: Boolean = false
        private set

    @Volatile
    var lastMessage: String = "X5 内核未初始化"
        private set

    fun addListener(listener: Listener) {
        listeners.add(listener)
        listener.onStatus(status())
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun status(): Status = Status(
        active, initialized, downloading, installing, progress, version, installReady, needsRestart, lastMessage,
    )

    /** 应用启动时调用；重复调用不会重复初始化。 */
    /**
     * 离线内核是否已安装完成（纯文件/SP 检查，不触发任何 TBS 初始化）。
     * 非离线包恒为 true。用于首装门闩：未安装时先走轻量进度页，
     * 让 copy+解压+dex2oat+预热全部在门闩阶段消化，避开主界面初始化与 TBS 首装叠加。
     */
    fun isOfflineKernelInstalled(context: Context): Boolean {
        if (!BuildConfig.X5_OFFLINE) return true
        val ctx = context.applicationContext
        val coreVersion = offlineCoreVersion(ctx)
        return coreVersion != 0 && (
            installedCoreVersion(ctx) == coreVersion || offlineInstalledRecord(ctx) == coreVersion
        )
    }

    fun initialize(context: Context) {
        initializeInternal(context.applicationContext)
    }

    /** 诊断弹窗的“安装”按钮调用；不会重复触发 TBS 下载。 */
    fun install(context: Context) {
        handleInstall(context.applicationContext)
    }

    private fun installedCoreVersion(appContext: Context): Int =
        runCatching { QbSdk.getTbsVersion(appContext) }.getOrDefault(0)

    private fun offlineKernelFile(appContext: Context): File? {
        val dir = appContext.applicationInfo.nativeLibraryDir ?: return null
        val file = File(dir, OFFLINE_CORE_FILE)
        return if (file.isFile && file.length() > 1024 * 1024) file else null
    }

    private fun offlineCoreVersion(appContext: Context): Int {
        // nativeLibraryDir 即本应用实际安装的 ABI 目录（lib/arm64 或 lib/arm），minSdk 18 也可用
        val dir = appContext.applicationInfo.nativeLibraryDir.orEmpty()
        return if (dir.contains("arm64") || dir.contains("aarch64")) {
            OFFLINE_CORE_VERSION_ARM64
        } else {
            OFFLINE_CORE_VERSION_ARM
        }
    }

    private fun offlineInstalledRecord(appContext: Context): Int =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_OFFLINE_INSTALLED, 0)

    private fun recordOfflineInstalled(appContext: Context) {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_OFFLINE_INSTALLED, offlineCoreVersion(appContext))
            .apply()
    }

    /** 离线内核版本切换（包括降级）时清理 TBS 旧内核与状态，避免 TBS 拒绝覆盖或继续加载旧内核。 */
    private fun resetTbsStorageIfVersionChanged(appContext: Context) {
        val coreVersion = offlineCoreVersion(appContext)
        val installed = installedCoreVersion(appContext)
        val recorded = offlineInstalledRecord(appContext)
        if ((installed != 0 && installed != coreVersion) ||
            (recorded != 0 && recorded != coreVersion)
        ) {
            Log.i(TAG, "offline core changed: installed=$installed recorded=$recorded target=$coreVersion, reset TBS storage")
            runCatching {
                QbSdk.getTbsFolderDir(appContext)?.takeIf { it.exists() }?.deleteRecursively()
            }.onFailure { Log.w(TAG, "reset tbs folder failed", it) }
            runCatching {
                val prefsDir = File(appContext.applicationInfo.dataDir, "shared_prefs")
                prefsDir.listFiles()?.forEach { file ->
                    if (file.name.contains("tbs", ignoreCase = true)) file.delete()
                }
                appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .remove(KEY_OFFLINE_INSTALLED)
                    .commit()
            }.onFailure { Log.w(TAG, "reset tbs prefs failed", it) }
        }
    }

    private fun initializeInternal(appContext: Context) {
        if (started) {
            publish()
            return
        }
        started = true
        requestPending = true
        downloading = false
        installing = false
        progress = 0
        installReady = false
        needsRestart = false
        lastMessage = "正在初始化 X5 内核..."
        publish()

        try {
            if (BuildConfig.X5_OFFLINE) {
                resetTbsStorageIfVersionChanged(appContext)
            }
            // 电视通常是网线连接，不能按“仅 WiFi 下载”的默认策略处理。
            QbSdk.setDownloadWithoutWifi(true)
            if (!BuildConfig.X5_OFFLINE) {
                // 低于 202112 的内核版本仍可能缺少 WebAssembly/现代 JS 支持；离线包为了兼容 Android 5.x 使用旧内核。
                QbSdk.setCoreMinVersion(QbSdk.CORE_VER_ENABLE_202112)
            }
            val settings = HashMap<String, Any>()
            settings[TbsCoreSettings.TBS_SETTINGS_USE_PRIVATE_CLASSLOADER] = true
            settings[TbsCoreSettings.TBS_SETTINGS_USE_SPEEDY_CLASSLOADER] = true
            settings[TbsCoreSettings.TBS_SETTINGS_USE_DEXLOADER_SERVICE] = true
            QbSdk.initTbsSettings(settings)

            QbSdk.setTbsListener(object : TbsListener {
                override fun onDownloadProgress(progress: Int) {
                    requestPending = false
                    downloadRequested = true
                    downloading = true
                    this@X5Runtime.progress = progress
                    needsRestart = false
                    lastMessage = "下载 X5 内核：$progress%"
                    publish()
                }

                override fun onDownloadFinish(errCode: Int) {
                    if (active) return
                    if (BuildConfig.X5_OFFLINE &&
                        errCode != DOWNLOAD_SUCCESS &&
                        installedCoreVersion(appContext) == offlineCoreVersion(appContext)
                    ) {
                        // 离线包已装好本地内核，忽略 TBS 在线更新检查的失败回调
                        return
                    }
                    when (errCode) {
                        DOWNLOAD_SUCCESS -> {
                            requestPending = false
                            downloading = false
                            downloadRequested = true
                            lastMessage = "X5 内核下载完成，正在安装"
                            publish()
                        }
                        DOWNLOAD_CANCEL_REQUESTING -> {
                            requestPending = false
                            downloading = true
                            lastMessage = "X5 内核正在下载中，请等待当前下载完成"
                            publish()
                        }
                        DOWNLOAD_NO_NEED_REQUEST -> {
                            requestPending = false
                            if (!downloadRequested && !resetTried && !active) {
                                retryAfterNoRequest(appContext)
                            } else {
                                downloading = false
                                needsRestart = true
                                lastMessage = "X5 内核未发起下载（-122）：TBS 冷却/流控限制，请完全退出应用后重新打开再试，或稍后再试"
                                publish()
                            }
                        }
                        STARTDOWNLOAD_OUT_OF_MAXTIME -> {
                            requestPending = false
                            downloading = false
                            downloadRequested = true
                            needsRestart = true
                            lastMessage = "X5 内核本次运行已发起过下载（127）：TBS 限制每个进程只能下载一次，请完全退出应用后重新打开再试"
                            publish()
                        }
                        DOWNLOAD_URL_EMPTY -> {
                            requestPending = false
                            downloading = false
                            downloadRequested = true
                            if (BuildConfig.X5_OFFLINE) {
                                needsRestart = true
                                lastMessage = "X5 内核加载失败（-124）：本地内核已安装，请重启应用后重试"
                            } else {
                                needsRestart = false
                                lastMessage = if (Build.VERSION.SDK_INT < 23) {
                                    "X5 内核下载失败（-124）：TBS 已停止向 Android 5.x 下发在线内核，请下载带 X5 的安装包（文件名含 -x5-）"
                                } else {
                                    "X5 内核下载失败（-124）：TBS 服务端未返回下载地址，请稍后重试"
                                }
                            }
                            publish()
                        }
                        110, -110 -> {
                            requestPending = false
                            downloading = false
                            downloadRequested = true
                            needsRestart = true
                            lastMessage = "X5 内核未开始下载（$errCode）：请确认网络可访问腾讯 TBS 服务，重启应用后再试"
                            publish()
                        }
                        NETWORK_UNAVAILABLE -> {
                            requestPending = false
                            downloading = false
                            downloadRequested = true
                            needsRestart = true
                            lastMessage = "X5 内核下载失败（101）：网络不可用，请检查网络后重启应用重试"
                            publish()
                        }
                        DOWNLOAD_FLOW_CANCEL -> {
                            requestPending = false
                            downloading = false
                            downloadRequested = true
                            needsRestart = true
                            lastMessage = "X5 内核下载取消（-134）：当前带宽受限，请稍后重启应用重试"
                            publish()
                        }
                        else -> {
                            requestPending = false
                            downloading = false
                            downloadRequested = true
                            needsRestart = true
                            lastMessage = "X5 内核下载失败（$errCode），请检查网络后重启应用重试"
                            publish()
                        }
                    }
                }

                override fun onInstallFinish(errCode: Int) {
                    // 243 是预加载中间态，非异常，忽略。
                    if (errCode == INSTALL_FOR_PREINIT_CALLBACK) return
                    installing = false
                    initialized = true
                    val wasOffline = offlineInstalling
                    offlineInstalling = false
                    when (errCode) {
                        INSTALL_SUCCESS -> {
                            downloading = false
                            installReady = true
                            if (wasOffline) {
                                recordOfflineInstalled(appContext)
                                runCatching {
                                    File(appContext.filesDir, "tbs_core_${offlineCoreVersion(appContext)}.tbs.apk").delete()
                                }
                            }
                            val isX5 = runCatching { QbSdk.isX5Core() }.getOrDefault(false)
                            if (isX5) {
                                active = true
                                needsRestart = false
                                version = installedCoreVersion(appContext)
                                JsRuntime.invalidate()
                                lastMessage = if (wasOffline) {
                                    "离线 X5 内核安装完成，版本 $version"
                                } else {
                                    "X5 内核安装完成，版本 $version"
                                }
                                publish()
                            } else if (wasOffline) {
                                needsRestart = false
                                lastMessage = "离线 X5 内核安装完成，正在激活..."
                                publish()
                                mainHandler.post { startX5Init(appContext) }
                            } else {
                                needsRestart = true
                                lastMessage = "X5 内核安装完成，重启应用后生效"
                                publish()
                            }
                        }
                        INSTALL_ALREADY_LOCAL -> {
                            installReady = true
                            if (wasOffline) {
                                recordOfflineInstalled(appContext)
                                needsRestart = false
                                lastMessage = "离线 X5 内核已就绪，正在激活..."
                                publish()
                                mainHandler.post { startX5Init(appContext) }
                            } else {
                                needsRestart = true
                                lastMessage = "X5 内核已安装，重启应用后生效"
                                publish()
                            }
                        }
                        else -> {
                            downloading = false
                            if (wasOffline) {
                                needsRestart = false
                                lastMessage = "离线 X5 内核安装失败（$errCode），请重试或更换安装包"
                            } else {
                                needsRestart = true
                                lastMessage = "X5 内核安装失败（$errCode），请完全退出应用后重新打开再试"
                            }
                            publish()
                        }
                    }
                }
            })

            if (BuildConfig.X5_OFFLINE) {
                val coreVersion = offlineCoreVersion(appContext)
                val installed = installedCoreVersion(appContext)
                val recorded = offlineInstalledRecord(appContext)
                if (installed != coreVersion && recorded != coreVersion) {
                    val kernel = offlineKernelFile(appContext)
                    if (kernel != null) {
                        installOfflineCore(appContext, kernel)
                        startActivePolling(appContext)
                        return
                    }
                    requestPending = false
                    initialized = true
                    active = false
                    installReady = false
                    needsRestart = false
                    lastMessage = "当前 X5 安装包不包含适配本机 CPU 的离线内核（仅支持 arm64-v8a / armeabi-v7a）"
                    publish()
                    return
                }
                // 本地已有离线内核或已交给 TBS 安装，禁止再触发在线下载
                requestPending = false
                downloadRequested = true
                lastMessage = if (installed == coreVersion) {
                    "正在加载本地 X5 内核..."
                } else {
                    "正在激活本地 X5 内核..."
                }
                publish()
            }

            startX5Init(appContext)
            startActivePolling(appContext)
        } catch (e: Throwable) {
            Log.w(TAG, "init failed", e)
            requestPending = false
            downloading = false
            installing = false
            offlineInstalling = false
            initialized = true
            active = false
            installReady = false
            needsRestart = false
            lastMessage = "X5 内核初始化失败：${e.message ?: e.javaClass.simpleName}"
            publish()
        }
    }

    private fun startX5Init(appContext: Context) {
        if (x5InitStarted) return
        x5InitStarted = true
        QbSdk.initX5Environment(appContext, object : QbSdk.PreInitCallback {
            override fun onCoreInitFinished() {
                Log.i(TAG, "onCoreInitFinished")
            }

            override fun onViewInitFinished(isX5Core: Boolean) {
                initialized = true
                active = isX5Core || runCatching { QbSdk.isX5Core() }.getOrDefault(false)
                version = if (active) {
                    installedCoreVersion(appContext)
                } else {
                    0
                }
                if (active) {
                    installReady = true
                    needsRestart = false
                    downloading = false
                    installing = false
                    requestPending = false
                    lastMessage = "X5 内核已启用，版本 $version"
                    JsRuntime.invalidate()
                } else if (!downloading && !installing && !needsRestart && !requestPending &&
                    (!downloadRequested || BuildConfig.X5_OFFLINE)
                ) {
                    val help = runCatching { QbSdk.getX5CoreLoadHelp(appContext) }
                        .getOrDefault("")
                        .orEmpty()
                        .replace(Regex("\\s+"), " ")
                        .take(160)
                    lastMessage = "X5 内核未就绪，当前使用系统 WebView" +
                        if (help.isEmpty()) "" else "：$help"
                }
                Log.i(TAG, lastMessage)
                publish()
            }
        })
    }

    /** 轮询 isX5Core 兜底激活：不依赖 onViewInitFinished/onCoreInitFinished 回调（实测部分设备不回调）。 */
    @Volatile
    private var polling = false

    private fun startActivePolling(appContext: Context) {
        if (polling) return
        polling = true
        mainHandler.post { pollX5Active(appContext, 0) }
    }

    private fun pollX5Active(appContext: Context, attempt: Int) {
        if (active || attempt >= 180) {
            polling = false
            return
        }
        val isX5 = runCatching { QbSdk.isX5Core() }.getOrDefault(false)
        if (isX5) {
            // isX5Core=true 时 TBS 仍在内部预热 WebView，此时创建 X5 WebView 会与预热竞争
            // 卡死主线程（实测双 init timeout + 66s 慢投递）；延迟 2 秒复查稳定后再激活
            mainHandler.postDelayed({ confirmX5Active(appContext) }, 2000)
        } else {
            mainHandler.postDelayed({ pollX5Active(appContext, attempt + 1) }, 1000)
        }
    }

    private fun confirmX5Active(appContext: Context) {
        if (active) {
            polling = false
            return
        }
        val still = runCatching { QbSdk.isX5Core() }.getOrDefault(false)
        if (still) {
            active = true
            initialized = true
            version = installedCoreVersion(appContext)
            installReady = true
            needsRestart = false
            downloading = false
            installing = false
            requestPending = false
            lastMessage = "X5 内核已启用，版本 $version"
            JsRuntime.invalidate()
            Log.i(TAG, lastMessage)
            publish()
            polling = false
        } else {
            mainHandler.postDelayed({ pollX5Active(appContext, 0) }, 1000)
        }
    }

    private fun installOfflineCore(appContext: Context, kernel: File) {
        offlineInstalling = true
        installing = true
        downloading = false
        requestPending = false
        progress = 0
        installReady = false
        needsRestart = false
        lastMessage = "正在准备离线 X5 内核（${kernel.length() / 1024 / 1024}MB）..."
        publish()
        val coreVersion = offlineCoreVersion(appContext)
        // TBS 会按 APK 解析内核文件，复制到私有目录并保留 .apk 后缀最稳妥
        Thread({
            try {
                val target = File(appContext.filesDir, "tbs_core_$coreVersion.tbs.apk")
                if (!target.isFile || target.length() != kernel.length()) {
                    kernel.inputStream().use { input ->
                        target.outputStream().use { output -> input.copyTo(output) }
                    }
                }
                mainHandler.post {
                    if (!offlineInstalling) return@post
                    lastMessage = "正在安装离线 X5 内核..."
                    publish()
                    runCatching {
                        QbSdk.installLocalTbsCore(appContext, coreVersion, target.absolutePath)
                    }.onFailure {
                        Log.w(TAG, "installLocalTbsCore failed", it)
                        offlineInstalling = false
                        installing = false
                        initialized = true
                        needsRestart = false
                        lastMessage = "离线 X5 内核安装启动失败：${it.message ?: it.javaClass.simpleName}"
                        publish()
                    }
                }
            } catch (e: Throwable) {
                Log.w(TAG, "copy offline kernel failed", e)
                mainHandler.post {
                    offlineInstalling = false
                    installing = false
                    initialized = true
                    needsRestart = false
                    lastMessage = "离线 X5 内核准备失败：${e.message ?: e.javaClass.simpleName}"
                    publish()
                }
            }
        }, "x5-kernel-prepare").start()
    }

    private fun handleInstall(appContext: Context) {
        if (!started) {
            initializeInternal(appContext)
            return
        }
        when {
            active -> {
                lastMessage = "X5 内核已启用，版本 $version"
                needsRestart = false
                publish()
            }
            installReady -> {
                lastMessage = if (BuildConfig.X5_OFFLINE) {
                    "离线 X5 内核安装完成，重启应用后生效"
                } else {
                    "X5 内核安装完成，重启应用后生效"
                }
                needsRestart = true
                publish()
            }
            installing -> publish()
            BuildConfig.X5_OFFLINE -> {
                val coreVersion = offlineCoreVersion(appContext)
                if (installedCoreVersion(appContext) == coreVersion ||
                    offlineInstalledRecord(appContext) == coreVersion
                ) {
                    installReady = true
                    needsRestart = true
                    lastMessage = "本地 X5 内核已安装，请重启应用后生效"
                    publish()
                } else {
                    val kernel = offlineKernelFile(appContext)
                    if (kernel != null) {
                        installOfflineCore(appContext, kernel)
                    } else {
                        initialized = true
                        lastMessage = "当前 X5 安装包不包含适配本机 CPU 的离线内核（仅支持 arm64-v8a / armeabi-v7a）"
                        publish()
                    }
                }
            }
            downloading -> publish()
            requestPending -> {
                lastMessage = "正在请求 X5 内核下载，请稍候..."
                publish()
            }
            downloadRequested -> {
                needsRestart = true
                lastMessage = "本次运行已发起过 X5 内核下载（TBS 限制每个进程只能下载一次），请完全退出应用后重新打开再试"
                publish()
            }
            else -> startManualDownload(appContext)
        }
    }

    /** 当前进程还没真正发起过下载（例如 initX5Environment 直接返回 -122）时，重置并强制下载一次。 */
    private fun startManualDownload(appContext: Context) {
        downloadRequested = true
        downloading = true
        progress = 0
        needsRestart = false
        lastMessage = "正在请求 X5 内核下载..."
        publish()
        if (!resetTried) {
            resetTried = true
            runCatching { QbSdk.reset(appContext) }
                .onFailure { Log.w(TAG, "QbSdk.reset failed", it) }
        }
        runCatching { TbsDownloader.startDownload(appContext, true) }
            .onFailure {
                Log.w(TAG, "startDownload failed", it)
                downloading = false
                needsRestart = true
                lastMessage = "无法发起 X5 内核下载：${it.message ?: it.javaClass.simpleName}"
                publish()
            }
    }

    private fun retryAfterNoRequest(appContext: Context) {
        resetTried = true
        downloadRequested = true
        downloading = true
        progress = 0
        needsRestart = false
        lastMessage = "X5 下载返回 -122，已重置 TBS 状态，正在重试下载..."
        publish()
        // 避开 TBS 回调栈，异步重置后再发起一次下载。
        mainHandler.post {
            runCatching { QbSdk.reset(appContext) }
                .onFailure { Log.w(TAG, "QbSdk.reset failed", it) }
            runCatching { TbsDownloader.startDownload(appContext, true) }
                .onFailure {
                    Log.w(TAG, "startDownload after reset failed", it)
                    downloading = false
                    needsRestart = true
                    lastMessage = "无法发起 X5 内核下载：${it.message ?: it.javaClass.simpleName}"
                    publish()
                }
        }
    }

    private fun publish() {
        val snapshot = status()
        mainHandler.post {
            listeners.forEach { listener ->
                try {
                    listener.onStatus(snapshot)
                } catch (e: Exception) {
                    Log.w(TAG, "listener failed", e)
                }
            }
        }
    }
}
