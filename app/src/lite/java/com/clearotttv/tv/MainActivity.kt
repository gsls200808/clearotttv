package com.clearotttv.tv

import android.app.Activity
import android.net.Uri
import android.os.Bundle
import android.view.GestureDetector
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.Toast
import android.widget.VideoView
import com.clearotttv.tv.api.ApiForegroundService
import com.clearotttv.tv.provider.ChannelCatalog
import com.clearotttv.tv.ui.ChannelOverlayView
import java.net.URLEncoder
import kotlin.math.abs

/**
 * lite 版（安卓 4.3+）：不依赖 AndroidX/Media3，使用系统 VideoView 播放本地清流
 */
class MainActivity : Activity() {

    private lateinit var videoView: VideoView
    private lateinit var root: FrameLayout
    private lateinit var overlay: ChannelOverlayView
    private var gestureDetector: GestureDetector? = null
    private var downInOverlay = false
    private var overlayVisibleAtDown = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        ApiForegroundService.start(this)

        videoView = findViewById(R.id.player_view)
        videoView.setOnErrorListener { _, _, _ ->
            Toast.makeText(this@MainActivity, "播放失败", Toast.LENGTH_SHORT).show()
            true
        }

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
        videoView.setVideoURI(Uri.parse(url))
        videoView.start()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    override fun onDestroy() {
        videoView.stopPlayback()
        super.onDestroy()
    }
}
