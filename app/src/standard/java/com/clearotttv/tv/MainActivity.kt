package com.clearotttv.tv

import android.annotation.SuppressLint
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.clearotttv.tv.api.ApiForegroundService
import com.clearotttv.tv.playback.PlaybackRecovery
import com.clearotttv.tv.provider.ChannelCatalog
import com.clearotttv.tv.provider.CredentialStore
import com.clearotttv.tv.provider.JsRuntime
import com.clearotttv.tv.provider.X5Runtime
import com.clearotttv.tv.ui.ChannelOverlayView
import com.clearotttv.tv.ui.RadioSpectrumView
import com.clearotttv.tv.ui.RemoteKeyDispatcher
import com.clearotttv.tv.ui.SystemMenuView
import java.net.URLEncoder
import kotlin.math.abs

/**
 * 路线 B 第二层：播放器只播 127.0.0.1 本地清流地址，
 * 鉴权、去重、序列号修正、分片代理全部由内置 HTTP 服务透明处理
 */
class MainActivity : AppCompatActivity() {

    private lateinit var player: ExoPlayer
    private lateinit var root: FrameLayout
    private lateinit var overlay: ChannelOverlayView
    private lateinit var remoteKeys: RemoteKeyDispatcher
    private lateinit var channelBanner: TextView
    private lateinit var systemMenu: SystemMenuView
    private lateinit var spectrum: RadioSpectrumView
    private lateinit var recovery: PlaybackRecovery
    private var currentChannel: ChannelCatalog.MergedChannel? = null
    private var currentSourceIndex = 0
    private val bannerHandler = Handler(Looper.getMainLooper())
    private val hideBanner = Runnable { channelBanner.visibility = View.GONE }
    private var exitDialog: AlertDialog? = null
    /** 首装进度页模式：kernelGate=true 期间 player/systemMenu/recovery 等未初始化，生命周期需跳过 */
    private var kernelGate = false
    private var downInOverlay = false
    private var downInSystemMenu = false
    private var downInMenuZone = false
    private var overlayVisibleAtDown = false
    private var downX = 0f
    private var downY = 0f
    private var touchMoved = false
    private var pausedByBackground = false

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // B 方案首装门闩：X5 离线内核未安装时先走轻量进度页，安装+预热在本阶段消化
        // （TBS 首装预热实测卡主线程 ~28 秒，与主界面初始化叠加会触发 ANR 闪退）。
        // 装完（或激活/失败/超时兜底）后重启 Activity 走正常路径。
        if (BuildConfig.X5_OFFLINE && !X5Runtime.isOfflineKernelInstalled(this)) {
            kernelGate = true
            showKernelGate()
            return
        }
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        CredentialStore.init(applicationContext)
        // 提前初始化 JS/X5 运行时：不等 Service onCreate 排队（实测晚约5.5秒），内核安装链尽早启动
        JsRuntime.attach(applicationContext)
        ApiForegroundService.start(this)

