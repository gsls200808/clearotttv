package com.clearotttv.tv

import android.app.Activity
import android.app.AlertDialog
import android.media.MediaPlayer
import android.net.Uri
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
import android.widget.VideoView
import com.clearotttv.tv.api.ApiForegroundService
import com.clearotttv.tv.playback.PlaybackRecovery
import com.clearotttv.tv.provider.ChannelCatalog
import com.clearotttv.tv.provider.CredentialStore
import com.clearotttv.tv.provider.JsRuntime
import com.clearotttv.tv.ui.ChannelOverlayView
import com.clearotttv.tv.ui.RadioSpectrumView
import com.clearotttv.tv.ui.RemoteKeyDispatcher
import com.clearotttv.tv.ui.SystemMenuView
import java.net.URLEncoder
import kotlin.math.abs

/**
 * lite 版（安卓 4.3+）：不依赖 AndroidX/Media3，使用系统 VideoView 播放本地清流
 */
class MainActivity : Activity() {

    private lateinit var videoView: VideoView
    private lateinit var root: FrameLayout
    private lateinit var overlay: ChannelOverlayView
    private lateinit var remoteKeys: RemoteKeyDispatcher
    private lateinit var channelBanner: TextView
    private lateinit var systemMenu: SystemMenuView
    private lateinit var spectrum: RadioSpectrumView
    private lateinit var recovery: PlaybackRecovery
    private var hasVideoFrame = false
    private var radioStreamReady = false
    private var currentChannel: ChannelCatalog.MergedChannel? = null
    private var currentSourceIndex = 0
    private val bannerHandler = Handler(Looper.getMainLooper())
    private val hideBanner = Runnable { channelBanner.visibility = View.GONE }
    private var exitDialog: AlertDialog? = null
    private var downInOverlay = false
    private var downInSystemMenu = false
    private var downInMenuZone = false
    private var overlayVisibleAtDown = false
    private var downX = 0f
    private var downY = 0f
    private var touchMoved = false
    private var pausedByBackground = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        CredentialStore.init(applicationContext)
        // 提前初始化 JS 运行时：不等 Service onCreate 排队（实测晚约5.5秒）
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
        videoView = findViewById(R.id.player_view)
        videoView.setOnPreparedListener {
            radioStreamReady = true
            recovery.onPlayable()
            updateSpectrum()
        }
        videoView.setOnInfoListener { _, what, _ ->
            when (what) {
                MediaPlayer.MEDIA_INFO_BUFFERING_START -> recovery.onBufferingStarted()
                MediaPlayer.MEDIA_INFO_BUFFERING_END -> {
                    recovery.onPlayable()
                    updateSpectrum()
                }
                MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START -> {
                    hasVideoFrame = true
                    recovery.onPlayable()
                    updateSpectrum()
                }
            }
            false
        }
        videoView.setOnErrorListener { _, _, _ ->
            radioStreamReady = false
            recovery.onPlaybackError()
            updateSpectrum()
            true
        }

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
            hasVideoFrame = false
            radioStreamReady = false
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
        pausedByBackground = currentChannel != null && videoView.isPlaying
        if (pausedByBackground) videoView.pause()
    }

    override fun onResume() {
        super.onResume()
        systemMenu.onResume()
        if (pausedByBackground) {
            pausedByBackground = false
            videoView.start()
        } else if (currentChannel != null) {
            val entry = currentChannel?.sources?.getOrNull(currentSourceIndex)
            if (entry != null && !videoView.isPlaying) loadEntry(entry)
        }
        updateSpectrum()
    }

    /** 广播无视频画面时遮住残留电视画面；仅在广播流已就绪时启动动画 */
    private fun updateSpectrum() {
        val showBackdrop = currentChannel?.isRadio == true && !hasVideoFrame
        spectrum.setBackdrop(showBackdrop)
        spectrum.setActive(showBackdrop && radioStreamReady)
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
        append("\n【播放器】\n")
        append("播放器：系统 VideoView\n")
        append("视图尺寸：").append(videoView.width).append('×').append(videoView.height).append('\n')
        append("说明：lite 版使用系统播放器，无法读取媒体编码、分辨率、码率、帧率等参数。")
    }

    private var serviceWaitCount = 0
    private var pendingServiceWait: Runnable? = null

    private fun loadEntry(entry: ChannelCatalog.Entry) {
        pendingServiceWait?.let {
            videoView.removeCallbacks(it)
            pendingServiceWait = null
        }
        // 冷启动时 Service 生命周期可能晚于首播（实测晚约5.5秒），未就绪则每100ms等待，
        // 最多等6秒后仍尝试起播（后续由恢复策略接管）
        if (!ApiForegroundService.ready && serviceWaitCount < 60) {
            serviceWaitCount += 1
            android.util.Log.i("YspPerf", "loadEntry defer #$serviceWaitCount (srv not ready)")
            val wait = Runnable { loadEntry(entry) }
            pendingServiceWait = wait
            videoView.postDelayed(wait, 100)
            return
        }
        serviceWaitCount = 0
        val url = "http://127.0.0.1:${ApiForegroundService.PORT}" +
            "/api/${entry.module}/video.m3u8?vodId=" +
            URLEncoder.encode(entry.vodId, "UTF-8")
        android.util.Log.i("YspPerf", "loadEntry module=${entry.module} group=${entry.providerGroup}")
        videoView.setVideoURI(Uri.parse(url))
        videoView.start()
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

    override fun onDestroy() {
        recovery.stop()
        remoteKeys.cancelLongPress()
        bannerHandler.removeCallbacks(hideBanner)
        exitDialog?.dismiss()
        exitDialog = null
        spectrum.setActive(false)
        videoView.stopPlayback()
        super.onDestroy()
    }
}
