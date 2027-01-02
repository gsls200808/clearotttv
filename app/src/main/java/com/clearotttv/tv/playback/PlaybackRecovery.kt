package com.clearotttv.tv.playback

import android.os.Handler
import android.util.Log

/**
 * 统一播放恢复策略：
 * - 起播或播放中缓冲超过 10 秒未恢复 -> 超时换源，只切当前频道的下一个来源，不循环、不换频道
 * - 稳定播放满 1 分钟后断线 -> 先同源重连 3 次，仍未成功再进入超时换源
 * - 当前已是频道最后一个来源时不再换源，直接停止恢复
 */
internal class PlaybackRecovery(
    private val handler: Handler,
    private val retrySameSource: () -> Unit,
    private val switchToNextSource: () -> Boolean,
    private val onReconnectAttempt: (Int) -> Unit = {},
    private val onNoMoreSources: () -> Unit = {},
) {
    private enum class State { IDLE, LOADING, PLAYING, RECONNECTING, STOPPED }

    private var state = State.IDLE
    private var stableReached = false
    private var reconnectAttempts = 0
    private var timeoutArmed = false
    private var fastRetries = 0

    private val timeoutRunnable = Runnable { onTimeout() }
    private val fastRetryRunnable = Runnable { startFastRetry() }
    private val stableRunnable = Runnable {
        if (state == State.PLAYING) stableReached = true
    }
    private val reconnectRunnable = Runnable { startReconnectAttempt() }

    /** 新频道/新来源开始加载：重置重连与稳定状态，启动 10 秒超时计时 */
    fun onLoadStarted() {
        cancelTimers()
        state = State.LOADING
        stableReached = false
        reconnectAttempts = 0
        fastRetries = 0
        armTimeout()
    }

    /** 播放器进入可播放/实际播放状态：取消超时计时，累计稳定播放时间 */
    fun onPlayable() {
        if (state == State.IDLE || state == State.STOPPED) return
        cancelTimeout()
        handler.removeCallbacks(reconnectRunnable)
        if (state == State.RECONNECTING) {
            reconnectAttempts = 0
        }
        state = State.PLAYING
        if (!stableReached) {
            handler.removeCallbacks(stableRunnable)
            handler.postDelayed(stableRunnable, STABLE_PLAY_MS)
        }
    }

    /** 播放中开始缓冲：暂停稳定计时，10 秒内未恢复则按超时/断线处理 */
    fun onBufferingStarted() {
        if (state != State.PLAYING) return
        handler.removeCallbacks(stableRunnable)
        armTimeout()
    }

    /** 播放错误或断线 */
    fun onPlaybackError() {
        if (state == State.IDLE || state == State.STOPPED) return
        handler.removeCallbacks(stableRunnable)
        if (state == State.RECONNECTING) {
            onReconnectAttemptFailed()
            return
        }
        if (stableReached) {
            beginReconnect()
            return
        }
        // 未达到稳定播放：先快速同源重试（避免连接类错误白等10秒），仍失败则按超时换源
        if (!timeoutArmed) armTimeout()
        if (state == State.LOADING && fastRetries < FAST_RETRY_MAX) {
            handler.removeCallbacks(fastRetryRunnable)
            handler.postDelayed(fastRetryRunnable, FAST_RETRY_DELAY_MS)
        }
    }

    fun stop() {
        cancelTimers()
        state = State.IDLE
    }

    private fun armTimeout() {
        cancelTimeout()
        timeoutArmed = true
        handler.postDelayed(timeoutRunnable, SOURCE_TIMEOUT_MS)
    }

    private fun cancelTimeout() {
        handler.removeCallbacks(timeoutRunnable)
        timeoutArmed = false
    }

    private fun cancelTimers() {
        cancelTimeout()
        handler.removeCallbacks(stableRunnable)
        handler.removeCallbacks(reconnectRunnable)
        handler.removeCallbacks(fastRetryRunnable)
    }

    private fun startFastRetry() {
        if (state != State.LOADING || !timeoutArmed || fastRetries >= FAST_RETRY_MAX) return
        fastRetries += 1
        Log.i("YspPerf", "recovery fast retry #$fastRetries")
        retrySameSource()
    }

    private fun onTimeout() {
        timeoutArmed = false
        Log.i("YspPerf", "recovery timeout state=$state stable=$stableReached")
        when (state) {
            State.RECONNECTING -> onReconnectAttemptFailed()
            State.LOADING, State.PLAYING -> {
                if (stableReached) beginReconnect() else switchSource()
            }
            else -> Unit
        }
    }

    private fun beginReconnect() {
        cancelTimeout()
        handler.removeCallbacks(stableRunnable)
        stableReached = false
        state = State.RECONNECTING
        reconnectAttempts = 0
        startReconnectAttempt()
    }

    private fun startReconnectAttempt() {
        if (state != State.RECONNECTING) return
        reconnectAttempts += 1
        // 先布防超时计时，再重新加载同源，避免同步回调错过取消
        armTimeout()
        onReconnectAttempt(reconnectAttempts)
        retrySameSource()
    }

    private fun onReconnectAttemptFailed() {
        cancelTimeout()
        if (state != State.RECONNECTING) return
        if (reconnectAttempts < MAX_RECONNECT_ATTEMPTS) {
            handler.removeCallbacks(reconnectRunnable)
            handler.postDelayed(reconnectRunnable, RECONNECT_DELAY_MS)
        } else {
            switchSource()
        }
    }

    private fun switchSource() {
        cancelTimeout()
        handler.removeCallbacks(stableRunnable)
        if (switchToNextSource()) return
        state = State.STOPPED
        onNoMoreSources()
    }

    companion object {
        const val SOURCE_TIMEOUT_MS = 10_000L
        const val STABLE_PLAY_MS = 60_000L
        const val RECONNECT_DELAY_MS = 1_000L
        const val MAX_RECONNECT_ATTEMPTS = 3
        const val FAST_RETRY_MAX = 2
        const val FAST_RETRY_DELAY_MS = 500L
    }
}