        recovery = PlaybackRecovery(
            handler = bannerHandler,
            retrySameSource = { retryCurrentSource() },
            switchToNextSource = { switchToNextSourceForTimeout() },
            onReconnectAttempt = { attempt ->
                Toast.makeText(this, "播放中断，正在重连（$attempt/${PlaybackRecovery.MAX_RECONNECT_ATTEMPTS}）", Toast.LENGTH_SHORT).show()
            },
            onNoMoreSources = {
                Toast.makeText(this, "当前已是最后一个来源，不再换源", Toast.LENGTH_SHORT).show()
            },
        )
        player = ExoPlayer.Builder(this).build()
        player.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                    player.seekToDefaultPosition()
                    player.prepare()
                    player.playWhenReady = true
                    return
                }
                recovery.onPlaybackError()
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_BUFFERING -> recovery.onBufferingStarted()
                    Player.STATE_READY -> recovery.onPlayable()
                }
                updateSpectrum()
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                updateSpectrum()
            }
        })
        val playerView = findViewById<PlayerView>(R.id.player_view)
        playerView.player = player
        playerView.useController = false

        root = findViewById(R.id.root)
        spectrum = RadioSpectrumView(this)
        root.addView(spectrum, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT,
        ))
        overlay = ChannelOverlayView(this)
        root.addView(overlay, FrameLayout.LayoutParams(dp(400), FrameLayout.LayoutParams.MATCH_PARENT, Gravity.START))
        channelBanner = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 17f
            setBackgroundColor(0xCC000000.toInt())
            setPadding(dp(16), dp(8), dp(16), dp(8))
            visibility = View.GONE
        }
        root.addView(channelBanner, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM,
        ))
        systemMenu = SystemMenuView(this).apply {
            onClose = { hideSystemMenu() }
            mediaInfoProvider = { currentMediaInfo() }
            modeLabelProvider = { this@MainActivity.overlay.modeLabel() }
            onSwitchMode = { switchChannelMode() }
            onProviderChanged = { this@MainActivity.overlay.reloadIfNeeded() }
            visibility = View.GONE
        }
        root.addView(systemMenu, FrameLayout.LayoutParams(
            dp(320),
            FrameLayout.LayoutParams.MATCH_PARENT,
            Gravity.END,
        ))
        overlay.onPlay = { channel, sourceIndex ->
            currentChannel = channel
            currentSourceIndex = sourceIndex
            spectrum.setActive(false)
            spectrum.setBackdrop(channel.isRadio)
            playEntry(channel.sources[sourceIndex])
            showChannelBanner(overlay.channelNumber(channel), channel.name, channel.sources[sourceIndex].providerGroup)
        }
        overlay.onItemClicked = { hideOverlay() }
        remoteKeys = RemoteKeyDispatcher(
            overlay = overlay,
            onSourceSwitch = { delta -> changeSource(delta) },
            onToggleMenu = { toggleMenu() },
            onHideMenu = { hideOverlay() },
            onToggleSystemMenu = { toggleSystemMenu() },
            onExit = { confirmExit() },
        )

        overlay.start()
        hideOverlay()
    }

    override fun onPause() {
        super.onPause()
        pausedByBackground = currentChannel != null && player.playWhenReady
        if (pausedByBackground) player.playWhenReady = false
    }

    override fun onResume() {
        super.onResume()
        if (kernelGate) return
        systemMenu.onResume()
        if (pausedByBackground) {
            pausedByBackground = false
            player.playWhenReady = true
        } else if (currentChannel != null) {
            val entry = currentChannel?.sources?.getOrNull(currentSourceIndex)
            if (entry != null) {
                if (player.playbackState == Player.STATE_IDLE || player.playbackState == Player.STATE_ENDED) {
                    loadEntry(entry)
                } else if (!player.playWhenReady) {
                    player.playWhenReady = true
                }
            }
        }
        updateSpectrum()
    }

    /** 广播无视频流时遮住残留电视画面；仅在已有可播音频流时启动动画 */
    private fun updateSpectrum() {
        val isRadio = currentChannel?.isRadio == true
        val ready = player.playbackState == Player.STATE_READY
        val hasVideo = ready && (player.videoFormat != null || player.videoSize.width > 0)
        val showBackdrop = isRadio && !hasVideo
        spectrum.setBackdrop(showBackdrop)
        spectrum.setActive(showBackdrop && ready && player.audioFormat != null && player.isPlaying)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                touchMoved = false
                overlayVisibleAtDown = overlay.visibility == View.VISIBLE
                downInOverlay = overlayVisibleAtDown &&
                    ev.x >= overlay.left && ev.x <= overlay.right &&
                    ev.y >= overlay.top && ev.y <= overlay.bottom
                downInSystemMenu = systemMenu.visibility == View.VISIBLE &&
                    ev.x >= systemMenu.left && ev.x <= systemMenu.right &&
                    ev.y >= systemMenu.top && ev.y <= systemMenu.bottom
                // 手机没有菜单键：右侧三分之一区域等同于菜单键，打开系统菜单
                val width = root.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
                downInMenuZone = systemMenu.visibility != View.VISIBLE && !downInOverlay &&
                    ev.x >= width * 2f / 3f
            }
            MotionEvent.ACTION_MOVE -> {
                if (abs(ev.x - downX) > dp(12) || abs(ev.y - downY) > dp(12)) touchMoved = true
            }
            MotionEvent.ACTION_UP -> {
                if (!downInSystemMenu) {
                    val dx = ev.x - downX
                    val dy = ev.y - downY
                    if (touchMoved && abs(dx) > dp(60) && abs(dx) > abs(dy) * 1.3f) {
                        changeSource(if (dx < 0) 1 else -1)
                    } else if (touchMoved && abs(dy) > dp(60) && abs(dy) > abs(dx) * 1.3f &&
                        !downInOverlay && !downInSystemMenu && overlay.visibility != View.VISIBLE
                    ) {
                        // 无菜单播放界面：上滑下一频道、下滑上一频道
                        overlay.stepChannel(if (dy < 0) 1 else -1)
                        return true
                    } else if (!touchMoved && downInMenuZone) {
                        // 左侧频道菜单打开时，点右侧区域只关闭左侧菜单，再次点击才打开右侧菜单
                        if (overlayVisibleAtDown) {
                            hideOverlay()
                        } else {
                            toggleSystemMenu()
                        }
                        return true
                    } else if (!touchMoved && !downInOverlay) {
                        // 右侧系统菜单打开时，点左侧区域只关闭右侧菜单，再次点击才打开左侧菜单
                        if (systemMenu.visibility == View.VISIBLE) {
                            hideSystemMenu()
                        } else {
                            toggleMenu()
                        }
                    }
                }
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (kernelGate) {
            // 进度页期间仅保留返回键退出，其余按键消费掉（systemMenu/remoteKeys 尚未初始化）
            if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_BACK) finish()
            return true
        }
        if (systemMenu.visibility == View.VISIBLE) {
            if (event.action == KeyEvent.ACTION_DOWN &&
                (event.keyCode == KeyEvent.KEYCODE_BACK || event.keyCode == KeyEvent.KEYCODE_MENU)
            ) {
                hideSystemMenu()
                return true
            }
            return super.dispatchKeyEvent(event)
        }
        if (exitDialog?.isShowing == true) return super.dispatchKeyEvent(event)
        return remoteKeys.dispatch(event) { super.dispatchKeyEvent(it) }
    }

    private fun showChannelBanner(number: Int?, name: String, source: String) {
        channelBanner.text = if (number != null) "$number  $name  ·  $source" else "$name  ·  $source"
        channelBanner.visibility = View.VISIBLE
        bannerHandler.removeCallbacks(hideBanner)
        bannerHandler.postDelayed(hideBanner, 2500)
    }

    private fun confirmExit() {
        if (exitDialog?.isShowing == true) return
        remoteKeys.cancelLongPress()
        exitDialog = AlertDialog.Builder(this)
            .setTitle("退出播放")
            .setMessage("确定要退出 clearOTTTV 吗？")
            .setNegativeButton("取消", null)
            .setPositiveButton("确定") { _, _ -> finish() }
            .setOnDismissListener { exitDialog = null }
            .show()
    }

    private fun toggleMenu() {
        if (overlay.visibility == View.VISIBLE) {
            hideOverlay()
        } else {
            hideSystemMenu()
            showGroupMenu()
        }
    }

    private fun toggleSystemMenu() {
        if (systemMenu.visibility == View.VISIBLE) {
            hideSystemMenu()
        } else {
            hideOverlay()
            systemMenu.visibility = View.VISIBLE
            systemMenu.focusList()
        }
    }

    private fun hideSystemMenu() {
        systemMenu.visibility = View.GONE
    }

    private fun switchChannelMode() {
        val mode = overlay.switchMode()
        if (mode == null) {
            Toast.makeText(this, "当前没有可切换的频道", Toast.LENGTH_SHORT).show()
            return
        }
        hideSystemMenu()
        Toast.makeText(this, "已切换到${overlay.modeLabel()}", Toast.LENGTH_SHORT).show()
    }

    private fun showGroupMenu() {
        overlay.visibility = View.VISIBLE
        overlay.reloadIfNeeded()
        overlay.focusCurrentPlaying()
    }

    private fun hideOverlay() {
        remoteKeys.cancelLongPress()
        overlay.restoreToPlaying()
        overlay.visibility = View.GONE
    }

    private fun changeSource(delta: Int) {
        val res = overlay.switchSource(delta)
        if (res == null) {
            Toast.makeText(this, "当前频道没有更多来源", Toast.LENGTH_SHORT).show()
            return
        }
        val (channel, idx) = res
        Toast.makeText(
            this,
            "来源：${channel.sources[idx].providerGroup}（${idx + 1}/${channel.sources.size}）",
            Toast.LENGTH_SHORT,
        ).show()
    }

    private fun playEntry(entry: ChannelCatalog.Entry) {
        recovery.onLoadStarted()
        loadEntry(entry)
    }

    private fun currentMediaInfo(): String = buildString {
        append("【当前频道】\n")
        val channel = currentChannel
        if (channel == null) {
            append("未播放频道\n")
        } else {
            append(channel.name)
            val entry = channel.sources.getOrNull(currentSourceIndex)
            if (entry != null) append("\n来源：").append(entry.providerGroup)
            append('\n')
        }

        append("\n【视频信息】\n")
        val videoSize = player.videoSize
        val videoFormat = player.videoFormat
        val width = if (videoSize.width > 0) videoSize.width else (videoFormat?.width ?: 0)
        val height = if (videoSize.height > 0) videoSize.height else (videoFormat?.height ?: 0)
        append("分辨率：").append(if (width > 0 && height > 0) "${width}×${height}" else "未知").append('\n')
        if (videoSize.unappliedRotationDegrees != 0) {
            append("旋转：").append(videoSize.unappliedRotationDegrees).append("°\n")
        }
        if (videoSize.pixelWidthHeightRatio > 0f && videoSize.pixelWidthHeightRatio != 1f) {
            append("像素比：").append(String.format(java.util.Locale.US, "%.2f", videoSize.pixelWidthHeightRatio)).append('\n')
        }
        append("视频编码：").append(describeCodec(videoFormat)).append('\n')
        if (videoFormat != null && videoFormat.frameRate > 0f) {
            append("帧率：").append(String.format(java.util.Locale.US, "%.2f", videoFormat.frameRate)).append(" fps\n")
        }
        if (videoFormat != null && videoFormat.bitrate > 0) {
            append("视频码率：").append(formatBitrate(videoFormat.bitrate)).append('\n')
        }
        if (videoFormat != null && videoFormat.width > 0 && videoFormat.height > 0 &&
            (videoFormat.width != width || videoFormat.height != height)
        ) {
            append("编码分辨率：").append(videoFormat.width).append('×').append(videoFormat.height).append('\n')
        }

        append("\n【音频信息】\n")
        val audioFormat = player.audioFormat
        append("音频编码：").append(describeCodec(audioFormat)).append('\n')
        if (audioFormat != null) {
            if (audioFormat.channelCount > 0) append("声道数：").append(audioFormat.channelCount).append('\n')
            if (audioFormat.sampleRate > 0) append("采样率：").append(audioFormat.sampleRate).append(" Hz\n")
            if (audioFormat.bitrate > 0) append("音频码率：").append(formatBitrate(audioFormat.bitrate)).append('\n')
            val language = audioFormat.language
            if (!language.isNullOrBlank()) append("语言：").append(language).append('\n')
        }

        append("\n【播放状态】\n")
        append("状态：").append(when (player.playbackState) {
            Player.STATE_IDLE -> "空闲"
            Player.STATE_BUFFERING -> "缓冲中"
            Player.STATE_READY -> "播放中"
            Player.STATE_ENDED -> "已结束"
            else -> "未知"
        }).append('\n')
    }

    private fun describeCodec(format: Format?): String {
        if (format == null) return "未知"
        val mime = format.sampleMimeType
        val base = when (mime) {
            "video/avc" -> "H.264 / AVC"
            "video/hevc" -> "H.265 / HEVC"
            "video/vp9" -> "VP9"
            "video/av01" -> "AV1"
            "video/mp4v-es" -> "MPEG-4"
            "video/mpeg2" -> "MPEG-2"
            "audio/mp4a-latm" -> "AAC"
            "audio/ac3" -> "AC-3"
            "audio/eac3" -> "E-AC-3"
            "audio/mpeg" -> "MP3"
            "audio/opus" -> "Opus"
            "audio/vorbis" -> "Vorbis"
            "audio/flac" -> "FLAC"
            else -> mime ?: "未知"
        }
        val codecs = format.codecs
        return if (!codecs.isNullOrBlank()) "$base ($codecs)" else base
    }

    private fun formatBitrate(bitrate: Int): String = when {
        bitrate <= 0 -> "未知"
        bitrate >= 1_000_000 -> String.format(java.util.Locale.US, "%.2f Mbps", bitrate / 1_000_000f)
        bitrate >= 1_000 -> String.format(java.util.Locale.US, "%.0f kbps", bitrate / 1_000f)
        else -> "$bitrate bps"
    }

    private var serviceWaitCount = 0
    private var pendingServiceWait: Runnable? = null

    private fun loadEntry(entry: ChannelCatalog.Entry) {
        pendingServiceWait?.let {
            bannerHandler.removeCallbacks(it)
            pendingServiceWait = null
        }
        // 冷启动时 Service 生命周期可能晚于首播（lite 版实测晚约5.5秒），未就绪则每100ms等待，
        // 最多等6秒后仍尝试起播（后续由恢复策略接管）
        if (!ApiForegroundService.ready && serviceWaitCount < 60) {
            serviceWaitCount += 1
            android.util.Log.i("YspPerf", "loadEntry defer #$serviceWaitCount (srv not ready)")
            val wait = Runnable { loadEntry(entry) }
            pendingServiceWait = wait
            bannerHandler.postDelayed(wait, 100)
            return
        }
        serviceWaitCount = 0
        val url = "http://127.0.0.1:${ApiForegroundService.PORT}" +
            "/api/${entry.module}/video.m3u8?vodId=" +
            URLEncoder.encode(entry.vodId, "UTF-8")
        // 普通来源显式指定 HLS；fhx 接口最终 302 到 FLV 直播流，需按 FLV 解析
        val mimeType = if (entry.module == "fhx") {
            MimeTypes.VIDEO_FLV
        } else {
            MimeTypes.APPLICATION_M3U8
        }
        val item = MediaItem.Builder()
            .setUri(url)
            .setMimeType(mimeType)
            .build()
        player.setMediaItem(item)
        player.prepare()
        player.playWhenReady = true
    }

    /** 断线重连：只重新加载当前频道的当前来源 */
    private fun retryCurrentSource() {
        val channel = currentChannel ?: return
        val entry = channel.sources.getOrNull(currentSourceIndex) ?: return
        loadEntry(entry)
    }

    /** 超时换源：仅切当前频道的下一个来源，不循环、不换频道 */
    private fun switchToNextSourceForTimeout(): Boolean {
        val channel = currentChannel ?: return false
        val next = overlay.rememberNextSourceForRecovery(channel, currentSourceIndex) ?: return false
        currentSourceIndex = next
        val entry = channel.sources[next]
        playEntry(entry)
        showChannelBanner(overlay.channelNumber(channel), channel.name, entry.providerGroup)
        Toast.makeText(
            this,
            "超时换源：${entry.providerGroup}（${next + 1}/${channel.sources.size}）",
            Toast.LENGTH_SHORT,
        ).show()
        return true
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    /**
     * 首装进度页：后台线程触发 X5 安装链并等待激活（active 由轮询确认预热完成），
     * 期间主线程仅显示静态文字，让 TBS 预热的重活独占主线程；完成后重启 Activity。
     * 必须等 active 才放行：needsRestart 兜底提前放行会让首播落在系统 WebView 66 上，
     * 老 WebView 跑 ysp_cmg_decrypt 挂死 45s → 10s 恢复超时跳源（实测）。
     * 兜底：60s 超时放行（就绪实测约 27s；真失败场景等满后放行走系统 WebView）。
     */
    private fun showKernelGate() {
        val label = TextView(this).apply {
            text = "首次启动，正在安装播放内核…\n请稍候"
            gravity = Gravity.CENTER
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 18f
            setBackgroundColor(0xFF000000.toInt())
        }
        setContentView(label)
        Thread {
            runCatching { JsRuntime.attach(applicationContext) }
            val deadline = System.currentTimeMillis() + 60_000L
            while (System.currentTimeMillis() < deadline && !X5Runtime.active) {
                Thread.sleep(1000)
            }
            android.util.Log.i("YspPerf", "kernel gate done active=${X5Runtime.active} " +
                "installed=${X5Runtime.isOfflineKernelInstalled(applicationContext)} " +
                "needsRestart=${X5Runtime.needsRestart}")
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                finish()
                startActivity(intent)
            }
        }.start()
    }

    override fun onDestroy() {
        if (kernelGate) {
            super.onDestroy()
            return
        }
        recovery.stop()
        remoteKeys.cancelLongPress()
        bannerHandler.removeCallbacks(hideBanner)
        exitDialog?.dismiss()
        exitDialog = null
        spectrum.setActive(false)
        player.release()
        super.onDestroy()
    }
}
