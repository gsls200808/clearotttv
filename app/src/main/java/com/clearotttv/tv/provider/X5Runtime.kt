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
 */
object X5Runtime {
    private const val TAG = "X5Runtime"

    data class Status(
        val active: Boolean,
        val initialized: Boolean,
        val downloading: Boolean,
        val progress: Int,
        val version: Int,
        val installReady: Boolean,
        val message: String,
    )

    fun interface Listener {
        fun onStatus(status: Status)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<Listener>()

    @Volatile
    private var started = false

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
    var lastMessage: String = "X5 内核未初始化"
        private set

    fun addListener(listener: Listener) {
        listeners.add(listener)
        listener.onStatus(status())
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun status(): Status = Status(active, initialized, downloading, progress, version, installReady, lastMessage)

    /** 应用启动时调用；重复调用不会重复初始化。 */
    fun initialize(context: Context) {
        initializeInternal(context.applicationContext, force = false)
    }

    /** 诊断弹窗的“安装”按钮调用；会重新触发 TBS 下载/安装流程。 */
    fun install(context: Context) {
        initializeInternal(context.applicationContext, force = true)
    }

    private fun initializeInternal(appContext: Context, force: Boolean) {
        if (started && !force) {
            publish()
            return
        }
        started = true
        downloading = force && !active
        progress = 0
        installReady = false
        lastMessage = if (force && !active) "正在请求 X5 内核下载..." else "正在初始化 X5 内核..."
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
                    this@X5Runtime.downloading = true
                    this@X5Runtime.progress = progress
                    lastMessage = "下载 X5 内核：$progress%"
                    publish()
                }

                override fun onDownloadFinish(errCode: Int) {
                    downloading = false
                    when (errCode) {
                        100 -> {
                            lastMessage = "X5 内核下载完成，正在安装"
                            publish()
                        }
                        110, -110 -> {
                            lastMessage = "X5 内核未开始下载（$errCode）：请确认网络可访问腾讯 TBS 服务后重试"
                            publish()
                        }
                        -122 -> {
                            if (!resetTried && !active) {
                                resetTried = true
                                val resetOk = runCatching {
                                    QbSdk.reset(appContext)
                                    true
                                }.getOrDefault(false)
                                if (resetOk) {
                                    downloading = true
                                    progress = 0
                                    lastMessage = "X5 下载返回 -122，已重置 TBS 状态，正在重试下载..."
                                    publish()
                                    runCatching { TbsDownloader.startDownload(appContext, true) }
                                        .onFailure {
                                            Log.w(TAG, "startDownload after reset failed", it)
                                            runCatching { TbsDownloader.startDownload(appContext) }
                                        }
                                    return
                                }
                            }
                            lastMessage = "X5 内核下载未触发（-122）：TBS 冷却/已有任务/网络策略限制。请确认网络后重启应用再试，或稍后再试"
                            publish()
                        }
                        else -> {
                            lastMessage = "X5 内核下载失败（$errCode），请检查网络后重试"
                            publish()
                        }
                    }
                }

                override fun onInstallFinish(errCode: Int) {
                    downloading = false
                    installReady = errCode == 200
                    lastMessage = if (errCode == 200) {
                        val isX5 = runCatching { QbSdk.isX5Core() }.getOrDefault(false)
                        if (isX5) {
                            active = true
                            version = runCatching { QbSdk.getTbsVersion(appContext) }.getOrDefault(0)
                            JsRuntime.invalidate()
                            "X5 内核安装完成，版本 $version"
                        } else {
                            "X5 内核安装完成，重启应用后生效"
                        }
                    } else {
                        "X5 内核安装失败（$errCode）"
                    }
                    publish()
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
                    lastMessage = if (active) {
                        "X5 内核已启用，版本 $version"
                    } else {
                        val help = runCatching { QbSdk.getX5CoreLoadHelp(appContext) }
                            .getOrDefault("")
                            .orEmpty()
                            .replace(Regex("\\s+"), " ")
                            .take(160)
                        "X5 内核未就绪，当前使用系统 WebView" + if (help.isEmpty()) "" else "：$help"
                    }
                    if (active) {
                        installReady = true
                        JsRuntime.invalidate()
                    }
                    Log.i(TAG, lastMessage)
                    publish()
                }
            })

            // 用户手动点击安装时，主动触发一次下载；仅 initX5Environment 在部分机型/状态下会返回 -122。
            if (force && !active) {
                downloading = true
                progress = 0
                lastMessage = "正在请求 X5 内核下载..."
                publish()
                // reset/startDownload 在同一进程通常只允许触发一次；手动安装时优先清理旧状态再下载。
                if (!resetTried) {
                    resetTried = true
                    runCatching { QbSdk.reset(appContext) }
                        .onFailure { Log.w(TAG, "QbSdk.reset failed", it) }
                }
                runCatching { TbsDownloader.startDownload(appContext, true) }
                    .onFailure { Log.w(TAG, "startDownload failed", it) }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "init failed", e)
            initialized = true
            active = false
            installReady = false
            lastMessage = "X5 内核初始化失败：${e.message ?: e.javaClass.simpleName}"
            publish()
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
