package com.clearotttv.tv

import android.annotation.SuppressLint
import android.os.Bundle
import android.view.GestureDetector
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.clearotttv.tv.api.ApiForegroundService
import com.clearotttv.tv.provider.ChannelCatalog
import com.clearotttv.tv.ui.ChannelOverlayView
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
    private var gestureDetector: GestureDetector? = null
    private var downInOverlay = false
    private var overlayVisibleAtDown = false

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        ApiForegroundService.start(this)

        player = ExoPlayer.Builder(this).build()
        player.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                    player.seekToDefaultPosition()
                    player.prepare()
                    player.playWhenReady = true
                }
            }
        })
        val playerView = findViewById<PlayerView>(R.id.player_view)
        playerView.player = player
        playerView.useController = false

        root = findViewById(R.id.root)
        overlay = ChannelOverlayView(this)
        root.addView(overlay, FrameLayout.LayoutParams(dp(400), FrameLayout.LayoutParams.MATCH_PARENT, Gravity.START))
        overlay.onPlay = { channel, sourceIndex -> playEntry(channel.sources[sourceIndex]) }
        overlay.onItemClicked = { hideOverlay() }

        gestureDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onFling(e1: MotionEvent?, e2: MotionEvent?, velocityX: Float, velocityY: Float): Boolean {
                if (e1 == null || e2 == null) return false
                val dx = e2.x - e1.x
                val dy = e2.y - e1.y
                if (abs(dx) > dp(60) && abs(dx) > abs(dy) * 1.3f) {
                    changeSource(if (dx < 0) 1 else -1)
                    return true
                }
                return false
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (overlayVisibleAtDown && downInOverlay) return false
                if (overlay.visibility == View.VISIBLE) hideOverlay() else showOverlay()
                return true
            }
        })

        overlay.start()
        showOverlay()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            overlayVisibleAtDown = overlay.visibility == View.VISIBLE
            downInOverlay = overlayVisibleAtDown &&
                ev.x >= overlay.left && ev.x <= overlay.right &&
                ev.y >= overlay.top && ev.y <= overlay.bottom
        }
        gestureDetector?.onTouchEvent(ev)
        return super.dispatchTouchEvent(ev)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    changeSource(-1)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    changeSource(1)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    toggleOverlay()
                    return true
                }
                KeyEvent.KEYCODE_MENU,
                KeyEvent.KEYCODE_INFO -> {
                    toggleOverlay()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP -> {
                    if (overlay.visibility != View.VISIBLE) {
                        overlay.stepChannel(-1)
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (overlay.visibility != View.VISIBLE) {
                        overlay.stepChannel(1)
                        return true
                    }
                }
                KeyEvent.KEYCODE_BACK -> {
                    if (overlay.visibility == View.VISIBLE) {
                        hideOverlay()
                        return true
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun toggleOverlay() {
        if (overlay.visibility == View.VISIBLE) hideOverlay() else showOverlay()
    }

    private fun showOverlay() {
        overlay.visibility = View.VISIBLE
        overlay.focusList()
    }

    private fun hideOverlay() {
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
        val url = "http://127.0.0.1:${ApiForegroundService.PORT}" +
            "/api/${entry.module}/video.m3u8?vodId=" +
            URLEncoder.encode(entry.vodId, "UTF-8")
        // URL 无 .m3u8 后缀时 ExoPlayer 会误判为渐进流，这里显式指定 HLS 类型
        val item = MediaItem.Builder()
            .setUri(url)
            .setMimeType(MimeTypes.APPLICATION_M3U8)
            .build()
        player.setMediaItem(item)
        player.prepare()
        player.playWhenReady = true
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    override fun onDestroy() {
        player.release()
        super.onDestroy()
    }
}
