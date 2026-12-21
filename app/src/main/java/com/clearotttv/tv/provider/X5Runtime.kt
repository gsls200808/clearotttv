package com.clearotttv.tv.provider

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.tencent.smtt.export.external.TbsCoreSettings
import com.tencent.smtt.sdk.QbSdk
import com.tencent.smtt.sdk.TbsDownloader
import com.tencent.smtt.sdk.TbsListener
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
 */
object X5Runtime {
    private const val TAG = "X5Runtime"

    // TbsCommonCode
    private const val DOWNLOAD_SUCCESS = 100
    private const val NETWORK_UNAVAILABLE = 101
    private const val STARTDOWNLOAD_OUT_OF_MAXTIME = 127
    private const val DOWNLOAD_CANCEL_REQUESTING = 133
    private const val DOWNLOAD_NO_NEED_REQUEST = -122
    private const val DOWNLOAD_FLOW_CANCEL = -134
    private const val INSTALL_SUCCESS = 200
    private const val INSTALL_FOR_PREINIT_CALLBACK = 243

    data class Status(
        val active: Boolean,
        val initialized: Boolean,
        val downloading: Boolean,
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
    var active: Boolean = false
        private set

    @Volatile
    var initialized: Boolean = false
        private set

    @Volatile
    var downloading: Boolean = false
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
        active, initialized, downloading, progress, version, installReady, needsRestart, lastMessage,
    )

    /** 应用启动时调用；重复调用不会重复初始化。 */
    fun initialize(context: Context) {
        initializeInternal(context.applicationContext)
    }

    /** 诊断弹窗的“安装”按钮调用；不会重复触发 TBS 下载。 */
    fun install(context: Context) {
        handleInstall(context.applicationContext)
    }

    private fun initializeInternal(appContext: Context) {
        if (started) {
            publish()
            return
        }
        started = true
        requestPending = true
        downloading = false
        progress = 0
        installReady = false
        needsRestart = false
        lastMessage = "正在初始化 X5 内核..."
        publish()

        try {
            // 电视通常是网线连接，不能按“仅 WiFi 下载”的默认策略处理。
            QbSdk.setDownloadWithoutWifi(true)
            // 低于 202112 的内核版本仍可能缺少 WebAssembly/现代 JS 支持。
            QbSdk.setCoreMinVersion(QbSdk.CORE_VER_ENABLE_202112)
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
                    when (errCode) {
                        INSTALL_SUCCESS -> {
                            downloading = false
                            installReady = true
                            val isX5 = runCatching { QbSdk.isX5Core() }.getOrDefault(false)
                            if (isX5) {
                                active = true
                                needsRestart = false
                                version = runCatching { QbSdk.getTbsVersion(appContext) }.getOrDefault(0)
                                JsRuntime.invalidate()
                                lastMessage = "X5 内核安装完成，版本 $version"
                            } else {
                                needsRestart = true
                                lastMessage = "X5 内核安装完成，重启应用后生效"
                            }
                            publish()
                        }
                        else -> {
                            downloading = false
                            needsRestart = true
                            lastMessage = "X5 内核安装失败（$errCode），请完全退出应用后重新打开再试"
                            publish()
                        }
                    }
                }
            })

            QbSdk.initX5Environment(appContext, object : QbSdk.PreInitCallback {
                override fun onCoreInitFinished() {
                    Log.i(TAG, "onCoreInitFinished")
                }

                override fun onViewInitFinished(isX5Core: Boolean) {
                    initialized = true
                    active = isX5Core || runCatching { QbSdk.isX5Core() }.getOrDefault(false)
                    version = if (active) {
                        runCatching { QbSdk.getTbsVersion(appContext) }.getOrDefault(0)
                    } else {
                        0
                    }
                    if (active) {
                        installReady = true
                        needsRestart = false
                        downloading = false
                        requestPending = false
                        lastMessage = "X5 内核已启用，版本 $version"
                        JsRuntime.invalidate()
                    } else if (!downloading && !downloadRequested && !needsRestart && !requestPending) {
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
        } catch (e: Throwable) {
            Log.w(TAG, "init failed", e)
            requestPending = false
            initialized = true
            active = false
            installReady = false
            needsRestart = false
            lastMessage = "X5 内核初始化失败：${e.message ?: e.javaClass.simpleName}"
            publish()
        }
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
                lastMessage = "X5 内核安装完成，重启应用后生效"
                needsRestart = true
                publish()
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
