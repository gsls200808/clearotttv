package com.clearotttv.tv.ui

import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View

private const val PAGE_SIZE = 10
private const val LONG_PRESS_DELAY_MS = 500L
private const val PAGE_INTERVAL_MS = 120L

/** 长按方向键/频道加减键后按页跳转，避免 517 项只能逐条滚动 */
internal class LongPressPager(private val onStep: (Int) -> Unit) {
    private val handler = Handler(Looper.getMainLooper())
    private var direction = 0

    private val tick = object : Runnable {
        override fun run() {
            if (direction == 0) return
            onStep(direction * PAGE_SIZE)
            handler.postDelayed(this, PAGE_INTERVAL_MS)
        }
    }

    fun start(direction: Int, stepImmediately: Boolean) {
        cancel()
        if (direction == 0) return
        this.direction = direction
        if (stepImmediately) onStep(direction)
        handler.postDelayed(tick, LONG_PRESS_DELAY_MS)
    }

    fun cancel() {
        handler.removeCallbacks(tick)
        direction = 0
    }
}

/**
 * 电视遥控器导航：面板内保留 ListView 原生焦点/确认行为，
 * 分组标签获得焦点后左右切换标签、OK 进入列表；面板外左右切源、上下换台。
 */
internal class RemoteKeyDispatcher(
    private val overlay: ChannelOverlayView,
    private val onSourceSwitch: (Int) -> Unit,
    private val onToggleOverlay: () -> Unit,
    private val onHideOverlay: () -> Unit,
) {
    private val pager = LongPressPager { delta -> overlay.stepChannel(delta) }
    private val consumedDowns = HashSet<Int>()

    fun dispatch(event: KeyEvent, superDispatch: (KeyEvent) -> Boolean): Boolean =
        when (event.action) {
            KeyEvent.ACTION_DOWN -> onDown(event, superDispatch)
            KeyEvent.ACTION_UP, KeyEvent.ACTION_CANCEL -> onUp(event)
            else -> superDispatch(event)
        }

    fun cancelLongPress() {
        pager.cancel()
    }

    private fun onDown(event: KeyEvent, superDispatch: (KeyEvent) -> Boolean): Boolean {
        val code = event.keyCode
        if (code !in STEP_KEYS) pager.cancel()
        // 系统重复事件由 LongPressPager 统一处理，避免原生逐条滚动与翻页互相竞争
        if (event.repeatCount > 0 && code in STEP_KEYS) return true

        val visible = overlay.visibility == View.VISIBLE
        return when (code) {
            KeyEvent.KEYCODE_CHANNEL_UP -> {
                consumedDowns.add(code)
                pager.start(-1, stepImmediately = true)
                true
            }
            KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                consumedDowns.add(code)
                pager.start(1, stepImmediately = true)
                true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (visible && overlay.tabHasFocus()) overlay.stepTab(-1)
                else onSourceSwitch(-1)
                true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (visible && overlay.tabHasFocus()) overlay.stepTab(1)
                else onSourceSwitch(1)
                true
            }
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (visible && (overlay.tabHasFocus() || overlay.listHasFocus())) superDispatch(event)
                else {
                    onToggleOverlay()
                    true
                }
            }
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_INFO -> {
                onToggleOverlay()
                true
            }
            KeyEvent.KEYCODE_DPAD_UP -> {
                if (!visible || (!overlay.tabHasFocus() && !overlay.listHasFocus())) {
                    consumedDowns.add(code)
                    pager.start(-1, stepImmediately = true)
                    true
                } else if (overlay.tabHasFocus()) {
                    superDispatch(event)
                } else if (overlay.isAtFirstChannel()) {
                    pager.cancel()
                    overlay.focusTab()
                    true
                } else {
                    pager.start(-1, stepImmediately = false)
                    superDispatch(event)
                }
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (!visible || (!overlay.tabHasFocus() && !overlay.listHasFocus())) {
                    consumedDowns.add(code)
                    pager.start(1, stepImmediately = true)
                    true
                } else if (overlay.tabHasFocus()) {
                    overlay.focusList()
                    true
                } else {
                    pager.start(1, stepImmediately = false)
                    superDispatch(event)
                }
            }
            KeyEvent.KEYCODE_BACK -> {
                if (visible) {
                    onHideOverlay()
                    true
                } else {
                    superDispatch(event)
                }
            }
            else -> superDispatch(event)
        }
    }

    private fun onUp(event: KeyEvent): Boolean {
        if (event.keyCode in STEP_KEYS) pager.cancel()
        val consumed = consumedDowns.remove(event.keyCode)
        if (consumed) pager.cancel()
        return consumed
    }

    companion object {
        private val STEP_KEYS = setOf(
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_CHANNEL_UP,
            KeyEvent.KEYCODE_CHANNEL_DOWN,
        )
    }
}
