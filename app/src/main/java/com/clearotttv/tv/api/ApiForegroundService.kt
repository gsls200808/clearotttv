package com.clearotttv.tv.api

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.util.Log
import com.clearotttv.tv.R
import com.clearotttv.tv.provider.CredentialStore
import com.clearotttv.tv.provider.JsRuntime
import com.clearotttv.tv.provider.TianyiKeepAlive

/** 以前台服务承载内置 HTTP 服务，防止切后台被系统回收 */
class ApiForegroundService : Service() {

    companion object {
        const val PORT = 18080
        private const val CHANNEL_ID = "clearotttv_api"
        private const val NOTI_ID = 1001

        /** 本地服务是否已就绪：冷启动时 Service 生命周期可能晚于首播，起播前需等待 */
        @Volatile
        var ready = false
            private set

        fun start(context: Context) {
            val intent = Intent(context, ApiForegroundService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }

    private var server: TvApiServer? = null

    override fun onCreate() {
        super.onCreate()
        val t0 = System.nanoTime()
        Log.i("YspPerf", "srv onCreate enter")
        createNotificationChannel()
        startForeground(NOTI_ID, buildNotification())
        JsRuntime.attach(applicationContext)
        CredentialStore.init(applicationContext)
        server = TvApiServer(PORT).also { it.start() }
        Log.i("YspPerf", "srv ready cost=${(System.nanoTime() - t0) / 1_000_000}ms")
        ready = true
        TianyiKeepAlive.start()
    }

    override fun onDestroy() {
        ready = false
        TianyiKeepAlive.stop()
        server?.stop()
        server = null
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int =
        START_STICKY

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "清流服务",
                NotificationManager.IMPORTANCE_LOW,
            )
            getSystemService(NotificationManager::class.java)
                .createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle(getString(R.string.app_name))
            .setContentText("清流服务运行中 :$PORT")
            .setSmallIcon(R.mipmap.ic_launcher)
            .build()
    }
}
