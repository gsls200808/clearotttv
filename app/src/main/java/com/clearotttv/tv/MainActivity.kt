package com.clearotttv.tv

import android.os.Bundle
import android.widget.ArrayAdapter
import android.widget.ListView
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.clearotttv.tv.api.ApiForegroundService
import com.clearotttv.tv.provider.HndjProvider

/**
 * 路线 B 第二层：播放器只播 127.0.0.1 本地清流地址，
 * 鉴权、去重、序列号修正、分片代理全部由内置 HTTP 服务透明处理
 */
class MainActivity : AppCompatActivity() {

    private lateinit var player: ExoPlayer

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        ApiForegroundService.start(this)

        player = ExoPlayer.Builder(this).build()
        findViewById<PlayerView>(R.id.player_view).player = player

        val channels = HndjProvider.CHANNELS
        findViewById<ListView>(R.id.channel_list).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_list_item_1,
                channels.map { it.name },
            )
            setOnItemClickListener { _, _, pos, _ ->
                val url = "http://127.0.0.1:${ApiForegroundService.PORT}" +
                    "/api/hndj/video?vodId=${channels[pos].vodId}"
                player.setMediaItem(androidx.media3.common.MediaItem.fromUri(url))
                player.prepare()
                player.playWhenReady = true
            }
        }
    }

    override fun onDestroy() {
        player.release()
        super.onDestroy()
    }
}
