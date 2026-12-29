package com.clearotttv.tv.ui

import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View

private const val PAGE_SIZE = 10
private const val LONG_PRESS_DELAY_MS = 500L
private const val PAGE_INTERVAL_MS = 120L
private const val NUMBER_INPUT_TIMEOUT_MS = 1200L

/** 长按方向键/频道加减键后按页跳转，避免 517 项只能逐条滚动 */
internal class LongPressPager(var onStep: (Int) -> Unit) {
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
 * 菜单关闭：左右切源、上下切台（组内循环）、OK 弹出组/频道两级菜单、Back 退出。
 * 菜单打开：一级选组、OK 进入二级选台、OK 确认播放并关闭菜单；Back 或在分组列按左键关闭菜单。
 */
internal class RemoteKeyDispatcher(
    private val overlay: ChannelOverlayView,
    private val onSourceSwitch: (Int) -> Unit,
    private val onToggleMenu: () -> Unit,
    private val onHideMenu: () -> Unit,
    private val onToggleSystemMenu: () -> Unit,
    private val onExit: () -> Unit,
) {
    private val pager = LongPressPager { delta -> overlay.stepChannel(delta) }
    private val consumedDowns = HashSet<Int>()
    private val numberHandler = Handler(Looper.getMainLooper())
    private var numberBuffer = ""
    private val commitNumberRunnable = Runnable { commitNumberInput() }

    fun dispatch(event: KeyEvent, superDispatch: (KeyEvent) -> Boolean): Boolean =
        when (event.action) {
            KeyEvent.ACTION_DOWN -> onDown(event, superDispatch)
            KeyEvent.ACTION_UP -> onUp(event)
            else -> superDispatch(event)
        }

    fun cancelLongPress() {
        pager.cancel()
        cancelNumberInput()
    }

    private fun onDown(event: KeyEvent, superDispatch: (KeyEvent) -> Boolean): Boolean {
        val code = event.keyCode
        if (code !in STEP_KEYS) pager.cancel()
        // 系统重复事件由 LongPressPager 统一处理，避免原生逐条滚动与翻页互相竞争
        if (event.repeatCount > 0 && code in STEP_KEYS) return true

        val digit = digitForKeyCode(code)
        if (digit != null) {
            consumedDowns.add(code)
            if (event.repeatCount == 0) appendNumberDigit(digit)
            return true
        }
        if (numberBuffer.isNotEmpty()) cancelNumberInput()

        val visible = overlay.visibility == View.VISIBLE
        return when (code) {
            KeyEvent.KEYCODE_CHANNEL_UP -> {
                consumedDowns.add(code)
                pager.onStep = { delta -> overlay.stepChannel(delta) }
                pager.start(1, stepImmediately = true)
                true
            }
            KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                consumedDowns.add(code)
                pager.onStep = { delta -> overlay.stepChannel(delta) }
                pager.start(-1, stepImmediately = true)
                true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (!visible) {
                    onSourceSwitch(-1)
                } else if (!overlay.groupHasFocus()) {
                    // 右侧频道列表展开时，左键回到左侧分组列表
                    overlay.collapseToGroups()
                } else {
                    // 已在分组列表时，左键退出整个分组菜单
                    onHideMenu()
                }
                true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (!visible) {
                    onSourceSwitch(1)
                } else if (overlay.groupHasFocus()) {
                    overlay.expandCurrentGroup()
                }
                true
            }
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (visible) overlay.confirmFocused() else onToggleMenu()
                true
            }
            KeyEvent.KEYCODE_MENU -> {
                onToggleSystemMenu()
                true
            }
            KeyEvent.KEYCODE_INFO -> {
                onToggleMenu()
                true
            }
            KeyEvent.KEYCODE_DPAD_UP -> {
                if (!visible) {
                    consumedDowns.add(code)
                    pager.onStep = { delta -> overlay.stepChannel(delta) }
                    pager.start(1, stepImmediately = true)
                    true
                } else {
                    pager.onStep = { delta -> overlay.stepSelection(delta) }
                    if (overlay.isAtFirstChannel()) {
                        pager.cancel()
                        overlay.stepSelection(-1)
                        true
                    } else {
                        pager.start(-1, stepImmediately = false)
                        superDispatch(event)
                    }
                }
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (!visible) {
                    consumedDowns.add(code)
                    pager.onStep = { delta -> overlay.stepChannel(delta) }
                    pager.start(-1, stepImmediately = true)
                    true
                } else {
                    pager.onStep = { delta -> overlay.stepSelection(delta) }
                    if (overlay.isAtLastChannel()) {
                        pager.cancel()
                        overlay.stepSelection(1)
                        true
                    } else {
                        pager.start(1, stepImmediately = false)
                        superDispatch(event)
                    }
                }
            }
            KeyEvent.KEYCODE_BACK -> {
                consumedDowns.add(code)
                when {
                    !visible -> onExit()
                    overlay.groupHasFocus() -> onHideMenu()
                    else -> overlay.collapseToGroups()
                }
                true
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

    private fun digitForKeyCode(code: Int): Int? = when (code) {
        in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> code - KeyEvent.KEYCODE_0
        in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 -> code - KeyEvent.KEYCODE_NUMPAD_0
        else -> null
    }

    private fun appendNumberDigit(digit: Int) {
        if (numberBuffer.length >= overlay.channelNumberMaxDigits) cancelNumberInput()
        numberBuffer += digit.toString()
        numberHandler.removeCallbacks(commitNumberRunnable)
        if (numberBuffer.length >= overlay.channelNumberMaxDigits) {
            commitNumberInput()
        } else {
            numberHandler.postDelayed(commitNumberRunnable, NUMBER_INPUT_TIMEOUT_MS)
        }
    }

    private fun commitNumberInput() {
        numberHandler.removeCallbacks(commitNumberRunnable)
        if (numberBuffer.isEmpty()) return
        val number = numberBuffer.toIntOrNull()
        numberBuffer = ""
        if (number != null) overlay.playChannelByNumber(number)
    }

    private fun cancelNumberInput() {
        numberHandler.removeCallbacks(commitNumberRunnable)
        numberBuffer = ""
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
