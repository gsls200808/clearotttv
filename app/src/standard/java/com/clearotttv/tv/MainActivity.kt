package com.clearotttv.tv

import android.os.Bundle
import android.widget.ArrayAdapter
import android.widget.ListView
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.clearotttv.tv.api.ApiForegroundService
import com.clearotttv.tv.provider.ChannelCatalog
import java.net.URLEncoder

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
        player.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                    player.seekToDefaultPosition()
                    player.prepare()
                    player.playWhenReady = true
                }
            }
        })
        findViewById<PlayerView>(R.id.player_view).player = player

        val channels = ChannelCatalog.orderedEntries()
        findViewById<ListView>(R.id.channel_list).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_list_item_1,
                channels.map { "[${it.group}] ${it.name} · ${it.providerGroup}" },
            )
            setOnItemClickListener { _, _, pos, _ ->
                val ch = channels[pos]
                val url = "http://127.0.0.1:${ApiForegroundService.PORT}" +
                    "/api/${ch.module}/video.m3u8?vodId=" +
                    URLEncoder.encode(ch.vodId, "UTF-8")
                // URL 无 .m3u8 后缀时 ExoPlayer 会误判为渐进流，这里显式指定 HLS 类型
                val item = MediaItem.Builder()
                    .setUri(url)
                    .setMimeType(MimeTypes.APPLICATION_M3U8)
                    .build()
                player.setMediaItem(item)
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
