package com.clearotttv.tv.provider

import android.util.Log
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * 天翼超高清 c_t_id 凭据保活：每 5 分钟访问一次 userinfo 滑动续期，
 * 避免闲置约 45-50 分钟后过期；凭据失效（code -1/917/998）后停止保活，
 * 直到凭据变化后自动恢复。对应 NestJS src/tianyi/tianyi-keepalive.service.ts。
 */
object TianyiKeepAlive {
    private const val TAG = "TianyiKeepAlive"
    private const val INTERVAL_MS = 5 * 60 * 1000L
    private val INVALID_CODES = setOf("-1", "917", "998")

    private var executor: ScheduledExecutorService? = null
    private var pausedCtId = ""

    @Synchronized
    fun start() {
        if (executor != null) return
        val exec = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "tianyi-keepalive").apply { isDaemon = true }
        }
        executor = exec
        exec.scheduleWithFixedDelay({ tick() }, 0, INTERVAL_MS, TimeUnit.MILLISECONDS)
    }

    @Synchronized
    fun stop() {
        executor?.shutdownNow()
        executor = null
    }

    private fun tick() {
        val credentials = CredentialStore.tianyiCredentials()
        val ctId = credentials.ctId
        if (ctId.isEmpty() || ctId == pausedCtId) return
        try {
            TianyiLoginClient.getUserInfo(ctId, credentials.phone)
        } catch (e: Exception) {
            val code = when (e) {
                is TianyiBff.TianyiBffError -> e.code
                is TianyiLoginClient.TianyiLoginError -> e.code
                else -> ""
            }
            if (code in INVALID_CODES) {
                pausedCtId = ctId
                Log.w(TAG, "天翼凭据已失效，停止保活（code $code）：${e.message}")
            } else {
                Log.w(TAG, "天翼保活请求失败：${e.message}")
            }
        }
    }
}
