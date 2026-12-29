package com.clearotttv.tv.provider

import android.util.Log
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * 天翼超高清 c_t_id 凭据保活：每 5 分钟访问一次 userinfo 滑动续期，
 * 避免闲置约 45-50 分钟后过期；但 c_t_id 另有约 2 小时绝对有效期上限，保活无法延长。
 * 连续保活满 2 小时或保活请求出现任何错误后即停止该凭据的保活，
 * 直到凭据变化（重新短信登录）后自动恢复。对应 NestJS src/tianyi/tianyi-keepalive.service.ts。
 */
object TianyiKeepAlive {
    private const val TAG = "TianyiKeepAlive"
    private const val INTERVAL_MS = 5 * 60 * 1000L
    private const val MAX_KEEPALIVE_MS = 2 * 60 * 60 * 1000L

    private var executor: ScheduledExecutorService? = null
    @Volatile
    private var pausedCtId = ""
    @Volatile
    private var trackedCtId = ""
    @Volatile
    private var startedAtMs = 0L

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
        pausedCtId = ""
        trackedCtId = ""
        startedAtMs = 0L
    }

    private fun tick() {
        val credentials = CredentialStore.tianyiCredentials()
        val ctId = credentials.ctId
        if (ctId.isEmpty() || ctId == pausedCtId) return
        val now = System.currentTimeMillis()
        if (ctId != trackedCtId) {
            trackedCtId = ctId
            startedAtMs = now
        }
        if (now - startedAtMs >= MAX_KEEPALIVE_MS) {
            pausedCtId = ctId
            Log.i(TAG, "天翼保活已满 2 小时，停止保活（c_t_id 绝对有效期不可延长）")
            return
        }
        try {
            TianyiLoginClient.getUserInfo(ctId, credentials.phone)
        } catch (e: Exception) {
            pausedCtId = ctId
            val code = when (e) {
                is TianyiBff.TianyiBffError -> e.code
                is TianyiLoginClient.TianyiLoginError -> e.code
                else -> ""
            }
            Log.w(TAG, "天翼保活检测到错误，停止保活（code $code）：${e.message}")
        }
    }
}
